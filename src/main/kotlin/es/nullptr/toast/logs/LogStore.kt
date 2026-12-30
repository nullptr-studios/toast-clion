package es.nullptr.toast.logs

import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException

data class LogFilter(val severities: Set<Severity> = Severity.entries.toSet(), val hidden: Map<String, Set<Severity>> = emptyMap(), val text: String = "", val isRegex: Boolean = false) {
	val query: LogQuery? = if (isRegex || text.isBlank()) null else LogQuery.parse(text)

	private val pattern: Pattern? = if (!isRegex || text.isEmpty()) null else try {
		Pattern.compile(text, Pattern.CASE_INSENSITIVE)
	} catch (_: PatternSyntaxException) {
		null
	}

	@Volatile
	private var isTooSlow = false

	val isWrong: Boolean get() = isRegex && text.isNotEmpty() && pattern == null || isTooSlow

	val hasText: Boolean get() = query != null || pattern != null

	fun shows(entry: LogEntry): Boolean = entry.severity in severities && hidden[entry.sink]?.contains(entry.severity) != true && query?.shows(entry) != false &&
		(pattern == null || has(entry.message) || has(entry.location) || has(entry.sink) || has(entry.details))

	fun shown(sink: String): Set<Severity> = Severity.entries.toSet() - hidden[sink].orEmpty()

	fun withSinks(sinks: Iterable<String>, shown: (String) -> Set<Severity>): LogFilter {
		val next = LinkedHashMap(hidden)
		for (sink in sinks) {
			val rest = Severity.entries.toSet() - shown(sink)
			if (rest.isEmpty()) next.remove(sink) else next[sink] = rest
		}
		return copy(hidden = next)
	}

	fun only(sink: String, sinks: Iterable<String>): LogFilter {
		val isAlone = shown(sink).isNotEmpty() && sinks.all { it == sink || shown(it).isEmpty() }
		return withSinks(sinks + sink) { if (isAlone || it == sink) Severity.entries.toSet() else emptySet() }
	}

	fun marks(text: String, field: LogQuery.Field): List<IntRange> {
		if (pattern != null) return if (field == LogQuery.Field.TIME) emptyList() else try {
			val matcher = pattern.matcher(Limited(text, IntArray(1)))
			generateSequence { if (matcher.find()) matcher.start() until matcher.end() else null }.filter { !it.isEmpty() }.take(20).toList()
		} catch (_: TooSlow) {
			emptyList()
		} catch (_: StackOverflowError) {
			emptyList()
		}
		val words = query?.marks(field)?.takeIf { it.isNotEmpty() } ?: return emptyList()
		val found = ArrayList<IntRange>()
		var at = 0
		while (found.size < 20) {
			val next = words.mapNotNull { word -> text.indexOf(word, at, true).takeIf { it >= 0 }?.let { it until it + word.length } }.minWithOrNull(compareBy({ it.first }, { -it.last })) ?: break
			found += next
			at = next.last + 1
		}
		return found
	}

	private fun has(text: String): Boolean = try {
		pattern!!.matcher(Limited(text, IntArray(1))).find()
	} catch (_: TooSlow) {
		isTooSlow = true
		false
	} catch (_: StackOverflowError) {
		isTooSlow = true
		false
	}

	private class TooSlow : RuntimeException(null, null, false, false)

	private class Limited(private val text: CharSequence, private val reads: IntArray) : CharSequence {
		override val length get() = text.length
		override fun subSequence(startIndex: Int, endIndex: Int) = Limited(text.subSequence(startIndex, endIndex), reads)
		override fun toString() = text.toString()
		override fun get(index: Int): Char {
			if (++reads[0] > 200_000 + 50 * text.length) throw TooSlow()
			return text[index]
		}
	}
}

class LogStore(private val cap: Int = 100_000) {
	private var all = ArrayList<LogEntry>()
	private var shown = ArrayList<LogEntry>()

	private var cleared: ArrayList<LogEntry>? = null
	private var clearedOrigin: Long? = null

	val visible: List<LogEntry> get() = shown
	var filter = LogFilter()
		private set
	val size: Int get() = all.size

	var origin: Long? = null
		private set

	var dropped = 0
		private set

	private var perSink = HashMap<String, IntArray>()

	val counts: Map<String, List<Int>> get() = perSink.mapValuesTo(java.util.TreeMap(String.CASE_INSENSITIVE_ORDER.thenBy { it })) { it.value.toList() }

	private val seenFiles = LinkedHashSet<String>()

	val files: Set<String> get() = LinkedHashSet(seenFiles)

	fun filter(value: LogFilter, isOutdated: () -> Boolean = { false }): Boolean {
		val next = ArrayList<LogEntry>()
		for ((i, entry) in all.withIndex()) {
			if (i % 256 == 0 && isOutdated()) return false
			if (value.shows(entry)) next += entry
		}
		filter = value
		shown = next
		return true
	}

	fun startOver() {
		take(ArrayList())
		cleared = null
		origin = null
		dropped = 0
		perSink = HashMap()
		seenFiles.clear()
	}

	fun clear() {
		if (all.isEmpty()) return
		cleared = all
		clearedOrigin = origin
		origin = null
		take(ArrayList())
	}

	fun restore() {
		val old = cleared ?: return
		cleared = null
		origin = clearedOrigin
		take(ArrayList<LogEntry>(old.size + all.size).apply {
			addAll(old)
			addAll(all)
		})
		trim()
	}

	private fun take(entries: ArrayList<LogEntry>) {
		all = entries
		shown = entries.filterTo(ArrayList(), filter::shows)
		recount()
	}

	fun add(logs: List<LogEntry>): List<LogEntry>? {
		if (origin == null) origin = logs.firstOrNull()?.nanos
		all.addAll(logs)
		val added = logs.filter(filter::shows)
		shown.addAll(added)
		logs.forEach(::count)
		return if (trim()) null else added
	}

	private fun trim(): Boolean {
		if (all.size <= cap) return false
		val gone = all.size - cap + cap / 10
		val old = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<LogEntry, Boolean>()).apply { addAll(all.subList(0, gone)) }
		all = ArrayList(all.subList(gone, all.size))
		shown = ArrayList(shown.dropWhile { it in old })
		dropped += gone
		recount()
		return true
	}

	private fun count(entry: LogEntry) {
		perSink.getOrPut(entry.sink) { IntArray(Severity.entries.size) }[entry.severity.ordinal]++
		if (entry.file.isNotEmpty() && seenFiles.size < 2000) seenFiles += entry.file.substringAfterLast('/').substringAfterLast('\\')
	}

	private fun recount() {
		perSink.values.forEach { it.fill(0) }
		all.forEach(::count)
	}
}
