package es.nullptr.toast.names

import com.intellij.openapi.util.TextRange
import es.nullptr.toast.code.closing
import es.nullptr.toast.code.split
import es.nullptr.toast.code.withoutComments

enum class MemberKind { FIELD, METHOD, SIGNAL }

data class CppMember(val name: String, val range: TextRange, val type: String, val kind: MemberKind, val isReflected: Boolean, val start: Int)

class CppClass(val name: String, val full: String, val range: TextRange, val bases: List<String>, val start: Int, val body: TextRange, val isNode: Boolean, val isEvent: Boolean, val members: List<CppMember>)

class CppFunction(val owner: String?, val name: TextRange, val parameters: TextRange, val body: TextRange) {
	val range: TextRange get() = TextRange(minOf(name.startOffset, parameters.startOffset), body.endOffset)
}

class CppCode private constructor(val text: CharSequence) {
	private enum class Kind { NAMESPACE, CLASS, FUNCTION, ENUM, OTHER }
	private class Scope(val kind: Kind, val open: Int, val head: Int, val name: String = "", val made: Building? = null, val function: Declared? = null)
	private class Building(val name: String, val full: String, val range: TextRange, val bases: List<String>, val start: Int, val isNode: Boolean, val isEvent: Boolean, val members: MutableList<CppMember> = ArrayList())
	private class Declared(val owner: String?, val name: TextRange, val parameters: TextRange, val type: String)

	val code: CharSequence = withoutComments(text, false).let { DIRECTIVE.replace(it) { match -> match.value.map { c -> if (c == '\n') c else ' ' }.joinToString("") } }

	private val plain: CharSequence = StringBuilder(code).also { out ->
		for (match in ATTRIBUTE.findAll(code)) for (i in match.range) if (out[i] != '\n') out[i] = ' '
	}

	val classes = ArrayList<CppClass>()
	val functions = ArrayList<CppFunction>()

	private val declared = ArrayList<TextRange>()
	private val namespaces = ArrayList<Pair<String, TextRange>>()
	private val blocks = ArrayList<TextRange>()
	private val enums = ArrayList<TextRange>()

	val using: List<String> = USING.findAll(code).map { it.groupValues[1] }.toList()

	init {
		scan()
	}

	private fun scan() {
		val scopes = ArrayList<Scope>()
		var head = 0
		var brackets = 0
		var at = 0
		fun isInCode() = scopes.lastOrNull()?.kind.let { it == Kind.FUNCTION || it == Kind.OTHER }
		while (at < plain.length) {
			when (plain[at]) {
				'(' -> brackets++
				')' -> brackets--
				'{' -> {
					val scope = if (isInCode() || brackets > 0) Scope(Kind.OTHER, at, head) else open(head, at, scopes)
					if (scope.kind == Kind.FUNCTION) scopes.lastOrNull()?.let { member(it, head, at, scope.function) }
					scopes += scope
					if (scope.kind != Kind.OTHER) {
						head = at + 1
						brackets = 0
					}
				}
				'}' -> scopes.removeLastOrNull()?.let { scope ->
					close(scope, at + 1)
					if (scope.kind != Kind.OTHER) {
						head = at + 1
						brackets = 0
					}
				}
				';' -> if (!isInCode()) {
					statement(head, at, scopes.lastOrNull())
					head = at + 1
					brackets = 0
				}
				':' -> if (!isInCode() && plain.subSequence(head, at).trim() in ACCESS) head = at + 1
			}
			at++
		}
		while (scopes.isNotEmpty()) close(scopes.removeLast(), plain.length)
		classes.sortBy { it.start }
		functions.sortBy { it.body.startOffset }
	}

