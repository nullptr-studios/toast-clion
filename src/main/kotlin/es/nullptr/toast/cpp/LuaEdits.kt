package es.nullptr.toast.cpp

import com.intellij.openapi.util.TextRange
import es.nullptr.toast.lua.LuaFunction
import es.nullptr.toast.lua.LuaScript

object LuaEdits {
	fun function(text: String, name: String, parameters: List<String>, comments: List<String>, body: String): Edit {
		val script = LuaScript.parse(text)
		val unit = CppEdits.unit(text)
		val lines = if (body.isEmpty()) "" else body.lines().joinToString("") { (if (it.isEmpty()) it else unit + it.replace("\t", unit)) + "\n" }
		val code = comments.joinToString("") { "$it\n" } + "function ${script.module}:$name(${parameters.joinToString()})\n${lines}end\n"
		val at = script.insertion
		val before = text.substring(0, at)
		val gap = if (before.isEmpty() || before.endsWith("\n\n")) "" else if (before.endsWith("\n")) "\n" else "\n\n"
		return Edit(at, gap + code + if (at < text.length) "\n" else "")
	}

	fun addTo(text: String, name: String, lines: String): Edit? {
		val script = LuaScript.parse(text)
		val function = script.function(name) ?: return function(text, name, emptyList(), emptyList(), lines)
		val end = function.end - 3
		if (end < function.range.endOffset || !script.code.substring(end, function.end).equals("end")) return null
		val outer = CppEdits.indentAt(text, function.start)
		val inner = outer + CppEdits.unit(text)
		val written = lines.lines().joinToString("\n") { inner + it.replace("\t", CppEdits.unit(text)) }
		val line = CppEdits.lineStart(text, end)
		if (line <= function.range.endOffset || text.substring(line, end).isNotBlank()) {
			var at = end
			while (text[at - 1] == ' ') at--
			return Edit(TextRange(at, end), "\n$written\n$outer")
		}
		val last = script.code.substring(function.range.endOffset, line).trimEnd().let { function.range.endOffset + it.lastIndexOf('\n') + 1 }
		val at = if (last > function.range.endOffset && Regex("^${Regex.escape(inner)}return\\b").containsMatchIn(script.code.substring(last))) last else line
		return Edit(at, "$written\n")
	}

	fun comments(text: String, function: LuaFunction): TextRange {
		var at = CppEdits.lineStart(text, function.start)
		while (at > 0) {
			val above = CppEdits.lineStart(text, at - 1)
			if (!text.substring(above, at).trimStart().startsWith("---")) break
			at = above
		}
		return TextRange(at, CppEdits.lineStart(text, function.start))
	}
}
