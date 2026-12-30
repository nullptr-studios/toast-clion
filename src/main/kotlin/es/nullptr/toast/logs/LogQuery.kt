package es.nullptr.toast.logs

class LogQuery private constructor(val terms: List<Term>) {
	enum class Field(val key: String, val description: String) {
		ANY("", ""),
		SINK("sink:", "Part of the sink's name"),
		FILE("file:", "File and line of the source"),
		MESSAGE("msg:", "Message and details"),
		SEVERITY("sev:", "Trace, info, warning, error or critical"),
		BACKTRACE("bt:", "Functions and files in the backtrace"),
		TIME("time:", "Time of day, like 19:40")
	}

	class Term(val field: Field, val value: String, val isExcluded: Boolean, val start: Int, val keyStart: Int, val valueStart: Int, val end: Int, val isUnclosed: Boolean) {
		val isTime = value.isNotEmpty() && value.all { it in '0'..'9' || it == ':' || it == '.' || it == '-' }

		val problem: String?
			get() = when {
				isUnclosed -> "Closing quote expected"
				value.isEmpty() && this.field != Field.ANY -> "Text expected after ${this.field.key}"
				value.isEmpty() -> null
				this.field == Field.SEVERITY && Severity.entries.none { it.name.contains(value, true) } -> "Unknown severity. Use trace, info, warning, error or critical"
				this.field == Field.TIME && !isTime -> "Time expected, like 19:40 or 19:40:14.235"
				else -> null
			}

		private fun isIn(text: String) = text.contains(value, true)

		private fun hits(entry: LogEntry) = when (field) {
			Field.ANY -> isIn(entry.message) || isIn(entry.sink) || isIn(entry.location) || isIn(entry.severity.name) || isIn(entry.details) || isTime && isIn(LogTimes.clock(entry.nanos))
			Field.SINK -> isIn(entry.sink)
			Field.FILE -> isIn(entry.location)
			Field.MESSAGE -> isIn(entry.message) || isIn(entry.details)
			Field.SEVERITY -> isIn(entry.severity.name)
			Field.BACKTRACE -> isIn(entry.backtrace)
			Field.TIME -> isIn(LogTimes.clock(entry.nanos))
		}

		fun shows(entry: LogEntry) = value.isEmpty() || hits(entry) != isExcluded
	}

	fun shows(entry: LogEntry): Boolean = terms.all { it.shows(entry) }

	fun marks(field: Field): List<String> = terms.filter { !it.isExcluded && it.value.isNotEmpty() && (it.field == field || it.field == Field.ANY) }.map { it.value }

	companion object {
		private fun isSpace(c: Char) = c == ' ' || c == '\t' || c == '\n'

		fun parse(text: String): LogQuery {
			val terms = ArrayList<Term>()
			var at = 0
			while (true) {
				while (at < text.length && isSpace(text[at])) at++
				if (at >= text.length) return LogQuery(terms)
				val start = at
				val isExcluded = text[at] == '-' && at + 1 < text.length && !isSpace(text[at + 1])
				if (isExcluded) at++
				val keyStart = at
				val field = Field.entries.firstOrNull { it.key.isNotEmpty() && text.startsWith(it.key, at, true) } ?: Field.ANY
				at += field.key.length
				val valueStart = at
				if (at < text.length && text[at] == '"') {
					val close = text.indexOf('"', at + 1)
					at = if (close < 0) text.length else close + 1
					terms += Term(field, text.substring(valueStart + 1, if (close < 0) text.length else close), isExcluded, start, keyStart, valueStart, at, close < 0)
				} else {
					while (at < text.length && !isSpace(text[at])) at++
					terms += Term(field, text.substring(valueStart, at), isExcluded, start, keyStart, valueStart, at, false)
				}
			}
		}
	}
}
