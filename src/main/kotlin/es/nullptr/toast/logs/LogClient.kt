package es.nullptr.toast.logs

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket

data class LogServer(val host: String? = null, val port: Int = LogProtocol.PORT) {
	override fun toString() = when {
		host == null -> "localhost"
		port == LogProtocol.PORT -> host
		':' in host -> "[$host]:$port"
		else -> "$host:$port"
	}

	companion object {
		fun parse(text: String): LogServer? {
			val address = text.trim()
			val (host, port) = when {
				address.startsWith("[") -> address.substring(1).substringBefore(']', "") to address.substringAfter(']').let { if (it.isEmpty()) null else it.removePrefix(":").ifEmpty { "?" } }
				address.count { it == ':' } == 1 -> address.substringBefore(':') to address.substringAfter(':')
				else -> address to null
			}
			val isValid = if (':' in host) host.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' } else host.isNotEmpty() && host.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in ".-_" }
			if (!isValid) return null
			return LogServer(host, if (port == null) LogProtocol.PORT else port.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null)
		}
	}
}

class LogClient(
	private val scope: CoroutineScope, private val server: LogServer, private val retryMs: Long = 1000, private val onState: (isConnected: Boolean) -> Unit = {}, private val onLogs: (logs: List<LogEntry>, isFirst: Boolean) -> Unit
) {
	constructor(scope: CoroutineScope, port: Int = LogProtocol.PORT, retryMs: Long = 1000, onLogs: (logs: List<LogEntry>, isFirst: Boolean) -> Unit) : this(scope, LogServer(null, port), retryMs, {}, onLogs)

	fun start() = scope.launch(Dispatchers.IO) {
		while (isActive) {
			try {
				read()
			} catch (_: IOException) {
			}
			onState(false)
			delay(retryMs)
		}
	}

	private suspend fun read() = coroutineScope {
		val socket = Socket(Proxy.NO_PROXY)
		val closer = launch(start = CoroutineStart.UNDISPATCHED) {
			try {
				awaitCancellation()
			} finally {
				socket.close()
			}
		}
		try {
			val address = if (server.host == null) InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)) else InetAddress.getByName(server.host)
			socket.connect(InetSocketAddress(address, server.port), 2000)
			onState(true)
			val input = DataInputStream(socket.getInputStream().buffered())
			val texts = Texts()
			var isFirst = true
			while (true) {
				val logs = try {
					LogProtocol.read(input, texts) ?: break
				} catch (_: LogProtocol.BadBatch) {
					continue
				}
				onLogs(logs, isFirst)
				isFirst = false
			}
		} finally {
			closer.cancel()
		}
	}
}
