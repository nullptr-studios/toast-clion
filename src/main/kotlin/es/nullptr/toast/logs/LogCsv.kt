package es.nullptr.toast.logs

import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path

object LogCsv {
	private const val BATCH = 5000

	private const val PART = 256 * 1024

	fun read(file: Path, onLogs: (logs: List<LogEntry>, done: Double) -> Unit) {
		val size = maxOf(Files.size(file), 1)
		Files.newInputStream(file).use { stream ->
			val counted = Counted(stream)
			var batch = ArrayList<LogEntry>(BATCH)
			val texts = Texts()
			records(counted.reader()) { fields ->
				batch += entry(fields, texts) ?: return@records true
				if (batch.size == BATCH) {
					onLogs(batch, minOf(counted.count.toDouble() / size, 1.0))
					batch = ArrayList(BATCH)
				}
				true
			}
			onLogs(batch, 1.0)
		}
	}

	fun ends(file: Path): Pair<LogEntry?, LogEntry?> = RandomAccessFile(file.toFile(), "r").use { input ->
		val head = ByteArray(minOf(input.length(), PART.toLong()).toInt()).also(input::readFully)
		val tail = if (input.length() <= PART) head else ByteArray(PART).also {
			input.seek(input.length() - PART)
			input.readFully(it)
		}
		first(String(head)) to last(String(tail))
	}

	private fun first(text: String): LogEntry? {
		var found: LogEntry? = null
		records(text.reader()) { fields ->
			found = entry(fields, Texts())
			found == null
		}
		return found
	}

	private val START = Regex("""\d+,(?:TRACE|INFO|WARN|WARNING|ERROR|CRITICAL),""", RegexOption.IGNORE_CASE)

	private fun last(text: String): LogEntry? {
		var at = text.length
		while (at >= 0) {
			val start = if (at == 0) 0 else text.lastIndexOf('\n', at - 1) + 1
			if (START.matchesAt(text, start)) return first(text.substring(start))
			if (start == 0) return null
			at = start - 1
		}
		return null
	}

	private fun entry(fields: List<String>, texts: Texts): LogEntry? {
		if (fields.size < 5) return null
		val time = fields[0].toLongOrNull()?.takeIf { it >= 0 } ?: return null
		val severity = Severity.entries.find { it.name.equals(fields[1], true) } ?: if (fields[1].equals("WARN", true)) Severity.WARNING else Severity.INFO
		val nanos = if (time < 100_000_000_000_000) time * 1_000_000 else time
		return LogEntry(nanos, severity, texts.of(fields[2]), fields[3].toIntOrNull() ?: 0, texts.of(fields[4]), fields.getOrElse(5) { "" }.trimEnd(), fields.getOrElse(6) { "" }.trim(), texts.of(fields.getOrElse(7) { "" }.trim()))
	}

	private inline fun records(input: java.io.Reader, found: (List<String>) -> Boolean) {
		val chars = CharArray(1 shl 16)
		val field = StringBuilder()
		var fields = ArrayList<String>(8)
		var isQuoted = false
		var wasQuote = false
		while (true) {
			val count = input.read(chars)
			if (count < 0) break
			for (i in 0 until count) {
				val c = chars[i]
				if (isQuoted) {
					if (wasQuote) {
						wasQuote = false
						if (c == '"') {
							field.append('"')
							continue
						}
						isQuoted = false
					} else {
						if (c == '"') wasQuote = true else field.append(c)
						continue
					}
				}
				when (c) {
					'"' -> if (field.isEmpty()) isQuoted = true else field.append(c)
					',' -> {
						fields += field.toString()
						field.setLength(0)
					}
					'\n' -> {
						if (field.endsWith('\r')) field.setLength(field.length - 1)
						fields += field.toString()
						field.setLength(0)
						if (!found(fields)) return
						fields = ArrayList(8)
					}
					else -> field.append(c)
				}
			}
		}
		if (field.isNotEmpty() || fields.isNotEmpty()) {
			fields += field.toString()
			found(fields)
		}
	}

	private class Counted(private val stream: InputStream) : InputStream() {
		var count = 0L
		override fun read(): Int = stream.read().also { if (it >= 0) count++ }
		override fun read(bytes: ByteArray, offset: Int, length: Int): Int = stream.read(bytes, offset, length).also { if (it > 0) count += it }
	}
}
