package es.nullptr.toast.cpp

data class TickFunction(val name: String, val offset: Int, val owner: String, val base: String?)

object TickScanner {
	val LIFECYCLE = listOf("load", "save", "editorTick", "init", "begin", "onEnable", "earlyTick", "tick", "fixedTick", "lateFixedTick", "lateTick", "onDisable", "end", "destroy")

	private class Token(val text: String, val offset: Int) {
		val isName get() = text[0].isLetter() || text[0] == '_'
	}

	private sealed interface Scope {
		class Namespace(val name: String) : Scope
		class Class(val name: String, val base: String?) : Scope
		data object Other : Scope
	}

	private val ACCESS = setOf("public", "protected", "private")
	private val NOISE = ACCESS + setOf("virtual", "final")

	fun scan(text: CharSequence): List<TickFunction> {
		val found = ArrayList<TickFunction>()
		val scopes = ArrayList<Scope>()
		val statement = ArrayList<Token>()
		for (token in tokens(text)) {
			when (token.text) {
				"{" -> {
					scopes += scope(statement)
					statement.clear()
				}
				"}" -> {
					scopes.removeLastOrNull()
					statement.clear()
				}
				";" -> statement.clear()
				":" -> if (statement.size == 1 && statement[0].text in ACCESS) statement.clear() else statement += token
				"(" -> {
					function(scopes, statement)?.let(found::add)
					statement += token
				}
				else -> statement += token
			}
		}
		return found
	}

	private fun function(scopes: List<Scope>, statement: List<Token>): TickFunction? {
		val name = statement.lastOrNull()?.takeIf { it.text in LIFECYCLE } ?: return null
		if (statement.any { it.text == "(" || it.text == "=" || it.text == "return" }) return null
		val spaces = scopes.filterIsInstance<Scope.Namespace>().map { it.name }.filter { it.isNotEmpty() }
		val before = statement.dropLast(1)
		return when (val scope = scopes.lastOrNull()) {
			is Scope.Class -> {
				if (before.isEmpty() || before.last().text == "::" || !before.last().isName) return null
				val outer = scopes.filterIsInstance<Scope.Class>().map { it.name }
				TickFunction(name.text, name.offset, (spaces + outer).joinToString("::"), scope.base)
			}
			is Scope.Other -> null
			else -> {
				if (before.lastOrNull()?.text != "::") return null
				val qualified = qualified(before.dropLast(1))
				if (qualified.isEmpty() || before.size - 1 <= qualified.size * 2 - 1) return null
				TickFunction(name.text, name.offset, (spaces + qualified).joinToString("::"), null)
			}
		}
	}

	private fun qualified(tokens: List<Token>): List<String> {
		val names = ArrayList<String>()
		var at = tokens.lastIndex
		while (at >= 0 && tokens[at].isName) {
			names.add(0, tokens[at].text)
			if (tokens.getOrNull(at - 1)?.text != "::") break
			at -= 2
		}
		return names
	}

	private fun scope(statement: List<Token>): Scope {
		if (statement.any { it.text == "(" || it.text == "=" }) return Scope.Other
		val names = statement.map { it.text }
		if ("namespace" in names) return Scope.Namespace(names.drop(names.indexOf("namespace") + 1).filter { it != "inline" }.joinToString(""))
		val keyword = names.indexOfLast { it == "class" || it == "struct" }
		if (keyword < 0 || "enum" in names) return Scope.Other
		val rest = statement.drop(keyword + 1)
		val colon = rest.indexOfFirst { it.text == ":" }
		val name = (if (colon < 0) rest else rest.take(colon)).lastOrNull { it.isName && it.text !in NOISE } ?: return Scope.Other
		val base = if (colon < 0) null else rest.drop(colon + 1).filter { it.text !in NOISE }.takeWhile { it.isName || it.text == "::" }.joinToString("") { it.text }.ifEmpty { null }
		return Scope.Class(name.text, base)
	}

	private fun tokens(text: CharSequence): Sequence<Token> = sequence {
		var at = 0
		var isLineStart = true
		while (at < text.length) {
			val c = text[at]
			when {
				c == '\n' -> {
					isLineStart = true
					at++
					continue
				}
				c.isWhitespace() -> {
					at++
					continue
				}
				c == '#' && isLineStart -> {
					while (at < text.length && text[at] != '\n') at += if (text[at] == '\\') 2 else 1
					continue
				}
				text.startsWith("//", at) -> {
					while (at < text.length && text[at] != '\n') at++
					continue
				}
				text.startsWith("/*", at) -> at = after(text, "*/", at + 2)
				text.startsWith("[[", at) -> at = attribute(text, at)
				text.startsWith("R\"", at) -> {
					val open = text.indexOf('(', at)
					at = if (open < 0) text.length else after(text, ")" + text.subSequence(at + 2, open) + "\"", open)
				}
				c == '"' || c == '\'' -> at = quoted(text, at)
				c.isLetter() || c == '_' -> {
					val from = at
					while (at < text.length && (text[at].isLetterOrDigit() || text[at] == '_')) at++
					yield(Token(text.substring(from, at), from))
				}
				c.isDigit() -> while (at < text.length && (text[at].isLetterOrDigit() || text[at] == '\'' || text[at] == '.')) at++
				text.startsWith("::", at) -> {
					yield(Token("::", at))
					at += 2
				}
				else -> {
					yield(Token(c.toString(), at))
					at++
				}
			}
			isLineStart = false
		}
	}

	private fun after(text: CharSequence, end: String, from: Int) = text.indexOf(end, from).let { if (it < 0) text.length else it + end.length }

	private fun quoted(text: CharSequence, from: Int): Int {
		var at = from + 1
		while (at < text.length && text[at] != text[from] && text[at] != '\n') at += if (text[at] == '\\') 2 else 1
		return minOf(at + 1, text.length)
	}

	private fun attribute(text: CharSequence, from: Int): Int {
		var at = from + 2
		while (at < text.length && !text.startsWith("]]", at)) at = if (text[at] == '"') quoted(text, at) else at + 1
		return minOf(at + 2, text.length)
	}
}