	private fun open(head: Int, at: Int, scopes: List<Scope>): Scope {
		val before = plain.subSequence(head, at)
		NAMESPACE.find(before)?.let { return Scope(Kind.NAMESPACE, at, head, it.groupValues[1].replace(Regex("\\s"), "")) }
		val function = function(head, at)
		if (function == null) {
			val match = CLASS.findAll(before).lastOrNull()?.takeIf { !ENUM.containsMatchIn(before) && '=' !in before }
			val name = match?.groups?.get(1) ?: return Scope(if (ENUM.containsMatchIn(before)) Kind.ENUM else Kind.OTHER, at, head)
			val written = match.groups[2]?.let { split(plain, head + it.range.first, head + it.range.last + 1, true) }.orEmpty()
			val bases = written.map { part -> plain.substring(part.startOffset, part.endOffset).replace(NOISE, "").trim() }.filter { it.isNotEmpty() }
			val space = scopes.lastOrNull { it.kind == Kind.NAMESPACE && it.name.isNotEmpty() }?.name
			val made = Building(name.value, if (space == null) name.value else "$space::${name.value}", TextRange(head + name.range.first, head + name.range.last + 1), bases, head + skip(before),
				NODE.containsMatchIn(code.subSequence(head, at)), bases.any { it.replace(Regex("\\s"), "").let { base -> base == "Event<${name.value}>" || base.endsWith("::Event<${name.value}>") } })
			return Scope(Kind.CLASS, at, head, name.value, made)
		}
		val rest = plain.subSequence(function.parameters.endOffset, at)
		if (INITIALIZERS.containsMatchIn(rest) && rest.trimEnd().last().let { it.isLetterOrDigit() || it == '_' || it == '>' }) return Scope(Kind.OTHER, at, head)
		return Scope(Kind.FUNCTION, at, head, function = function)
	}

