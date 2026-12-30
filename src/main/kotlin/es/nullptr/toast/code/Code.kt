package es.nullptr.toast.code

import com.intellij.openapi.util.TextRange

private val LONG = Regex("(?:--)?\\[(=*)\\[")

fun withoutComments(text: CharSequence, isLua: Boolean): CharSequence {
	val out = StringBuilder(text)
	var at = 0
	fun blank(until: Int) {
		while (at < minOf(until, text.length)) {
			if (text[at] != '\n') out[at] = ' '
			at++
		}
	}
	fun after(end: String, from: Int) = text.indexOf(end, from).let { if (it < 0) text.length else it + end.length }
	while (at < text.length) {
		val c = text[at]
		val long = if (isLua) LONG.matchAt(text, at) else null
		when {
			long != null -> blank(after("]${long.groupValues[1]}]", at))
			text.startsWith(if (isLua) "--" else "//", at) -> blank(text.indexOf('\n', at).let { if (it < 0) text.length else it })
			!isLua && text.startsWith("/*", at) -> blank(after("*/", at + 2))
			!isLua && text.startsWith("R\"", at) && (at == 0 || !text[at - 1].isLetterOrDigit()) -> {
				val open = text.indexOf('(', at)
				blank(if (open < 0) text.length else after(")" + text.subSequence(at + 2, open) + "\"", open))
			}
			c == '"' || c == '\'' && (isLua || at == 0 || !text[at - 1].isLetterOrDigit()) -> {
				var end = at + 1
				while (end < text.length && text[end] != c && text[end] != '\n') end += if (text[end] == '\\') 2 else 1
				at++
				blank(end)
				at++
			}
			else -> at++
		}
	}
	return out
}

fun closing(code: CharSequence, open: Int): Int {
	val close = when (code[open]) {
		'(' -> ')'
		'[' -> ']'
		'<' -> '>'
		else -> '}'
	}
	var depth = 0
	for (i in open until code.length) {
		if (code[i] == code[open]) depth++
		if (code[i] == close && --depth == 0) return i
	}
	return code.length
}

fun split(code: CharSequence, from: Int, to: Int, isCpp: Boolean = false): List<TextRange> {
	val parts = ArrayList<TextRange>()
	var depth = 0
	var start = from
	fun add(end: Int) {
		var (a, b) = start to end
		while (a < b && code[a].isWhitespace()) a++
		while (b > a && code[b - 1].isWhitespace()) b--
		if (a < b) parts += TextRange(a, b)
		start = end + 1
	}
	for (i in from until to) when (code[i]) {
		'(', '[', '{' -> depth++
		')', ']', '}' -> depth--
		'<' -> if (isCpp) depth++
		'>' -> if (isCpp && code.getOrNull(i - 1) != '-') depth--
		',' -> if (depth <= 0) add(i)
	}
	add(to)
	return parts
}
