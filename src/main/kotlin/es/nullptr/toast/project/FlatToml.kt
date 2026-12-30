package es.nullptr.toast.project

class FlatToml private constructor(private val values: Map<String, Value>) {
	private class Value(val range: IntRange, val content: Any?)

	val keys: Set<String> get() = values.keys

	fun string(key: String): String? = values[key]?.content as? String

	fun strings(key: String): List<String>? = (values[key]?.content as? List<*>)?.filterIsInstance<String>()

	companion object {
		fun parse(text: String): FlatToml? = try {
			Reader(text).root()
		} catch (_: Malformed) {
			null
		}

		fun set(text: String, key: String, value: String): String? {
			val quoted = quote(value)
			parse(text)?.values?.get(key)?.let { return text.replaceRange(it.range, quoted) }
			val reader = Reader(text)
			try {
				reader.root()
			} catch (_: Malformed) {
				return null
			}
			val eol = if (text.contains("\r\n")) "\r\n" else "\n"
			val before = text.substring(0, reader.at)
			val gap = if (before.isEmpty() || before.endsWith('\n')) "" else eol
			return before + gap + "$key = $quoted$eol" + text.substring(reader.at)
		}

		fun quote(value: String): String = buildString {
			append('"')
			for (c in value) when {
				c == '"' || c == '\\' -> append('\\').append(c)
				c == '\n' -> append("\\n")
				c == '\r' -> append("\\r")
				c == '\t' -> append("\\t")
				c < ' ' -> append("\\u%04x".format(c.code))
				else -> append(c)
			}
			append('"')
		}
	}

	private class Malformed : Exception()

	private class Reader(private val text: String) {
		var at = 0

		fun root(): FlatToml {
			val values = LinkedHashMap<String, Value>()
			while (true) {
				val line = at
				skip(lines = true)
				if (at >= text.length) break
				if (text[at] == '[') {
					at = if (values.isEmpty()) line else text.indexOf('\n', values.values.last().range.last).let { if (it < 0) text.length else it + 1 }
					break
				}
				val key = key()
				skip(lines = false)
				if (next() != '=') throw Malformed()
				skip(lines = false)
				val start = at
				val content = value()
				if (values.put(key, Value(start until at, content)) != null) throw Malformed()
				skip(lines = false)
				if (at < text.length && text[at] != '\n') throw Malformed()
			}
			return FlatToml(values)
		}

		private fun next(): Char = if (at < text.length) text[at++] else throw Malformed()

		private fun skip(lines: Boolean) {
			while (at < text.length) {
				val c = text[at]
				if (c == '#') {
					while (at < text.length && text[at] != '\n') at++
				} else if (c == ' ' || c == '\t' || c == '\r' || c == '\uFEFF' || lines && c == '\n') at++
				else return
			}
		}

		private fun key(): String {
			if (text[at] == '"' || text[at] == '\'') return string()
			val start = at
			while (at < text.length && (text[at].isLetterOrDigit() || text[at] in "_-.")) at++
			if (at == start) throw Malformed()
			return text.substring(start, at)
		}

		private fun value(): Any? = when (if (at < text.length) text[at] else throw Malformed()) {
			'"', '\'' -> string()
			'[' -> array()
			'{' -> {
				inline()
				null
			}
			else -> {
				val start = at
				while (at < text.length && text[at] !in ",]}#\n\r") at++
				if (!BARE.matches(text.substring(start, at).trimEnd())) throw Malformed()
				null
			}
		}

		private fun array(): List<Any?> {
			at++
			val items = ArrayList<Any?>()
			while (true) {
				skip(lines = true)
				if (at < text.length && text[at] == ']') {
					at++
					return items
				}
				items += value()
				skip(lines = true)
				when (next()) {
					',' -> continue
					']' -> return items
					else -> throw Malformed()
				}
			}
		}

		private fun inline() {
			at++
			while (true) {
				skip(lines = false)
				if (at < text.length && text[at] == '}') {
					at++
					return
				}
				if (at >= text.length) throw Malformed()
				key()
				skip(lines = false)
				if (next() != '=') throw Malformed()
				skip(lines = false)
				value()
				skip(lines = false)
				when (next()) {
					',' -> continue
					'}' -> return
					else -> throw Malformed()
				}
			}
		}

		private fun string(): String {
			val quote = next()
			val triple = text.startsWith("$quote$quote", at)
			if (triple) at += 2
			return buildString {
				while (true) {
					val c = next()
					when {
						c == quote && !triple -> return@buildString
						c == quote && text.startsWith("$quote$quote", at) -> {
							at += 2
							return@buildString
						}
						c == '\n' && !triple -> throw Malformed()
						c == '\\' && quote == '"' -> escape()
						else -> append(c)
					}
				}
			}
		}

		private fun StringBuilder.escape() {
			when (val c = next()) {
				'n' -> append('\n')
				't' -> append('\t')
				'r' -> append('\r')
				'b' -> append('\b')
				'f' -> append('\u000C')
				'"', '\\' -> append(c)
				'u', 'U' -> {
					val size = if (c == 'u') 4 else 8
					if (at + size > text.length) throw Malformed()
					val code = text.substring(at, at + size).toIntOrNull(16) ?: throw Malformed()
					if (!Character.isValidCodePoint(code)) throw Malformed()
					appendCodePoint(code)
					at += size
				}
				'\r', '\n' -> while (at < text.length && text[at].isWhitespace()) at++
				else -> throw Malformed()
			}
		}
	}
}

private val BARE = Regex("[-+0-9A-Za-z_.: ]+")