	private fun skip(text: CharSequence) = text.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)

	private fun close(scope: Scope, end: Int) {
		blocks += TextRange(scope.open, end)
		when (scope.kind) {
			Kind.NAMESPACE -> namespaces += scope.name to TextRange(scope.open, end)
			Kind.CLASS -> scope.made!!.let { classes += CppClass(it.name, it.full, it.range, it.bases, it.start, TextRange(scope.open, end), it.isNode, it.isEvent, it.members) }
			Kind.FUNCTION -> scope.function!!.let { functions += CppFunction(it.owner, it.name, it.parameters, TextRange(scope.open, end)) }
			Kind.ENUM -> enums += TextRange(scope.open, end)
			Kind.OTHER -> Unit
		}
	}

	private fun function(from: Int, to: Int): Declared? {
		OPERATOR.find(plain.subSequence(from, to))?.let { match ->
			val open = from + match.range.last
			return Declared(null, TextRange(from + match.range.first, from + match.range.first + 8), TextRange(open, minOf(closing(plain, open) + 1, plain.length)), "")
		}
		var depth = 0
		var open = from
		while (open < to && (plain[open] != '(' || depth > 0)) {
			when (plain[open++]) {
				'<' -> depth++
				'>' -> if (depth > 0) depth--
				'=' -> if (depth == 0) return null
			}
		}
		if (open == to) return null
		val match = FUNCTION_NAME.find(plain.subSequence(from, open)) ?: return null
		val name = match.groups[2]!!
		val close = closing(plain, open).coerceAtMost(to)
		return Declared(match.groups[1]?.value?.replace(Regex("\\s"), "")?.removeSuffix("::"), TextRange(from + name.range.first, from + name.range.last + 1), TextRange(open, minOf(close + 1, plain.length)), plain.subSequence(from, from + match.range.first).trim().toString())
	}

	private fun statement(from: Int, to: Int, scope: Scope?) {
		val function = function(from, to)
		if (function != null) declared += function.parameters
		member(scope ?: return, from, to, function)
	}

	private fun member(scope: Scope, from: Int, to: Int, function: Declared?) {
		val members = scope.made?.members ?: return
		val start = from + skip(plain.subSequence(from, to)).let { blank -> minOf(blank, skip(code.subSequence(from, to))) }
		val isReflected = REFLECT.containsMatchIn(code.subSequence(from, to))
		if (function != null) {
			if (function.owner == null) members += CppMember(plain.substring(function.name.startOffset, function.name.endOffset), function.name, function.type, MemberKind.METHOD, isReflected, start)
			return
		}
		if (NO_FIELD.containsMatchIn(plain.subSequence(from, to))) return
		var type = ""
		for ((i, part) in split(plain, from, to, true).withIndex()) {
			val match = FIELD_NAME.find(plain.subSequence(part.startOffset, part.endOffset)) ?: return
			val name = match.groups[2]!!
			if (i == 0) type = match.groupValues[1].trim()
			if (type.isEmpty()) return
			val kind = if ("Signal<" in type.replace(" ", "")) MemberKind.SIGNAL else MemberKind.FIELD
			members += CppMember(name.value, TextRange(part.startOffset + name.range.first, part.startOffset + name.range.last + 1), type, kind, isReflected, start)
		}
	}

	fun classAt(offset: Int): CppClass? = classes.filter { it.body.containsOffset(offset) }.minByOrNull { it.body.length }

	fun isInEnum(offset: Int): Boolean = enums.any { it.contains(offset) }

	fun functionAt(offset: Int): CppFunction? = functions.filter { it.range.containsOffset(offset) }.maxByOrNull { it.range.length }

	fun namespacesAt(offset: Int): List<String> = namespaces.filter { it.second.containsOffset(offset) && it.first.isNotEmpty() }.sortedBy { it.second.length }.map { it.first }

	class Local(val type: String, val value: String, val start: Int, val end: Int)

	fun local(name: String, offset: Int): Local? {
		val function = functionAt(offset)
		if (function == null) {
			val brackets = declared.firstOrNull { it.contains(offset) } ?: return null
			return parameter(brackets, name, brackets.endOffset)
		}
		val found = ArrayList<Local>()
		parameter(function.parameters, name, function.range.endOffset)?.let(found::add)
		for (match in LOCAL.findAll(code.subSequence(0, function.body.endOffset), function.body.startOffset)) {
			val at = match.groups[2]!!.range.first
			if (match.groupValues[1].trim().substringBefore(' ') in STATEMENTS) continue
			if (match.groupValues[2] == name) local(match.groupValues[1], at, match.range.first)?.let(found::add)
			else if (code[match.range.last + 1] in "=,{(" && MORE.containsMatchIn(code.subSequence(at, end(at)))) {
				for (part in split(code, at, end(at)).drop(1)) if (NEXT.matchAt(code, part.startOffset)?.groupValues?.get(1) == name) local(match.groupValues[1], part.startOffset, part.startOffset)?.takeIf { bracketAround(at, function.body.startOffset) == null }?.let(found::add)
			}
		}
		for (match in BINDING.findAll(code.subSequence(0, function.body.endOffset), function.body.startOffset)) {
			if (match.groupValues[1].split(',').any { it.trim() == name }) local("auto", match.range.first, match.range.first)?.let(found::add)
		}
		return found.filter { offset in it.start until it.end }.maxByOrNull { it.start }
	}

	private fun end(from: Int) = code.indexOf(';', from).let { if (it < 0) code.length else it }

	private fun local(type: String, at: Int, before: Int): Local? {
		val block = blocks.filter { it.containsOffset(at) && it.startOffset < at }.minByOrNull { it.length } ?: return null
		val value = code.substring(at, end(at))
		val open = bracketAround(at, block.startOffset) ?: return Local(type, value, at, block.endOffset)
		val word = code.subSequence(0, open).trimEnd()
		if (!OPENS.containsMatchIn(word.subSequence(maxOf(0, word.length - 12), word.length))) return null
		val close = closing(code, open)
		val next = (close + 1 until code.length).firstOrNull { !code[it].isWhitespace() } ?: code.length
		val brace = if (word.endsWith("]")) code.indexOf('{', close).takeIf { it >= 0 } else next.takeIf { it < code.length && code[it] == '{' }
		val end = if (brace != null) closing(code, brace) else end(close)
		return Local(type, value, before, end)
	}

	private fun bracketAround(at: Int, from: Int): Int? {
		var depth = 0
		for (i in at - 1 downTo from) when (code[i]) {
			')' -> depth++
			'(' -> if (depth-- == 0) return i
		}
		return null
	}

	private fun parameter(brackets: TextRange, name: String, end: Int): Local? {
		for (part in split(plain, brackets.startOffset + 1, brackets.endOffset - 1, true)) {
			val match = FIELD_NAME.find(plain.subSequence(part.startOffset, part.endOffset)) ?: continue
			if (match.groupValues[2] == name && match.groupValues[1].isNotBlank()) return Local(match.groupValues[1].trim(), "", part.startOffset, end)
		}
		return null
	}

	companion object {
		private val DIRECTIVE = Regex("^[ \\t]*#(?:[^\\\\\\n]++|\\\\\\n?)*+", RegexOption.MULTILINE)
		private val ATTRIBUTE = Regex("\\[\\[[^;{}]*?]]")
		private val USING = Regex("\\busing\\s+namespace\\s+(?:::)?([\\w:]+)\\s*;")
		private val NAMESPACE = Regex("\\bnamespace\\b\\s*([\\w:\\s]*)$")
		private val CLASS = Regex("\\b(?:class|struct|union)\\b\\s*(?:[A-Z]\\w*_(?:API|EXPORT)\\s+)*(\\w+)\\s*(?:\\bfinal\\b\\s*)?(?::(?!:)([\\s\\S]*))?$")
		private val ENUM = Regex("\\benum\\b")
		private val NODE = Regex("\\[\\[[^\\]]*\\bToastNode\\b")
		private val REFLECT = Regex("\\[\\[[^\\]]*\\bReflect\\b")
		private val NOISE = Regex("\\b(?:public|protected|private|virtual)\\b")
		private val INITIALIZERS = Regex("^[^;{]*?(?<!:):(?!:)")
		private val FUNCTION_NAME = Regex("((?:\\w+\\s*::\\s*)+)?(~?\\w+)\\s*$")
		private val FIELD_NAME = Regex("^([^={]*?[\\s*&>])??(\\w+)\\s*(?:\\[[^\\]]*]\\s*)*(?::\\s*\\w+\\s*)?(?:[={][\\s\\S]*)?$")
		private val NO_FIELD = Regex("^\\s*(?:using|typedef|friend|enum|static_assert|template|class|struct|union|namespace|extern)\\b")
		private val LOCAL = Regex("(?<=[;{}(,):])\\s*((?:(?:const|static|constexpr|volatile|thread_local|mutable|unsigned|signed|long|short|struct|class)\\s+)*(?:::)?\\w[\\w:]*(?:\\s*<[^;(){}]*>)?(?:::\\w+)*(?:\\s+const\\b)?(?:\\s*[*&]+\\s*(?:const\\s+)?|\\s+))(\\w+)\\s*(?=[=;{(,):\\[])")
		private val MORE = Regex(",\\s*[*&]*\\s*\\w+\\s*(?:[={(\\[]|$|,)")
		private val NEXT = Regex("[*&\\s]*(\\w+)")
		private val OPERATOR = Regex("\\boperator\\s*(?:\\(\\s*\\)|[^(;]+?)\\s*\\(")
		private val BINDING = Regex("\\bauto\\s*[&]*\\s*\\[([^\\]]*)]")
		private val OPENS = Regex("(?:\\b(?:for|if|while|switch|catch)|])$")
		private val STATEMENTS = setOf("return", "delete", "new", "else", "case", "goto", "throw", "co_return", "co_yield", "co_await", "using", "typename", "not", "public", "private", "protected")
		private val ACCESS = setOf("public", "protected", "private")

		fun parse(text: CharSequence) = CppCode(text)
	}
}
