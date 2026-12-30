package es.nullptr.toast.names

import com.intellij.openapi.util.TextRange
import es.nullptr.toast.code.split
import es.nullptr.toast.lua.LuaMember

internal class LuaNames(private val context: NameContext, private val own: ScriptFile) {
	private val types = context.types
	private val script = own.script
	private val code = script.code
	private val text = script.text

	private class Value(val types: Set<String>)

	private val members: Map<TextRange, LuaMember> by lazy { script.members.associateBy { it.range } }

	fun occurrences(words: Collection<String>): List<Occurrence> = words.flatMap { word ->
		find(text, word).mapNotNull { range ->
			if (code[range.startOffset] == text[range.startOffset]) inCode(word, range)
			else if (isInComment(range)) inAnnotation(word, range)
			else inString(word, range)
		}
	}

	private fun inCode(word: String, range: TextRange): Occurrence? {
		if (script.functions.any { it.range == range }) return Occurrence(range, UseKind.LUA_DECLARATION, Meaning(setOfNotNull(own.name(word)?.takeIf { it.kind == ScriptKind.FUNCTION } ?: return null) + methods(own.self, word)))
		val member = members[range] ?: return global(word, range)
		val kind = if (member.arguments != null) UseKind.LUA_CALL else UseKind.LUA_USE
		val (path, name) = member.path to member.name
		if (path == listOf("Events")) return Occurrence(range, kind, Meaning.of(types.event(name)?.let(types::nameOf)) ?: return null)
		if (isSelf(path, range.startOffset)) return Occurrence(range, if (own.members[name]?.offset == range.startOffset) UseKind.LUA_DECLARATION else kind, onSelf(name) ?: return null)
		if ("" !in path && local(path.first(), range.startOffset) == null) types.luaType((path + name).joinToString("."))?.takeIf { it.marker == (path + name).joinToString(".") }?.let { return Occurrence(range, kind, Meaning.of(types.nameOf(it)) ?: return null) }
		val value = value(path, range.startOffset, 0) ?: return Occurrence(range, kind, Meaning.UNKNOWN)
		if (value.types.isEmpty()) return null
		val names = value.types.mapNotNull { types.luaMember(it, name) }.toSet()
		return Occurrence(range, kind, Meaning(names, value.types))
	}

	private fun global(word: String, range: TextRange): Occurrence? {
		val before = code.subSequence(maxOf(0, range.startOffset - 2), range.startOffset).trimEnd()
		if (before.endsWith('.') || before.endsWith(':')) return null
		val type = types.luaType(word)?.takeIf { it.marker == word && it.isNode } ?: return null
		return if (local(word, range.startOffset) != null) null else Occurrence(range, UseKind.LUA_USE, Meaning.of(types.nameOf(type)) ?: return null)
	}

	private fun isSelf(path: List<String>, offset: Int) = path.size == 1 && (path[0] == script.module || path[0] == "self" && script.functionAt(offset) != null)

	private fun methods(of: Set<String>, name: String) = of.mapNotNull { types.luaMember(it, name) }.filter { it.kind == MemberKind.METHOD }.toSet()

	private fun onSelf(name: String): Meaning? {
		own.name(name)?.let { mine -> return Meaning(setOf(mine) + if (mine.kind == ScriptKind.FUNCTION) methods(own.self, name) else emptySet()) }
		val names = own.self.mapNotNull { types.luaMember(it, name) }.toSet<Name>() + own.siblings.mapNotNull { file -> context.script(file).name(name)?.takeIf { it.kind == ScriptKind.FUNCTION } }
		return when {
			names.isNotEmpty() -> Meaning(names)
			own.self.isEmpty() -> Meaning.UNKNOWN
			own.nodes.isEmpty() -> Meaning(emptySet(), own.self)
			else -> null
		}
	}

	private fun inString(word: String, range: TextRange): Occurrence? {
		val open = range.startOffset - 1
		val close = range.endOffset
		if (open < 0 || close >= text.length || text[open] != text[close] || text[open] !in "\"'" || code[open] != text[open]) return null
		val bracket = bracket(open) ?: return Occurrence(range, UseKind.LUA_STRING, Meaning.UNKNOWN)
		val call = CALL.find(code.subSequence(maxOf(0, bracket - 200), bracket)) ?: return Occurrence(range, UseKind.LUA_STRING, Meaning.UNKNOWN)
		val arguments = split(code, bracket + 1, open)
		return when (call.groupValues[2]) {
			"connect", "disconnect" -> Occurrence(range, UseKind.LUA_HANDLER, handler(arguments.firstOrNull()?.substring(code.toString()).orEmpty(), word, open))
			"subscribe", "unsubscribe" -> Occurrence(range, UseKind.LUA_HANDLER, handler("self", word, open))
			"call" -> if (arguments.isEmpty()) Occurrence(range, UseKind.LUA_HANDLER, handler(call.groupValues[1], word, open)) else null
			else -> Occurrence(range, UseKind.LUA_STRING, Meaning.UNKNOWN)
		}
	}

