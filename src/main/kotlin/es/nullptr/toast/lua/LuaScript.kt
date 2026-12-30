package es.nullptr.toast.lua

import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiFile
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import es.nullptr.toast.code.closing
import es.nullptr.toast.code.split
import es.nullptr.toast.code.withoutComments

data class LuaFunction(val name: String, val range: TextRange, val parameters: List<String>, val start: Int, val end: Int)

data class LuaClass(val name: String, val base: String, val nameRange: TextRange, val baseRange: TextRange?)

data class LuaMember(val path: List<String>, val name: String, val range: TextRange, val isMethod: Boolean, val arguments: List<TextRange>?)

data class LuaVar(val name: String, val range: TextRange, val value: TextRange)

class LuaScript private constructor(val text: CharSequence) {
	val code: CharSequence = withoutComments(text, true)

	val module: String = RETURN.findAll(code).lastOrNull()?.groupValues?.get(1) ?: LOCAL.find(code)?.groupValues?.get(1) ?: "M"

	val type: LuaClass? = CLASS.findAll(text).lastOrNull { match -> MODULE_AFTER.matchAt(text, match.range.last + 1)?.groupValues?.get(1) == module }?.let { match ->
		LuaClass(match.groupValues[1], match.groups[2]?.value.orEmpty(), match.groups[1]!!.let { TextRange(it.range.first, it.range.last + 1) }, match.groups[2]?.let { TextRange(it.range.first, it.range.last + 1) })
	}

	val functions: List<LuaFunction> = FUNCTION.findAll(code).mapNotNull { match ->
		val byName = match.groups[2] != null
		if ((if (byName) match.groupValues[1] else match.groupValues[4]) != module) return@mapNotNull null
		val name = match.groups[3] ?: match.groups[5]!!
		val open = match.range.last
		val close = closing(code, open)
		val parameters = split(code, open + 1, close).map { code.substring(it.startOffset, it.endOffset) }
		val hasSelf = !(byName && match.groupValues[2] == ":")
		LuaFunction(name.value, TextRange(name.range.first, name.range.last + 1), if (hasSelf) parameters.drop(1) else parameters, code.indexOfFirst(match.range.first) { !it.isWhitespace() }, bodyEnd(close))
	}.toList()

	val members: List<LuaMember> = MEMBER.findAll(code).mapNotNull { match ->
		val name = match.groups[2]!!
		val range = TextRange(name.range.first, name.range.last + 1)
		if (MAKES.containsMatchIn(code.subSequence(maxOf(0, match.range.first - 80), match.range.first)) || functions.any { it.range == range }) return@mapNotNull null
		val path = path(match.range.first) ?: return@mapNotNull null
		val open = code.indexOfFirst(range.endOffset) { it != ' ' && it != '\t' }.takeIf { it < code.length && code[it] == '(' }
		LuaMember(path, name.value, range, match.groupValues[1] == ":", open?.let { split(code, it + 1, closing(code, it)) })
	}.toList()

	val vars: List<LuaVar> = VARS.findAll(text).map { it.range.first }.toList().let { marks ->
		if (marks.size < 2) emptyList()
		else Regex("^[ \\t]*${Regex.escape(module)}\\.(\\w+)[ \\t]*=[ \\t]*([^\\n]*?)[ \\t]*$", RegexOption.MULTILINE).findAll(code.subSequence(0, marks[1]), marks[0]).map { match ->
			val (name, value) = match.groups[1]!! to match.groups[2]!!
			LuaVar(name.value, TextRange(name.range.first, name.range.last + 1), TextRange(value.range.first, value.range.last + 1))
		}.toList()
	}

	fun function(name: String): LuaFunction? = functions.lastOrNull { it.name == name }

	fun functionAt(offset: Int): LuaFunction? = functions.firstOrNull { offset in it.start..it.end }

	val insertion: Int get() = RETURN.findAll(code).lastOrNull()?.range?.first ?: text.length

	private fun path(dot: Int): List<String>? {
		val names = ArrayList<String>()
		var at = dot
		while (true) {
			while (at > 0 && code[at - 1].isWhitespace()) at--
			if (at == 0) return null
			if (code[at - 1] == ')' || code[at - 1] == ']') {
				names.add(0, "")
				return names
			}
			var from = at
			while (from > 0 && (code[from - 1].isLetterOrDigit() || code[from - 1] == '_')) from--
			if (from == at) return null
			names.add(0, code.substring(from, at))
			at = from
			if (at == 0 || code[at - 1] != '.' && code[at - 1] != ':' || at > 1 && code[at - 2] == '.') return names
			at--
		}
	}

	private fun bodyEnd(from: Int): Int {
		var depth = 1
		for (word in WORD.findAll(code, minOf(from + 1, code.length))) {
			when (word.value) {
				"function", "do", "then", "repeat" -> depth++
				"elseif", "end", "until" -> depth--
			}
			if (depth == 0) return word.range.last + 1
		}
		return code.length
	}

	companion object {
		private val RETURN = Regex("^return[ \\t]+(\\w+)[ \\t;]*$", RegexOption.MULTILINE)
		private val LOCAL = Regex("^local[ \\t]+(\\w+)[ \\t]*=[ \\t]*\\{", RegexOption.MULTILINE)
		private val CLASS = Regex("^[ \\t]*---[ \\t]*@class[ \\t]+(?:\\([^)\\n]*\\)[ \\t]*)?([\\w.]+)(?:[ \\t]*:[ \\t]*([\\w.]+))?", RegexOption.MULTILINE)
		private val MODULE_AFTER = Regex("[^\\n]*\\n(?:[ \\t]*--[^\\n]*\\n)*[ \\t]*(?:local[ \\t]+)?(\\w+)[ \\t]*=")
		private val FUNCTION = Regex("^[ \\t]*(?:function[ \\t]+(\\w+)([.:])(\\w+)[ \\t]*\\(|(\\w+)\\.(\\w+)[ \\t]*=[ \\t]*function[ \\t]*\\()", RegexOption.MULTILINE)
		private val MEMBER = Regex("(?<![.\\d])([.:])[ \\t]*([A-Za-z_]\\w*)")
		private val MAKES = Regex("\\bfunction[ \\t]+[\\w.]+$")
		private val VARS = Regex("^[ \\t]*--[ \\t]*\\[vars][ \\t]*$", RegexOption.MULTILINE)
		private val WORD = Regex("(?<![\\w.:])(?:function|do|then|repeat|elseif|end|until)\\b")

		fun parse(text: CharSequence) = LuaScript(text)

		fun of(file: PsiFile): LuaScript = CachedValuesManager.getCachedValue(file) { CachedValueProvider.Result.create(LuaScript(file.text), file) }

		private inline fun CharSequence.indexOfFirst(from: Int, what: (Char) -> Boolean): Int {
			for (i in from until length) if (what(this[i])) return i
			return length
		}
	}
}
