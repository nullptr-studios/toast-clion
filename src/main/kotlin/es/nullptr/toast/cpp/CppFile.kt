package es.nullptr.toast.cpp

import com.intellij.openapi.util.TextRange
import es.nullptr.toast.code.closing
import es.nullptr.toast.code.split
import es.nullptr.toast.code.withoutComments

enum class Access { PUBLIC, PROTECTED, PRIVATE }

data class CppAttribute(val name: String, val arguments: List<String>, val range: TextRange)

class CppNamespace(val name: String, val nameRange: TextRange, val parent: CppNamespace?) {
	var body: TextRange = nameRange
		internal set

	val fullName: String get() = listOfNotNull(parent?.fullName?.ifEmpty { null }, name.ifEmpty { null }).joinToString("::")
}

data class CppParameter(val type: String, val name: String, val default: String?)

sealed class CppMember(val name: String, val nameRange: TextRange, val range: TextRange, val attributes: List<CppAttribute>, val lists: List<TextRange>, val access: Access, val isStatic: Boolean) {
	fun attribute(name: String): CppAttribute? = attributes.firstOrNull { it.name == name }
	fun has(name: String) = attribute(name) != null

	val start: Int get() = lists.lastOrNull { it.endOffset <= nameRange.startOffset }?.endOffset ?: range.startOffset
}

class CppField(
	name: String, nameRange: TextRange, range: TextRange, attributes: List<CppAttribute>, lists: List<TextRange>, access: Access, isStatic: Boolean,
	val type: String, val typeRange: TextRange, val isConst: Boolean, val indirection: String, val default: String?, val siblings: Int,
) : CppMember(name, nameRange, range, attributes, lists, access, isStatic)

class CppMethod(
	name: String, nameRange: TextRange, range: TextRange, attributes: List<CppAttribute>, lists: List<TextRange>, access: Access, isStatic: Boolean,
	val returnType: String, val parameters: List<CppParameter>, val parameterRange: TextRange, val isConst: Boolean, val body: TextRange?,
) : CppMember(name, nameRange, range, attributes, lists, access, isStatic)

class CppDefinition(val owner: String, val name: String, val nameRange: TextRange, val range: TextRange, val returnType: String, val parameters: List<CppParameter>, val isConst: Boolean, val body: TextRange, val namespace: CppNamespace?)

data class CppBase(val name: String, val range: TextRange)

data class CppSection(val access: Access, val range: TextRange, val isWritten: Boolean)

class CppType(
	val keyword: String, val keywordRange: TextRange, val name: String, val nameRange: TextRange, val range: TextRange, val attributes: List<CppAttribute>, val lists: List<TextRange>,
	val macro: String?, val macroRange: TextRange?, val bases: List<CppBase>, val namespace: CppNamespace?, val outer: CppType?, val body: TextRange, val isClosed: Boolean,
) {
	internal val found = ArrayList<CppMember>()
	internal val labels = ArrayList<Triple<Access, Int, Int>>()

	val members: List<CppMember> get() = found
	val fields: List<CppField> get() = found.filterIsInstance<CppField>()
	val methods: List<CppMethod> get() = found.filterIsInstance<CppMethod>()
	val fullName: String get() = listOfNotNull(outer?.fullName ?: namespace?.fullName?.ifEmpty { null }, name).joinToString("::")
	val isNode: Boolean get() = keyword == "class" && attributes.any { it.name == "ToastNode" }

	val sections: List<CppSection>
		get() {
			val end = if (isClosed) body.endOffset - 1 else body.endOffset
			val first = CppSection(if (keyword == "class") Access.PRIVATE else Access.PUBLIC, TextRange(body.startOffset + 1, labels.firstOrNull()?.second ?: end), false)
			return listOf(first) + labels.mapIndexed { i, (access, _, from) -> CppSection(access, TextRange(from, labels.getOrNull(i + 1)?.second ?: end), true) }
		}
}

data class CppInclude(val path: String, val isQuoted: Boolean, val range: TextRange)

class CppFile private constructor(val text: CharSequence) {
	val code: CharSequence = StringBuilder(withoutComments(text, false)).also { out ->
		for (line in DIRECTIVE.findAll(out.toString())) for (i in line.range) if (out[i] != '\n') out[i] = ' '
	}