	private fun handler(target: String, word: String, offset: Int): Meaning {
		val path = target.filterNot(Char::isWhitespace).split('.', ':')
		if (path.any { part -> part.isEmpty() || !part.all(WordIndex::isPart) }) return Meaning.UNKNOWN
		if (isSelf(path, offset)) return onSelf(word) ?: Meaning(emptySet(), own.self)
		val value = value(path, offset, 0)?.takeIf { it.types.isNotEmpty() } ?: return Meaning.UNKNOWN
		return Meaning(methods(value.types, word), value.types)
	}

	private fun bracket(at: Int): Int? {
		var depth = 0
		for (i in at - 1 downTo maxOf(0, at - 400)) when (code[i]) {
			')', '}' -> depth++
			'{' -> if (depth-- == 0) return null
			'(' -> if (depth-- == 0) return i
		}
		return null
	}

	private fun lineStart(offset: Int) = text.lastIndexOf('\n', offset - 1) + 1
	private fun line(offset: Int) = text.subSequence(lineStart(offset), text.indexOf('\n', offset).let { if (it < 0) text.length else it }).toString()

	private fun isInComment(range: TextRange): Boolean {
		val from = lineStart(range.startOffset)
		val dash = text.indexOf("--", from)
		return dash in from until range.startOffset && code[dash] == ' '
	}

	private fun inAnnotation(word: String, range: TextRange): Occurrence? {
		val from = lineStart(range.startOffset)
		val annotation = Annotation.of(line(range.startOffset)) ?: return null
		if (annotation.tag == "field" && from + annotation.at == range.startOffset) {
			return if (script.type == null) null else Occurrence(range, UseKind.LUA_ANNOTATION, Meaning.of(own.name(word)) ?: return null)
		}
		if (range.startOffset < from + annotation.typeAt || range.endOffset > from + annotation.typeAt + annotation.type.length) return null
		var start = range.startOffset
		while (start > 0 && (WordIndex.isPart(text[start - 1]) || text[start - 1] == '.')) start--
		if (text.getOrNull(range.endOffset) == '.') return null
		return Occurrence(range, UseKind.LUA_ANNOTATION, Meaning.of(types.luaType(text.substring(start, range.endOffset))?.let(types::nameOf)) ?: return null)
	}

	private fun value(path: List<String>, offset: Int, depth: Int): Value? {
		if (path.isEmpty() || depth > 8 || path.any { it.isEmpty() }) return null
		if (isSelf(path, offset)) return if (own.self.isEmpty()) null else Value(own.self)
		if (path.size == 1) {
			local(path[0], offset)?.let { return it.value(depth) }
			return if (path[0] in LIBRARIES) Value(emptySet()) else null
		}
		if (path[0] == "self" || path[0] == script.module) own.members[path[1]]?.takeIf { isSelf(path.take(1), offset) }?.let { member ->
			val value = ofExpression(member.value, member.offset, depth + 1)
			return if (path.size == 2) value else value?.let { fields(it, path.drop(2)) }
		}
		if (local(path[0], offset) == null && path[0] in LIBRARIES) return Value(emptySet())
		return value(path.take(1), offset, depth + 1)?.let { fields(it, path.drop(1)) }
	}

	private fun fields(of: Value, path: List<String>): Value? {
		var value = of
		for (name in path) {
			if (value.types.isEmpty()) return value
			val found = value.types.mapNotNull { types.luaMember(it, name) }.toSet().singleOrNull() ?: return null
			value = ofCpp(types.declaration(found.owner, found.name)?.type ?: return null, found.owner) ?: return null
		}
		return value
	}

	private fun ofCpp(type: String, owner: String): Value? {
		val inner = NODE.find(type)?.groupValues?.get(1) ?: return if ("Handle<" in type || "vector<" in type) null else Value(emptySet())
		return types.resolve(inner, listOf(owner.substringBeforeLast("::", ""), "toast"))?.let { Value(setOf(it.full)) }
	}

