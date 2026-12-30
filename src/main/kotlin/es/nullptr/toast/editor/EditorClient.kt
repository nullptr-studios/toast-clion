package es.nullptr.toast.editor

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import com.intellij.openapi.diagnostic.logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.BufferedReader
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

data class EditorState(val mode: String, val paused: Boolean, val debugger: Boolean, val canPlay: Boolean) {
	val isPlaying: Boolean get() = mode != "stopped"
}

open class EditorException(message: String) : IOException(message)

class OldEditorException : EditorException("This version of the Toast editor can't do this yet. Update it")

class EditorClient(private val scope: CoroutineScope, private val game: suspend () -> Path?, private val retryMs: Long = 1000, private val onRefused: (String) -> Unit) {
	private class Session(val socket: Socket) {
		val replies = ConcurrentHashMap<Long, CompletableDeferred<Unit>>()

		fun send(message: Map<String, Any>) {
			val bytes = (Gson().toJson(message) + "\n").toByteArray()
			synchronized(this) { socket.getOutputStream().write(bytes) }
		}
	}

	private val mutableState = MutableStateFlow<EditorState?>(null)
	private val wantsHierarchy = MutableStateFlow(false)
	private val ids = AtomicLong()

	@Volatile
	private var session: Session? = null

	val state: StateFlow<EditorState?> get() = mutableState

	@Volatile
	var onHierarchy: ((JsonObject?) -> Unit)? = null

	@Volatile
	var onBuild: ((JsonObject) -> Unit)? = null

	fun start() {
		scope.launch(Dispatchers.IO) {
			var refused: String? = null
			while (isActive) {
				try {
					val info = game()?.let { EditorInfo.read(it.toString()) }
					if (info != null && info.token != refused) try {
						talk(info)
					} catch (e: EditorException) {
						refused = info.token
						onRefused(e.message.orEmpty())
					}
				} catch (_: IOException) {
				} catch (_: CancellationException) {
					ensureActive()
				} catch (e: RuntimeException) {
					logger<EditorClient>().warn("The connection to the editor starts over", e)
				}
				delay(retryMs)
			}
		}
	}

	fun subscribeHierarchy(on: Boolean) {
		wantsHierarchy.value = on
	}

	suspend fun request(method: String, params: Map<String, Any> = emptyMap(), timeoutMs: Long? = REPLY_MS) {
		val session = session ?: throw EditorException("The editor isn't open")
		val id = ids.incrementAndGet()
		val reply = CompletableDeferred<Unit>()
		session.replies[id] = reply
		try {
			withContext(Dispatchers.IO) { session.send(mapOf("jsonrpc" to "2.0", "id" to id, "method" to method, "params" to params)) }
			if (this.session !== session) throw EditorException("The editor closed")
			if (timeoutMs == null) reply.await() else withTimeout(timeoutMs) { reply.await() }
		} catch (e: EditorException) {
			throw if (e.message == "There's no $method") OldEditorException() else e
		} catch (_: TimeoutCancellationException) {
			throw EditorException("The editor doesn't answer")
		} finally {
			session.replies.remove(id)
		}
	}

	private suspend fun talk(info: EditorInfo) = coroutineScope {
		val socket = Socket()
		val closer = launch(start = CoroutineStart.UNDISPATCHED) {
			try {
				awaitCancellation()
			} finally {
				socket.close()
			}
		}
		val session = Session(socket)
		try {
			socket.tcpNoDelay = true
			socket.connect(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), info.port), CONNECT_MS)
			socket.soTimeout = CONNECT_MS
			val reader = socket.getInputStream().bufferedReader()
			hello(session, reader, info.token)
			socket.soTimeout = 0
			this@EditorClient.session = session
			val subscriber = launch {
				var sent = false
				wantsHierarchy.collect { on ->
					if (on != sent) session.send(mapOf("jsonrpc" to "2.0", "method" to "hierarchy.subscribe", "params" to mapOf("on" to on)))
					sent = on
				}
			}
			while (true) {
				val line = reader.readLine() ?: break
				try {
					handle(session, line)
				} catch (e: CancellationException) {
					throw e
				} catch (e: RuntimeException) {
					logger<EditorClient>().warn("Can't read what the editor says", e)
				}
			}
			subscriber.cancel()
		} finally {
			this@EditorClient.session = null
			mutableState.value = null
			session.replies.values.forEach { it.completeExceptionally(EditorException("The editor closed")) }
			onHierarchy?.invoke(null)
			closer.cancel()
		}
	}

	private fun hello(session: Session, reader: BufferedReader, token: String) {
		session.send(mapOf("jsonrpc" to "2.0", "id" to 0, "method" to "hello", "params" to mapOf("token" to token)))
		val answer = parse(reader.readLine() ?: throw IOException("closed")) ?: throw EditorException("It isn't an editor")
		answer.getAsJsonObject("error")?.let { throw EditorException(it["message"]?.asString.orEmpty()) }
	}

	private fun parse(line: String): JsonObject? = try {
		JsonParser.parseString(line) as? JsonObject
	} catch (_: RuntimeException) {
		null
	}

	private fun handle(session: Session, line: String) {
		val message = parse(line) ?: return
		val params = message["params"] as? JsonObject
		when ((message["method"] as? JsonPrimitive)?.asString) {
			"state" -> if (params != null) mutableState.value = state(params)
			"hierarchy" -> if (params != null) onHierarchy?.invoke(params)
			"extensions.build" -> if (params != null) onBuild?.invoke(params)
			null -> {
				val reply = message["id"]?.takeIf { it.isJsonPrimitive }?.asString?.toLongOrNull()?.let(session.replies::remove) ?: return
				val error = message["error"] as? JsonObject
				if (error == null) reply.complete(Unit) else reply.completeExceptionally(EditorException(error["message"]?.asString.orEmpty()))
			}
		}
	}

	private fun state(json: JsonObject): EditorState {
		fun flag(key: String) = json[key]?.asBoolean == true
		return EditorState(json["mode"]?.asString ?: "stopped", flag("paused"), flag("debugger"), flag("canPlay"))
	}

	private companion object {
		const val CONNECT_MS = 5000
		const val REPLY_MS = 10_000L
	}
}