	private val allTypes = ArrayList<CppType>()
	private val allDefinitions = ArrayList<CppDefinition>()
	private val allNamespaces = ArrayList<CppNamespace>()
	private val allAliases = HashMap<String, String>()

	val types: List<CppType> get() = allTypes
	val definitions: List<CppDefinition> get() = allDefinitions
	val namespaces: List<CppNamespace> get() = allNamespaces

	val aliases: Map<String, String> get() = allAliases
	val nodes: List<CppType> get() = allTypes.filter { it.isNode }

	val includes: List<CppInclude> = INCLUDE.findAll(text).filter { code[it.range.last] == ' ' }.map { CppInclude(it.groupValues[2], it.groupValues[1] == "\"", TextRange(it.range.first, it.range.last + 1)) }.toList()

	init {
		scope(0, code.length, null, null)
	}

	fun type(name: String): CppType? = allTypes.firstOrNull { it.fullName == name }

	fun typeAt(offset: Int): CppType? = allTypes.filter { offset > it.body.startOffset && offset < it.body.endOffset }.minByOrNull { it.body.length }

	fun definitionAt(offset: Int): CppDefinition? = allDefinitions.firstOrNull { it.range.contains(offset) }

	fun textIn(range: TextRange): String = range.subSequence(text).toString()

	private fun skip(from: Int, end: Int): Int {
		var at = from
		while (at < end && code[at].isWhitespace()) at++
		return at
	}

	private fun scope(from: Int, end: Int, namespace: CppNamespace?, owner: CppType?) {
		var at = from
		var access = if (owner?.keyword == "class") Access.PRIVATE else Access.PUBLIC
		while (true) {
			at = skip(at, end)
			if (at >= end) return
			val label = if (owner != null) LABEL.matchAt(code, at) else null
			at = when {
				label != null -> {
					access = Access.valueOf(label.groupValues[1].uppercase())
					owner!!.labels += Triple(access, at, label.range.last + 1)
					label.range.last + 1
				}
				code[at] == ';' || code[at] == '}' -> at + 1
				else -> Statement(at, end, namespace, owner, access).read()
			}
		}
	}

