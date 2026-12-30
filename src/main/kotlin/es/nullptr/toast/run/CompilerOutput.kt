package es.nullptr.toast.run

import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path

data class CompilerMessage(val kind: Kind, val text: String, val path: Path?, val line: Int, val column: Int, val details: String) {
	enum class Kind { ERROR, WARNING }
}

class CompilerOutput(private val folders: List<Path>) {
	private var pending: CompilerMessage? = null
	private val details = ArrayList<String>()
	private val known = HashSet<CompilerMessage>()

	fun line(raw: String): CompilerMessage? {
		val line = clean(raw)
		if (line.isBlank()) return null
		val found = parse(line)
		if (found == null) {
			if (pending == null) return null
			if (!goesOn(line)) return end()
			if (details.size < MAX_DETAILS) details += line
			return null
		}
		val done = end()
		pending = found
		details += line
		return done
	}

	fun end(): CompilerMessage? {
		val message = pending ?: return null
		val text = details.joinToString("\n")
		pending = null
		details.clear()
		return if (known.add(message)) message.copy(details = text) else null
	}

	private fun parse(line: String): CompilerMessage? {
		(MSVC.matchEntire(line) ?: GNU.matchEntire(line))?.let { match ->
			val (path, row, column, kind, text) = match.destructured
			if (kind == "note") return null
			return CompilerMessage(kindOf(kind), text.trim(), resolve(path), row.toIntOrNull() ?: 0, column.toIntOrNull() ?: 0, "")
		}
		SCRIPT.matchEntire(line)?.let { return CompilerMessage(CompilerMessage.Kind.ERROR, it.groupValues[3], resolve(it.groupValues[1]), it.groupValues[2].toIntOrNull() ?: 0, 0, "") }
		LEAK.matchEntire(line)?.let { return leak(it.groupValues[1], it.groupValues[2], line.trim()) }
		val (kind, said) = PLAIN.matchEntire(line)?.destructured ?: return null
		val text = said.removePrefix("error: ").trim()
		if (SOURCE.matches(text) || text.startsWith("Creating library")) return null
		return reflected(text) ?: CompilerMessage(kindOf(kind), text, null, 0, 0, "")
	}

	private fun goesOn(line: String) = line[0].isWhitespace() || NOTE.containsMatchIn(line) || line.startsWith("In file included from")

	private fun kindOf(word: String) = if (word == "warning") CompilerMessage.Kind.WARNING else CompilerMessage.Kind.ERROR

	private fun resolve(name: String): Path? = try {
		val path = Path.of(name.trim())
		if (path.isAbsolute) path.normalize() else folders.map { it.resolve(path).normalize() }.let { all -> all.firstOrNull(Files::isRegularFile) ?: all.firstOrNull() }
	} catch (_: InvalidPathException) {
		null
	}

	private fun leak(header: String, included: String, text: String): CompilerMessage {
		val path = folders.flatMap { listOf(it.resolve(header), it.resolve("src").resolve(header)) }.firstOrNull(Files::isRegularFile)
		val row = path?.let(::read)?.lines()?.indexOfFirst { "#include" in it && included in it } ?: -1
		return CompilerMessage(CompilerMessage.Kind.ERROR, text, path, row + 1, 0, "")
	}

	private fun reflected(text: String): CompilerMessage? {
		val (type, field, group) = REFLECTED.find(text)?.destructured ?: return null
		val declaration = Regex("\\bclass\\b[^;{}()]*(?:\\[\\[[^{}]*?]])?[^;{}()]*\\b${Regex.escape(type.substringAfterLast("::"))}\\b[^;{}()]*\\{")
		val member = Regex(if (field.isNotEmpty()) "\\b${Regex.escape(field)}\\b\\s*[;={]" else "\"${Regex.escape(group)}\"")
		for (header in headers()) {
			val code = read(header) ?: continue
			val start = declaration.find(code) ?: continue
			val at = member.find(code, start.range.last)?.range?.first ?: start.range.first
			val before = code.substring(0, at)
			return CompilerMessage(CompilerMessage.Kind.ERROR, text, header, before.count { it == '\n' } + 1, at - before.lastIndexOf('\n'), "")
		}
		return null
	}

	private fun headers(): List<Path> = folders.map { it.resolve("src") }.filter(Files::isDirectory).flatMap { src ->
		try {
			Files.walk(src, 12).use { all -> all.filter { it.toString().substringAfterLast('.') in HEADERS }.sorted().toList() }
		} catch (_: java.io.IOException) {
			emptyList()
		} catch (_: java.io.UncheckedIOException) {
			emptyList()
		}
	}

	private fun read(path: Path): String? = try {
		Files.readString(path)
	} catch (_: java.io.IOException) {
		null
	}

	companion object {
		private const val MAX_DETAILS = 60
		private const val KINDS = "(fatal error|error|warning|note)"
		private val HEADERS = setOf("hpp", "h", "hh", "hxx")

		private val MSVC = Regex("(?:error: )?\\s*([^()]+?(?:\\([^()]*\\)[^()]*?)*)\\((\\d+)(?:,(\\d+))?(?:[-,][\\d,]+)?\\)\\s*:\\s*$KINDS(?:\\s+[A-Za-z]+\\d+)?\\s*:\\s*(.*)")

		private val GNU = Regex("(?:error: )?\\s*((?:[A-Za-z]:)?[^:]+):(\\d+)(?::(\\d+))?:\\s*$KINDS:\\s*(.*)")
		private val SCRIPT = Regex("error: ((?:[A-Za-z]:)?[^:]+\\.lua):(\\d+): (.*)")
		private val LEAK = Regex("\\s*(\\S+) includes private header (\\S+)")
		private val PLAIN = Regex("(?:[^:]+ : |[\\w.+/\\\\-]+: )?(fatal error|error)(?:\\s+[A-Z]+\\d+)?\\s*: (.*)")
		private val SOURCE = Regex("[\\w.+/\\\\ -]+\\.(?:cpp|cc|cxx|c|ixx|cppm)")
		private val NOTE = Regex(":\\s*note\\b")
		private val REFLECTED = Regex("^([\\w:]+): (?:reflected field '(\\w+)'|group name '([^']*)')")
		private val ESCAPE = Regex("\\u001B\\[[0-9;?]*[A-Za-z]")
		private val PERCENT = Regex("^\\[\\s*(\\d+)%]:\\s*")

		fun clean(line: String): String = line.replace(ESCAPE, "").trimEnd()

		fun fraction(line: String): Double? = PERCENT.find(line)?.let { it.groupValues[1].toInt().coerceAtMost(100) / 100.0 }
	}
}
