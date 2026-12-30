package es.nullptr.toast.logs

import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException

enum class Severity { TRACE, INFO, WARNING, ERROR, CRITICAL }

data class LogEntry(val nanos: Long, val severity: Severity, val file: String, val line: Int, val sink: String, val message: String, val details: String, val backtrace: String) {
	val location: String get() = if (file.isEmpty()) "" else if (line > 0) "$file:$line" else file

	fun asText(): String = buildString {
		append("[$severity] ").append(listOf(sink, location, LogTimes.full(nanos)).filter { it.isNotEmpty() }.joinToString("  ")).append('\n').append(message)
		if (details.isNotEmpty()) append("\n\n").append(details)
		if (backtrace.isNotEmpty()) append("\n\nBacktrace:\n").append(backtrace)
	}
}

class Texts {
	private val known = HashMap<String, String>()

	fun of(text: String): String {
		if (known.size > 50_000) known.clear()
		return known.getOrPut(text) { text }
	}
}

object LogProtocol {
	const val PORT = 12801
	private const val MAX_FRAME = 64 shl 20

	class BadBatch(message: String) : IOException(message)

	fun read(input: DataInputStream, texts: Texts = Texts()): List<LogEntry>? {
		var size: Int
		do {
			size = try {
				input.readInt()
			} catch (_: EOFException) {
				return null
			}
		} while (size == 0)
		if (size !in 1..MAX_FRAME) throw IOException("A batch of $size bytes isn't one")
		val bytes = ByteArray(size)
		input.readFully(bytes)
		return batch(bytes, texts)
	}

	fun batch(bytes: ByteArray, texts: Texts = Texts()): List<LogEntry> {
		val logs = ArrayList<LogEntry>()
		Message(bytes, 0, bytes.size).fields { number, _, message -> if (number == 1 && message != null) logs += entry(message, texts) }
		return logs
	}

	private fun entry(message: Message, repeated: Texts): LogEntry {
		var nanos = 0L
		var severity = 0L
		var line = 0L
		val texts = Array(9) { "" }
		message.fields { number, value, inner ->
			when (number) {
				1 -> nanos = value
				2 -> severity = value
				4 -> line = value
				in 3..8 -> texts[number] = inner?.text().orEmpty()
			}
		}
		return LogEntry(nanos, Severity.entries.getOrElse(severity.toInt()) { Severity.INFO }, repeated.of(texts[3]), line.toInt(), repeated.of(texts[5]), texts[6].trimEnd(), texts[7].trim(), repeated.of(texts[8].trim()))
	}

	private class Message(private val bytes: ByteArray, private var at: Int, private val end: Int) {
		fun text() = String(bytes, at, end - at)

		fun fields(found: (number: Int, value: Long, message: Message?) -> Unit) {
			while (at < end) {
				val key = number()
				val field = (key ushr 3).toInt()
				when ((key and 7).toInt()) {
					0 -> found(field, number(), null)
					1 -> skip(8)
					2 -> {
						val size = number()
						if (size < 0 || size > end - at) throw BadBatch("A field goes past its message")
						val from = at
						at += size.toInt()
						found(field, 0, Message(bytes, from, at))
					}
					5 -> skip(4)
					else -> throw BadBatch("It isn't a log")
				}
			}
		}

		private fun skip(count: Int) {
			if (count > end - at) throw BadBatch("A field goes past its message")
			at += count
		}

		private fun number(): Long {
			var value = 0L
			for (shift in 0..63 step 7) {
				if (at >= end) throw BadBatch("A number goes past its message")
				val byte = bytes[at++].toInt()
				value = value or ((byte and 127).toLong() shl shift)
				if (byte >= 0) return value
			}
			throw BadBatch("A number is too long")
		}
	}
}