	private inner class Statement(val start: Int, val end: Int, val namespace: CppNamespace?, val owner: CppType?, val access: Access) {
		private val attributes = ArrayList<CppAttribute>()
		private val lists = ArrayList<TextRange>()
		private var open = -1
		private var close = -1
		private var equals = false
		private var colon = false
		private var isType = false

		fun read(): Int {
			var at = start
			while (at < end) {
				when (code[at]) {
					'[' -> if (code.getOrNull(at + 1) == '[' && open < 0 && !equals) at = attributes(at) else at = after(at)
					'(' -> {
						val first = open < 0 && !equals
						if (first) open = at
						at = after(at)
						if (first) {
							close = at - 1
							if (isMacro(at)) return at
						}
					}
					'<' -> at = angle(at)?.plus(1) ?: (at + 1)
					'=' -> {
						if (code.getOrNull(at + 1) != '=' && !before(at).endsWith("operator")) equals = true
						at++
					}
					':' -> {
						if (code.getOrNull(at + 1) == ':') at++
						else if (open >= 0) colon = true
						at++
					}
					';' -> {
						if (!isType) declaration(at, null)
						return at + 1
					}
					'}' -> return at
					'{' -> at = brace(at) ?: return minOf(end, last)
					else -> at++
				}
			}
			return end
		}

		private var last = 0

		private fun before(at: Int) = code.subSequence(start, at).trimEnd()
		private fun after(at: Int) = minOf(closing(code, at) + 1, end)

		private fun isMacro(at: Int): Boolean {
			if (!MACRO.matches(code.subSequence(start, open).trim())) return false
			val next = skip(at, end)
			return next >= end || code[next] !in "{;:-=," && code.subSequence(at, next).contains('\n')
		}

		private fun attributes(at: Int): Int {
			var i = at + 2
			while (i < end && !(code[i] == ']' && code.getOrNull(i + 1) == ']')) i = if (code[i] == '(') after(i) else i + 1
			val to = minOf(i + 2, end)
			lists += TextRange(at, to)
			for (part in split(code, at + 2, minOf(i, end))) {
				val name = NAME.matchAt(code, part.startOffset)?.value ?: continue
				val bracket = skip(part.startOffset + name.length, part.endOffset)
				val arguments = if (bracket < part.endOffset && code[bracket] == '(') split(code, bracket + 1, closing(code, bracket)).map { unquoted(it.subSequence(text).toString()) } else emptyList()
				attributes += CppAttribute(name, arguments, part)
			}
			return to
		}

		private fun angle(at: Int): Int? {
			val before = before(at)
			if (equals || before.isEmpty() || !before.last().let { it.isLetterOrDigit() || it == '_' } || before.endsWith("operator")) return null
			var depth = 0
			var i = at
			while (i < end) {
				when (code[i]) {
					'<' -> depth++
					'>' -> if (code[i - 1] != '-' && --depth == 0) return i
					'(' -> i = after(i) - 1
					';', '{', '}' -> return null
				}
				i++
			}
			return null
		}

		private fun brace(at: Int): Int? {
			val to = after(at)
			if (equals) return to
			val head = head(at)
			val word = HEAD.find(head)?.groupValues?.get(1)
			if (word == "namespace") {
				last = to
				val name = NAMESPACE.find(head)?.groups?.get(1)
				val range = name?.let { TextRange(start + it.range.first, start + it.range.last + 1) } ?: TextRange(at, at)
				val made = CppNamespace(name?.value?.filter { !it.isWhitespace() }.orEmpty(), range, namespace)
				made.body = TextRange(at, to)
				allNamespaces += made
				scope(at + 1, inner(to), made, null)
				return null
			}
			if (word == "extern" && open < 0) {
				last = to
				scope(at + 1, inner(to), namespace, null)
				return null
			}
			if (word == "enum") {
				isType = true
				return to
			}
			if (word != null && word != "extern" && (open < 0 || "alignas" in head || "__declspec" in head)) {
				isType = true
				type(head, word, at, to)
				return to
			}
			if (open >= 0) {
				val previous = WORD_END.find(before(at))?.value
				if (colon && previous != null && previous !in AFTER_LIST) return to
				last = to
				declaration(at, TextRange(at, to))
				return null
			}
			return to
		}

		private fun inner(to: Int) = if (code[to - 1] == '}') to - 1 else to

		private fun head(at: Int): String {
			val out = StringBuilder(code.subSequence(start, at))
			for (list in lists) for (i in list.startOffset until minOf(list.endOffset, at)) out[i - start] = ' '
			return out.toString()
		}

		private fun type(head: String, word: String, at: Int, to: Int) {
			val keyword = Regex("\\b$word\\b").find(head)!!.range
			val colon = (keyword.last + 1 until head.length).firstOrNull { head[it] == ':' && head.getOrNull(it + 1) != ':' && head[it - 1] != ':' }
			val left = PARENTHESES.replace(head.substring(keyword.last + 1, colon ?: head.length)) { " ".repeat(it.value.length) }
			val names = NAME.findAll(left.substringBefore('<')).filter { it.value != "final" }.toList()
			val name = names.lastOrNull() ?: return
			fun range(match: MatchResult) = TextRange(start + keyword.last + 1 + match.range.first, start + keyword.last + 1 + match.range.last + 1)
			val macro = names.dropLast(1).lastOrNull { it.value.endsWith("_API") }
			val bases = if (colon == null) emptyList() else split(code, start + colon + 1, at, true).mapNotNull { part ->
				val skipped = BASE_WORDS.matchAt(part.subSequence(code), 0)?.value?.length ?: 0
				TextRange(part.startOffset + skipped, part.endOffset).takeIf { !it.isEmpty }?.let { CppBase(it.subSequence(code).filter { c -> !c.isWhitespace() }.toString(), it) }
			}
			val made = CppType(word, TextRange(start + keyword.first, start + keyword.last + 1), name.value, range(name), TextRange(start, to), attributes.toList(), lists.toList(), macro?.value, macro?.let(::range), bases, namespace, owner, TextRange(at, to), code[to - 1] == '}' && to - 1 > at)
			allTypes += made
			scope(at + 1, if (made.isClosed) to - 1 else to, namespace, made)
		}

		private fun declaration(at: Int, body: TextRange?) {
			val head = head(at)
			val word = NAME.find(head)?.value ?: return
			if (word == "using") ALIAS.find(head)?.let { allAliases[it.groupValues[1]] = it.groupValues[2].trim() }
			if (word in OTHER || lists.any { it.startOffset > start && head.substring(0, it.startOffset - start).isNotBlank() }) return
			val range = TextRange(start, body?.endOffset ?: (at + 1))
			if (open >= 0) function(head, range, body) else if (owner != null) fields(head, range, at)
		}

		private fun function(head: String, range: TextRange, body: TextRange?) {
			val before = head.substring(0, open - start)
			val match = FUNCTION.find(before) ?: return
			val name = match.groups[2]!!
			val qualifier = match.groupValues[1].filter { !it.isWhitespace() }.removeSuffix("::")
			val words = before.substring(0, match.range.first).trim()
			val type = SPECIFIERS.matchAt(words, 0)?.let { words.substring(it.range.last + 1) } ?: words
			if (type.isEmpty() || !(type[0].isLetter() || type[0] == '_' || type[0] == ':') || type.endsWith("::")) return
			val rest = code.subSequence(minOf(close + 1, code.length), body?.startOffset ?: (range.endOffset - 1)).toString()
			val returned = if (type == "auto") TRAILING.find(rest)?.groupValues?.get(1)?.trim() ?: type else type
			val nameRange = TextRange(start + name.range.first, start + name.range.last + 1)
			val isConst = CONST.containsMatchIn(rest)
			if (owner != null) {
				if (qualifier.isEmpty()) owner.found += CppMethod(name.value, nameRange, range, attributes.toList(), lists.toList(), access, Regex("\\bstatic\\b").containsMatchIn(words), returned.trim(), parameters(open, close), TextRange(open + 1, close), isConst, body)
			} else if (body != null && qualifier.isNotEmpty()) {
				allDefinitions += CppDefinition(qualifier, name.value, nameRange, range, returned.trim(), parameters(open, close), isConst, body, namespace)
			}
		}

		private fun fields(head: String, range: TextRange, at: Int) {
			val blank = StringBuilder(code).also { for (i in start until at) it[i] = head[i - start] }
			val parts = split(blank, start, at, true)
			var type = ""
			var typeRange = TextRange(start, start)
			var isStatic = false
			var isConst = false
			for ((i, part) in parts.withIndex()) {
				val stop = (part.startOffset until part.endOffset).firstOrNull { blank[it] == '=' || blank[it] == '{' || blank[it] == ':' && blank[it - 1] != ':' && blank.getOrNull(it + 1) != ':' } ?: part.endOffset
				val match = VARIABLE.find(blank.substring(part.startOffset, stop)) ?: return
				val name = match.groups[2]!!
				val left = blank.substring(part.startOffset, part.startOffset + match.range.first)
				if (i == 0) {
					val specifiers = SPECIFIERS.matchAt(left, 0)?.value.orEmpty()
					isStatic = Regex("\\bstatic\\b").containsMatchIn(specifiers)
					isConst = Regex("\\bconst(?:expr)?\\b").containsMatchIn(specifiers)
					type = left.substring(specifiers.length).trimEnd()
					typeRange = TextRange(part.startOffset + specifiers.length, part.startOffset + specifiers.length + type.length)
					if (type.isEmpty() || !TYPE.matches(type)) return
				} else if (left.isNotBlank()) return
				val value = text.substring(minOf(stop, part.endOffset), part.endOffset).trim()
				val indirection = match.groupValues[1].filter { it == '*' || it == '&' } + if (match.groupValues[3].isNotBlank()) "[]" else ""
				owner!!.found += CppField(name.value, TextRange(part.startOffset + name.range.first, part.startOffset + name.range.last + 1), range, attributes.toList(), lists.toList(), access, isStatic,
					type, typeRange, isConst, indirection, value.takeIf { !it.startsWith(':') }?.removePrefix("=")?.trim()?.ifEmpty { null }, parts.size)
			}
		}

		private fun parameters(open: Int, close: Int): List<CppParameter> = split(code, open + 1, close, true).filter { code.substring(it.startOffset, it.endOffset) != "void" }.map { parameter(it) }

		private fun parameter(part: TextRange): CppParameter {
			val equals = (part.startOffset until part.endOffset).firstOrNull { code[it] == '=' }
			val default = equals?.let { text.substring(it + 1, part.endOffset).trim() }
			val written = code.substring(part.startOffset, equals ?: part.endOffset).trimEnd()
			val name = PARAMETER.find(written)?.takeIf { it.groupValues[1].isNotBlank() && it.groupValues[2] !in BUILT_IN && it.groupValues[1].trim() != "const" } ?: return CppParameter(written, "", default)
			return CppParameter(name.groupValues[1].trim(), name.groupValues[2], default)
		}
	}