	private fun ofExpression(expression: String, offset: Int, depth: Int): Value? {
		annotated(offset, "type", null)?.let { return it }
		val value = expression.trim().trimEnd(';', ',')
		if (LITERAL.containsMatchIn(value)) return Value(emptySet())
		if (!value.all { WordIndex.isPart(it) || it == '.' } || value == "nil") return null
		types.luaType(value)?.takeIf { it.marker == value && it.isNode }?.let { return Value(setOf(it.full)) }
		return value(value.split('.'), offset, depth)
	}

	private fun annotated(offset: Int, tag: String, name: String?): Value? {
		var end = lineStart(offset) - 1
		while (end > 0) {
			val line = line(end)
			if (!line.trimStart().startsWith("--")) return null
			val annotation = Annotation.of(line)
			if (annotation != null && annotation.tag == tag && (name == null || annotation.name == name)) return types.luaType(annotation.type.trimEnd('?'))?.let { Value(setOf(it.full)) }
			end = lineStart(end) - 1
		}
		return null
	}

	private inner class Local(private val made: List<Pair<Int, String?>>, private val name: String) {
		fun value(depth: Int): Value? {
			val values = made.map { (offset, expression) -> (if (expression == null) annotated(offset, "param", name) else ofExpression(expression, offset, depth + 1)) ?: return null }
			return values.first().takeIf { first -> values.all { it.types == first.types } }
		}
	}

	private fun local(name: String, offset: Int): Local? {
		val function = script.functionAt(offset)
		fun isSeen(at: Int) = at < offset && script.functionAt(at).let { it == null || it.start == function?.start }
		val made = locals[name].orEmpty().filter { isSeen(it.first) }
		return if (made.isEmpty()) null else Local(made, name)
	}

	private val locals: Map<String, List<Pair<Int, String?>>> by lazy {
		val found = HashMap<String, MutableList<Pair<Int, String?>>>()
		for (match in LOCAL.findAll(code)) {
			val names = match.groupValues[1].split(',').map { it.trim().substringBefore('<').trim() }
			for (name in names) if (name != script.module) found.getOrPut(name, ::ArrayList) += match.range.first to if (names.size == 1) match.groupValues[2] else "?"
		}
		for (match in PARAMETERS.findAll(code)) for (name in match.groupValues[1].split(',')) if (name.trim() != "self") found.getOrPut(name.trim(), ::ArrayList) += match.range.first to null
		for (match in LOOP.findAll(code)) for (name in match.groupValues[1].split(',')) found.getOrPut(name.trim(), ::ArrayList) += match.range.first to "?"
		found
	}

	private class Annotation(val tag: String, val name: String, val at: Int, val type: String, val typeAt: Int) {
		companion object {
			private val TAG = Regex("^[ \\t]*---[ \\t]*@(class|type|return|param|field|cast)[ \\t]+")
			private val CLASS = Regex("([\\w.]+)[ \\t]*:[ \\t]*(\\S+)")
			private val NAMED = Regex("(?:(?:public|private|protected|package)[ \\t]+)?(\\w+)\\??[ \\t]+(\\S+)")
			private val TYPE = Regex("()(\\S+)")

			fun of(line: String): Annotation? {
				val tag = TAG.find(line) ?: return null
				val rest = when (tag.groupValues[1]) {
					"class" -> CLASS
					"type", "return" -> TYPE
					else -> NAMED
				}.matchAt(line, tag.range.last + 1) ?: return null
				return Annotation(tag.groupValues[1], rest.groupValues[1], rest.groups[1]!!.range.first, rest.groupValues[2], rest.groups[2]!!.range.first)
			}
		}
	}

	private companion object {
		val CALL = Regex("([\\w.]*)\\s*:\\s*(\\w+)\\s*$")
		val NODE = Regex("\\bBox\\s*<\\s*([\\w:]+)\\s*>")
		val LITERAL = Regex("^(?:-?\\.?\\d|true\\b|false\\b|\"|'|(?:vec[234]|color[34]|quat)\\s*\\()")
		val LOCAL = Regex("\\blocal[ \\t]+(?!function\\b)([\\w<>, \\t]+?)[ \\t]*(?:=(?!=)[ \\t]*([^\\n]*)|$)", RegexOption.MULTILINE)
		val PARAMETERS = Regex("\\bfunction\\b[^(\\n]*\\(([^)]*)\\)")
		val LOOP = Regex("\\bfor[ \\t]+([\\w, \\t]+?)[ \\t]*(?:=|\\bin\\b)")
		val LIBRARIES = setOf("math", "string", "table", "os", "io", "debug", "coroutine", "utf8", "package", "Time", "event", "Events", "Signal", "Schemas", "PlayMode", "assets", "quat")
	}
}
