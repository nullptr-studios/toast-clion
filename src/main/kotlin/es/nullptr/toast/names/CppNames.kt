package es.nullptr.toast.names

import com.intellij.openapi.util.TextRange
import es.nullptr.toast.code.closing
import es.nullptr.toast.code.split

internal class Receiver(val type: String?)

internal fun find(text: CharSequence, word: String): List<TextRange> {
	val found = ArrayList<TextRange>()
	var at = text.indexOf(word)
	while (at >= 0) {
		val end = at + word.length
		if ((at == 0 || !WordIndex.isPart(text[at - 1])) && (end == text.length || !WordIndex.isPart(text[end]))) found += TextRange(at, end)
		at = text.indexOf(word, end)
	}
	return found
}

internal class CppNames(private val types: Types, text: CharSequence) {
	private val source = CppCode.parse(text)
	private val code = source.code
	private val text = source.text

	fun occurrences(words: Collection<String>): List<Occurrence> = words.flatMap { word ->
		find(text, word).mapNotNull { range -> if (code[range.startOffset] == text[range.startOffset]) inCode(word, range) else inString(word, range) }
	}

	private fun spaces(offset: Int) = source.namespacesAt(offset) + source.using
	private fun type(written: String, offset: Int) = types.resolve(written, spaces(offset))

	private fun around(offset: Int): TypeInfo? {
		val owner = source.functionAt(offset)?.owner
		if (owner != null) return type(owner, offset)
		return source.classAt(offset)?.let { types.type(it.full) }
	}

	private fun inCode(word: String, range: TextRange): Occurrence? {
		val from = range.startOffset
		if (source.isInEnum(from)) return null
		val before = back(from)
		for (type in source.classes) {
			if (type.range == range) return types.type(type.full)?.let(types::nameOf)?.let { Occurrence(range, UseKind.CPP_DECLARATION, Meaning.of(it)!!) }
			if (type.members.any { it.range == range } && word != type.name) return Occurrence(range, UseKind.CPP_DECLARATION, Meaning.of(types.member(type.full, word)) ?: return null)
		}
		if (endsWith(before, "::")) {
			val scope = path(before - 2)
			val isDefinition = source.functions.any { it.name == range }
			val kind = if (isDefinition) UseKind.CPP_DEFINITION else UseKind.CPP_USE
			(type("$scope::$word", from) ?: type(scope, from)?.takeIf { it.name == word })?.let { return Occurrence(range, UseKind.CPP_USE, Meaning.of(types.nameOf(it)) ?: return null) }
			val type = (if (isDefinition) type(scope, from) else type(scope, from)) ?: return null
			return Occurrence(range, kind, Meaning.of(types.member(type.full, word)) ?: return null)
		}
		if (endsWith(before, ".") && !endsWith(before, "...") || endsWith(before, "->")) {
			val end = back(before - if (endsWith(before, "->")) 2 else 1)
			val receiver = if (end == 0 || code[end - 1] in "{(,") null else receiver(end, 0)
			if (receiver == null) return Occurrence(range, UseKind.CPP_USE, Meaning.UNKNOWN)
			return Occurrence(range, UseKind.CPP_USE, Meaning.of(types.member(receiver.type ?: return null, word)) ?: return null)
		}
		val type = around(from)
		if (type != null && types.declaration(type.full, word) != null && word != type.name && !isVariable(word, range)) {
			return Occurrence(range, UseKind.CPP_USE, Meaning.of(types.member(type.full, word)) ?: return null)
		}
		if (source.local(word, from) != null) return null
		return Occurrence(range, UseKind.CPP_USE, Meaning.of(type(word, from)?.let(types::nameOf)) ?: return null)
	}

	private fun isVariable(word: String, range: TextRange): Boolean {
		val function = source.functionAt(range.startOffset)
		if (function != null && range.startOffset in function.parameters.endOffset until function.body.startOffset) {
			val before = code.getOrNull(back(range.startOffset) - 1)
			val after = code.getOrNull(skip(range.endOffset))
			if ((before == ':' || before == ',') && (after == '(' || after == '{')) return false
		}
		return source.local(word, range.startOffset) != null
	}

	private fun inString(word: String, range: TextRange): Occurrence? {
		val open = text.lastIndexOf('"', range.startOffset - 1)
		val close = text.indexOf('"', range.endOffset)
		if (open < 0 || close < 0 || code[open] != '"' || code[close] != '"') return null
		if (isInAttribute(open)) return null
		val content = text.substring(open + 1, close)
		if (content != word) {
			if (!content.endsWith("::$word") || close != range.endOffset) return null
			return Occurrence(range, UseKind.CPP_STRING, Meaning.of(types.type(content)?.let(types::nameOf)) ?: return null)
		}
		val call = bracket(open)?.let { bracket -> CALL.find(code.subSequence(maxOf(0, bracket - 200), bracket))?.let { bracket to it } }
		val function = call?.second?.groupValues?.get(1)
		if (call != null && (function == "connect" || function == "disconnect")) {
			val target = split(code, call.first + 1, open).firstOrNull() ?: return Occurrence(range, UseKind.CPP_HANDLER, Meaning.UNKNOWN)
			return handler(word, range, receiver(target.endOffset, 0))
		}
		if (call != null && function == "call" && split(code, call.first + 1, open).isEmpty()) {
			val at = back(call.first - (call.second.value.length - call.second.value.indexOf("call")))
			val receiver = if (endsWith(at, "->")) receiver(back(at - 2), 0) else if (endsWith(at, ".")) receiver(back(at - 1), 0) else around(open)?.let { Receiver(it.full) }
			return handler(word, range, receiver)
		}
		return Occurrence(range, UseKind.CPP_STRING, Meaning.UNKNOWN)
	}

