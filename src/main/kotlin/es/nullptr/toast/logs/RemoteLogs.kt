package es.nullptr.toast.logs

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import com.intellij.ide.util.PropertiesComponent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.completeWith
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.ProxySelector
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Base64
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPInputStream
import kotlin.concurrent.thread
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.writeText

data class RemoteLog(val id: String, val host: String, val user: String, val file: String, val start: Instant, val duration: Long, val size: Long)

class RemoteException(message: String) : IOException(message)

class RemoteLogs(address: String, private val folder: Path, private val agent: () -> SshAgent = { SshAgent.connect() }, private val patience: Duration = Duration.ofMinutes(1)) {
	private val server = address.trim().trimEnd('/')
	private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).proxy(ProxySelector.getDefault()).build()

	@Volatile
	private var token = ""

	@Volatile
	private var expires = Instant.EPOCH

	private fun request(path: String) = HttpRequest.newBuilder(URI.create(server + path)).timeout(Duration.ofSeconds(30))
	private fun HttpRequest.Builder.signedIn() = header("Authorization", "Bearer $token")
	private fun HttpRequest.Builder.json(body: String) = header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body))

	private suspend fun send(request: HttpRequest.Builder, what: String): HttpResponse<InputStream> {
		val answer = try {
			runInterruptible(Dispatchers.IO) { http.send(request.build(), HttpResponse.BodyHandlers.ofInputStream()) }
		} catch (_: IOException) {
			throw RemoteException("Can't reach the server")
		}
		if (answer.statusCode() in 200..299) return answer
		answer.body().close()
		throw when (answer.statusCode()) {
			401, 403 -> NotAllowed()
			404 -> RemoteException("The server has no remote logs")
			in 500..599 -> RemoteException("The server can't $what")
			else -> RemoteException("The server answered with error ${answer.statusCode()}")
		}
	}

	private class NotAllowed : IOException("Not authorized")

	private suspend fun ask(request: HttpRequest.Builder, what: String): JsonObject {
		val answer = try {
			send(request, what)
		} catch (e: NotAllowed) {
			throw RemoteException(e.message!!)
		}
		return read(answer)
	}

	private suspend fun read(answer: HttpResponse<InputStream>): JsonObject {
		val text = try {
			runInterruptible(Dispatchers.IO) { answer.body().use { String(it.readNBytes(MAX_ANSWER)) } }
		} catch (_: IOException) {
			throw RemoteException("Can't reach the server")
		}
		return try {
			JsonParser.parseString(text) as? JsonObject
		} catch (_: JsonParseException) {
			null
		} ?: throw RemoteException("The server's answer can't be read")
	}

	private suspend fun signIn() {
		if (token.isNotEmpty() && Instant.now().isBefore(expires.minusSeconds(30))) return
		val challenge = ask(request("/kenzo/challenge"), "sign anyone in")["challenge"].text() ?: throw RemoteException("The server's answer can't be read")
		val signatures = signatures(challenge)
		for (signature in signatures) {
			val body = JsonObject().apply {
				addProperty("challenge", challenge)
				addProperty("signature", signature)
			}
			val answer = try {
				send(request("/kenzo/auth").json(body.toString()), "check keys")
			} catch (_: NotAllowed) {
				continue
			}
			val found = read(answer)["token"].text()?.takeIf { token -> token.isNotEmpty() && token.all { it in '!'..'~' } } ?: throw RemoteException("The server's answer can't be read")
			token = found
			expires = expiry(found)
			return
		}
		throw RemoteException("The server doesn't know any key in your ssh-agent. Its owner has to add your public key")
	}

	private suspend fun signatures(challenge: String): List<String> {
		val answer = CompletableDeferred<List<String>>()
		val connection = AtomicReference<SshAgent>()
		thread(isDaemon = true, name = "Kenzo ssh-agent") {
			answer.completeWith(runCatching {
				val agent = try {
					agent()
				} catch (_: IOException) {
					throw RemoteException("No ssh-agent is running. Start it and add your Ed25519 key with ssh-add")
				}
				connection.set(agent)
				if (answer.isActive) sign(agent, challenge) else emptyList<String>().also { agent.close() }
			})
		}
		try {
			return withTimeoutOrNull(patience.toMillis()) { answer.await() } ?: throw RemoteException("The ssh-agent didn't answer in time")
		} finally {
			if (!answer.isCompleted) {
				answer.cancel()
				connection.get()?.let { agent ->
					thread(isDaemon = true, name = "Kenzo ssh-agent end") {
						try {
							agent.close()
						} catch (_: IOException) {
						}
					}
				}
			}
		}
	}

	private fun sign(agent: SshAgent, challenge: String): List<String> = try {
		agent.use {
			val keys = it.keys().ifEmpty { throw RemoteException("There's no Ed25519 key in your ssh-agent. Add yours with ssh-add") }
			keys.mapNotNull { key -> it.sign(key, challenge, "kenzo") }.ifEmpty { throw RemoteException("The ssh-agent didn't sign") }
		}
	} catch (e: RemoteException) {
		throw e
	} catch (_: IOException) {
		throw RemoteException("The ssh-agent didn't answer")
	}
	suspend fun list(): List<RemoteLog> {
		signIn()
		val logs = ArrayList<RemoteLog>()
		for (page in 1..MAX_PAGES) {
			val answer = ask(request("/api/collections/logs/records?sort=-started&perPage=200&page=$page").signedIn(), "list its sessions")
			val items = answer["items"]?.takeIf { it.isJsonArray }?.asJsonArray ?: break
			items.mapNotNullTo(logs, ::log)
			if (items.isEmpty || page >= (answer["totalPages"].number() ?: 1)) break
		}
		return logs
	}

	suspend fun download(log: RemoteLog, onProgress: (done: Long, total: Long) -> Unit): Path {
		val file = folder.resolve(nameOf(log))
		val mark = folder.resolve(file.fileName.toString() + ".done")
		if (withContext(Dispatchers.IO) { file.exists() && mark.exists() }) return file
		signIn()
		val fileToken = ask(request("/api/files/token").signedIn().POST(HttpRequest.BodyPublishers.noBody()), "send files")["token"].text() ?: throw RemoteException("The server's answer can't be read")
		val answer = try {
			send(request("/api/files/logs/${encode(log.id)}/${encode(log.file)}?token=${encode(fileToken)}").signedIn(), "send the file")
		} catch (e: NotAllowed) {
			throw RemoteException(e.message!!)
		}
		val part = folder.resolve(file.fileName.toString() + ".part")
		try {
			save(answer, part, onProgress)
			withContext(Dispatchers.IO) {
				try {
					Files.move(part, file, StandardCopyOption.REPLACE_EXISTING)
					mark.writeText(log.id + "\n")
				} catch (_: IOException) {
					throw RemoteException("Can't write to $folder")
				}
			}
		} finally {
			withContext(NonCancellable + Dispatchers.IO) {
				try {
					part.deleteIfExists()
				} catch (_: IOException) {
				}
			}
		}
		return file
	}

	private suspend fun save(answer: HttpResponse<InputStream>, to: Path, onProgress: (Long, Long) -> Unit) = coroutineScope {
		val total = answer.headers().firstValueAsLong("Content-Length").orElse(0)
		val body = answer.body()
		val closer = launch(Dispatchers.IO, CoroutineStart.UNDISPATCHED) {
			try {
				awaitCancellation()
			} finally {
				body.close()
			}
		}
		var isWriting = false
		try {
			withContext(Dispatchers.IO) {
				isWriting = true
				folder.createDirectories()
				Files.newOutputStream(to).use { output ->
					isWriting = false
					val buffer = ByteArray(1 shl 16)
					var done = 0L
					val packed = object : FilterInputStream(body) {
						override fun read(bytes: ByteArray, offset: Int, length: Int) = super.read(bytes, offset, length).also { if (it > 0) onProgress(done.plus(it).also { sum -> done = sum }, total) }
					}
					GZIPInputStream(packed, buffer.size).use { input ->
						while (true) {
							ensureActive()
							val count = input.read(buffer)
							if (count < 0) break
							isWriting = true
							output.write(buffer, 0, count)
							isWriting = false
						}
					}
				}
			}
		} catch (_: java.io.EOFException) {
			throw RemoteException("The download was cut off")
		} catch (_: java.util.zip.ZipException) {
			throw RemoteException("The server sent something that isn't a session")
		} catch (e: IOException) {
			ensureActive()
			throw RemoteException(if (isWriting) "Can't write to $folder" else "The download was cut off")
		} finally {
			closer.cancel()
		}
	}

	companion object {
		private const val MAX_PAGES = 50
		private const val MAX_ANSWER = 16 shl 20
		private const val ADDRESS = "es.nullptr.toast.kenzo.remote"

		private const val DEFAULT = "http://kenzo.nullptr.es:8080"

		var address: String
			get() = PropertiesComponent.getInstance().getValue(ADDRESS) ?: System.getenv("KENZO_REMOTE_URL")?.takeIf { it.isNotEmpty() } ?: DEFAULT
			set(value) = PropertiesComponent.getInstance().setValue(ADDRESS, value)

		fun isAddress(text: String): Boolean = try {
			URI(text.trim()).let { (it.scheme == "http" || it.scheme == "https") && !it.host.isNullOrEmpty() && it.query == null && it.fragment == null && it.userInfo == null }
		} catch (_: java.net.URISyntaxException) {
			false
		}

		private fun encode(text: String) = URLEncoder.encode(text, Charsets.UTF_8).replace("+", "%20")
		private fun JsonElement?.text(): String? = this?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
		private fun JsonElement?.number(): Long? = this?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asDouble?.toLong()

		private val TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

		private fun log(row: JsonElement): RemoteLog? {
			if (row !is JsonObject) return null
			val start = try {
				LocalDateTime.parse(row["started"].text()?.take(19) ?: return null, TIME).toInstant(ZoneOffset.UTC)
			} catch (_: DateTimeParseException) {
				return null
			}
			return RemoteLog(row["id"].text() ?: return null, plain(row["host"].text() ?: return null), plain(row["user"].text() ?: return null), row["file"].text() ?: return null, start,
				maxOf(row["duration_s"].number() ?: return null, 0), maxOf(row["size"].number() ?: return null, 0))
		}

		private fun expiry(token: String): Instant = try {
			val claims = JsonParser.parseString(String(Base64.getUrlDecoder().decode(token.split('.').getOrElse(1) { "" }))) as? JsonObject
			claims?.get("exp").number()?.let(Instant::ofEpochSecond) ?: Instant.EPOCH
		} catch (_: JsonParseException) {
			Instant.EPOCH
		} catch (_: IllegalArgumentException) {
			Instant.EPOCH
		} catch (_: DateTimeException) {
			Instant.EPOCH
		}

		private val STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC)

		private fun nameOf(log: RemoteLog): String {
			fun safe(text: String) = text.replace(Regex("[^A-Za-z0-9._-]"), "_").ifEmpty { "unknown" }
			return "${safe(log.host)}-${safe(log.user)}-${STAMP.format(log.start)}.csv"
		}
	}
}

fun plain(text: String): String = text.map { if (it.isISOControl() || it == '<' || it == '>') '?' else it }.joinToString("").take(200)