	companion object {
		private val DIRECTIVE = Regex("^[ \\t]*+#[^\\\\\\n]*+(?:\\\\\\n?+[^\\\\\\n]*+)*+", RegexOption.MULTILINE)
		private val INCLUDE = Regex("^[ \\t]*#[ \\t]*include[ \\t]*([<\"])([^>\"\\n]+)[>\"]", RegexOption.MULTILINE)
		private val LABEL = Regex("(public|protected|private)\\s*:(?!:)")
		private val NAME = Regex("[A-Za-z_]\\w*")
		private val MACRO = Regex("[A-Z][A-Z0-9_]*")
		private val HEAD = Regex("^\\s*(?:template\\s*<.*>\\s*)?(?:(?:typedef|inline|export)\\s+)*(namespace|class|struct|union|enum|extern)\\b", RegexOption.DOT_MATCHES_ALL)
		private val NAMESPACE = Regex("\\bnamespace\\s+(?:inline\\s+)?([A-Za-z_]\\w*(?:\\s*::\\s*(?:inline\\s+)?[A-Za-z_]\\w*)*)\\s*$")
		private val PARENTHESES = Regex("\\b(?:alignas|__declspec|__attribute__)\\s*\\([^)]*\\)+")
		private val BASE_WORDS = Regex("(?:(?:public|protected|private|virtual)\\s+)*")
		private val WORD_END = Regex("\\w+$")
		private val AFTER_LIST = setOf("const", "noexcept", "override", "final", "try")
		private val OTHER = setOf("using", "typedef", "friend", "template", "static_assert", "return", "extern", "namespace", "class", "struct", "union", "enum", "goto", "case", "default")
		private val ALIAS = Regex("^\\s*using\\s+(\\w+)\\s*=(.*)$", RegexOption.DOT_MATCHES_ALL)
		private val FUNCTION = Regex("((?:[A-Za-z_]\\w*\\s*::\\s*)*)([A-Za-z_]\\w*)\\s*$")
		private val SPECIFIERS = Regex("(?:\\s*\\b(?:virtual|static|inline|constexpr|constinit|consteval|explicit|mutable|thread_local|volatile|const)\\b\\s*)+|\\s+")
		private val TRAILING = Regex("->\\s*(.+?)\\s*(?:\\b(?:override|final)\\b.*)?$", RegexOption.DOT_MATCHES_ALL)
		private val CONST = Regex("^\\s*const\\b")
		private val VARIABLE = Regex("([*&\\s]*)\\b([A-Za-z_]\\w*)\\s*((?:\\[[^\\]]*]\\s*)*)$")
		private val TYPE = Regex("(?:::)?[A-Za-z_]\\w*(?:\\s*::\\s*[A-Za-z_]\\w*)*(?:\\s*<.*>(?:\\s*::\\s*\\w+)*)?|(?:(?:unsigned|signed|long|short)\\s+)+(?:int|long|char|short|double)", RegexOption.DOT_MATCHES_ALL)
		private val PARAMETER = Regex("^(.*[\\s&*>])([A-Za-z_]\\w*)$", RegexOption.DOT_MATCHES_ALL)
		private val BUILT_IN = setOf("int", "float", "double", "bool", "char", "long", "short", "unsigned", "signed", "const", "auto")

		fun parse(text: CharSequence) = CppFile(text)

		private fun unquoted(text: String): String = text.trim().let { if (it.length >= 2 && it.first() == it.last() && it.first() in "\"'") it.substring(1, it.length - 1) else it }
	}
}