	private fun handler(word: String, range: TextRange, target: Receiver?): Occurrence {
		val type = target?.type ?: return Occurrence(range, UseKind.CPP_HANDLER, Meaning.UNKNOWN)
		return Occurrence(range, UseKind.CPP_HANDLER, Meaning(setOfNotNull(types.member(type, word)), setOf(type)))
	}

	private fun isInAttribute(at: Int): Boolean {
		val open = code.lastIndexOf("[[", at)
		return open >= 0 && code.indexOf("]]", open).let { it < 0 || it > at } && code.subSequence(open, at).none { it == ';' || it == '{' || it == '}' }
	}

	private fun bracket(at: Int): Int? {
		var depth = 0
		for (i in at - 1 downTo maxOf(0, at - 400)) when (code[i]) {
			')', '}' -> depth++
			'{' -> if (depth-- == 0) return null
			'(' -> if (depth-- == 0) return i
			';' -> if (depth == 0) return null
		}
		return null
	}

	private fun back(from: Int): Int {
		var at = from
		while (at > 0 && code[at - 1].isWhitespace()) at--
		return at
	}

	private fun skip(from: Int): Int {
		var at = from
		while (at < code.length && code[at].isWhitespace()) at++
		return at
	}

	private fun endsWith(end: Int, what: String) = end >= what.length && code.startsWith(what, end - what.length)

	private fun wordBefore(end: Int): Int {
		var at = end
		while (at > 0 && WordIndex.isPart(code[at - 1])) at--
		return at
	}

	private fun path(end: Int): String {
		val names = ArrayList<String>()
		var at = back(end)
		while (true) {
			val from = wordBefore(at)
			if (from == at) break
			names.add(0, code.substring(from, at))
			at = back(from)
			if (!endsWith(at, "::")) break
			at = back(at - 2)
		}
		return names.joinToString("::")
	}

	private fun receiver(end: Int, depth: Int): Receiver? {
		if (depth > 8 || end <= 0) return null
		if (code[end - 1] == ')') {
			val open = open(end - 1, '(', ')') ?: return null
			val name = back(open)
			if (name > 0 && code[name - 1] == '>') return open(name - 1, '<', '>')?.let { inside -> split(code, inside + 1, name - 1, true).firstOrNull() }?.let { type(code.substring(it.startOffset, it.endOffset), end) }?.let { Receiver(it.full) }
			val from = wordBefore(name)
			return if (from == name) receiver(back(end - 1), depth + 1) else member(from, name, depth)?.takeIf { it.kind == MemberKind.METHOD }?.let { ofType(it.type, end) }
		}
		if (code[end - 1] == ']') return open(end - 1, '[', ']')?.let { receiver(back(it), depth + 1) }
		val from = wordBefore(end)
		if (from == end) return null
		val word = code.substring(from, end)
		if (word == "this") return around(from)?.let { Receiver(it.full) }
		val before = back(from)
		if (!endsWith(before, ".") && !endsWith(before, "->") && !endsWith(before, "::")) source.local(word, from)?.let { local ->
			if (Regex("\\bauto\\b") !in local.type) return ofType(local.type, from)
			return MADE.findAll(local.value).firstNotNullOfOrNull { type(it.groupValues[1], from) }?.let { Receiver(it.full) }
		}
		return member(from, end, depth)?.let { ofType(it.type, from) }
	}

	private fun member(from: Int, end: Int, depth: Int): TypeMember? {
		val word = code.substring(from, end)
		val before = back(from)
		val type = when {
			endsWith(before, "->") -> receiver(back(before - 2), depth + 1)?.type
			endsWith(before, ".") -> receiver(back(before - 1), depth + 1)?.type
			endsWith(before, "::") -> type(path(before - 2), from)?.full
			else -> around(from)?.full
		} ?: return null
		return types.declaration(type, word)
	}

	private fun open(close: Int, opening: Char, closing: Char): Int? {
		var depth = 0
		for (i in close downTo 0) {
			if (code[i] == closing) depth++
			if (code[i] == opening && --depth == 0) return i
		}
		return null
	}

	private fun ofType(written: String, offset: Int): Receiver? {
		var type = written.replace(QUALIFIERS, " ").trim().trimEnd('*', '&', ' ')
		while (true) {
			val open = type.indexOf('<')
			if (open < 0 || type.substring(0, open).trim().substringAfterLast("::") !in WRAPPERS) break
			type = split(type, open + 1, closing(type, open), true).firstOrNull()?.substring(type)?.trimEnd('*', '&', ' ') ?: return null
		}
		type(type, offset)?.let { return Receiver(it.full) }
		return if (type.isEmpty() || type == "auto" || type.first().isUpperCase() && "::" !in type) null else Receiver(null)
	}

	private companion object {
		val CALL = Regex("\\b(\\w+)\\s*$")
		val MADE = Regex("<\\s*(?:const\\s+)?([\\w:]+)\\s*[*&]?\\s*>")
		val QUALIFIERS = Regex("\\b(?:const|static|constexpr|mutable|volatile|inline|typename|class|struct)\\b")
		val WRAPPERS = setOf("Box", "vector", "unique_ptr", "shared_ptr", "weak_ptr", "optional", "reference_wrapper", "span", "array", "deque", "list", "set", "unordered_set")
	}
}
