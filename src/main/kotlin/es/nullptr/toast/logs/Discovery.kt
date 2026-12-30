package es.nullptr.toast.logs

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress

class Discovery(private val to: InetSocketAddress = InetSocketAddress(InetAddress.getByAddress(byteArrayOf(-1, -1, -1, -1)), PORT), private val self: String? = null, private val everyMs: Long = 2000, private val onFound: (List<Found>) -> Unit) {
	data class Found(val name: String, val server: LogServer)

	fun start(scope: CoroutineScope) = scope.launch(Dispatchers.IO) {
		try {
			search()
		} catch (_: IOException) {
		}
	}

	private suspend fun search() = coroutineScope {
		val socket = DatagramSocket()
		socket.broadcast = true
		launch(start = CoroutineStart.UNDISPATCHED) {
			try {
				awaitCancellation()
			} finally {
				socket.close()
			}
		}
		launch {
			while (isActive) {
				try {
					socket.send(DatagramPacket(QUESTION, QUESTION.size, to))
				} catch (_: IOException) {
				}
				delay(everyMs)
			}
		}
		val self = self ?: try {
			InetAddress.getLocalHost().hostName
		} catch (_: IOException) {
			""
		}
		val seen = LinkedHashMap<LogServer, Pair<String, Long>>()
		var before = emptyList<Found>()
		socket.soTimeout = everyMs.toInt()
		val packet = DatagramPacket(ByteArray(256), 256)
		while (isActive) {
			val now = System.nanoTime() / 1_000_000
			try {
				packet.length = 256
				socket.receive(packet)
				val (name, port) = answer(String(packet.data, 0, packet.length)) ?: continue
				if (!name.equals(self, true)) seen[LogServer(packet.address.hostAddress, port)] = name to now
			} catch (_: java.net.SocketTimeoutException) {
			} catch (e: IOException) {
				if (socket.isClosed) throw e
				delay(everyMs)
			}
			seen.values.removeIf { now - it.second > 3 * everyMs }
			val found = seen.map { (server, by) -> Found(by.first, server) }.sortedBy { it.name.lowercase() }.take(50)
			if (found != before) onFound(found)
			before = found
		}
	}

	companion object {
		const val PORT = 12802
		private val QUESTION = "toast-log?".toByteArray()

		fun answer(text: String): Pair<String, Int>? {
			val (port, name) = Regex("toast-log/1 (\\d{1,5}) (.+)", RegexOption.DOT_MATCHES_ALL).matchEntire(text.trimEnd(' ', '\r', '\n', '\u0000'))?.destructured ?: return null
			return if (port.toInt() in 1..65535 && name.length <= 64) plain(name) to port.toInt() else null
		}
	}
}
