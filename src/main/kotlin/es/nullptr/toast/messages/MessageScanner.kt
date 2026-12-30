package es.nullptr.toast.messages

import es.nullptr.toast.code.withoutComments
import es.nullptr.toast.hierarchy.NodeFunctions

enum class MessageKind { EVENT, SIGNAL }

enum class MessageRole { DECLARES, SENDS, LISTENS, HANDLES }

data class Mention(val kind: MessageKind, val name: String, val role: MessageRole, val offset: Int, val handler: String = "")

object MessageScanner {
	private class Rule(val kind: MessageKind, val role: MessageRole, pattern: String) {
		val regex = Regex(pattern)
	}

	private val CPP = listOf(
		Rule(MessageKind.EVENT, MessageRole.DECLARES, "\\b(?:struct|class)\\s+(?:[A-Z]\\w*_API\\s+)?(\\w+)\\s*(?:\\bfinal\\s*)?:\\s*(?:public\\s+)?(?:(?:::)?event::)?Event\\s*<"),
		Rule(MessageKind.EVENT, MessageRole.SENDS, "\\bsend\\s*<\\s*(?:\\w+\\s*::\\s*)*(\\w+)\\s*>\\s*\\("),
		Rule(MessageKind.EVENT, MessageRole.LISTENS, "\\bsubscribe\\s*<\\s*(?:\\w+\\s*::\\s*)*(\\w+)\\s*>\\s*\\("),
		Rule(MessageKind.SIGNAL, MessageRole.DECLARES, "\\bSignal\\s*<[^;(){}]*>\\s+(\\w+)\\s*[;{=]"),
		Rule(MessageKind.SIGNAL, MessageRole.SENDS, "\\b(\\w+)\\s*(?:\\.|->)\\s*fire\\s*\\("),
		Rule(MessageKind.SIGNAL, MessageRole.LISTENS, "\\b(\\w+)\\s*(?:\\.|->)\\s*connect\\s*\\("))
	private val LUA = listOf(
		Rule(MessageKind.EVENT, MessageRole.SENDS, "\\bevent\\s*\\.\\s*send\\s*\\(\\s*Events\\s*\\.\\s*(\\w+)"),
		Rule(MessageKind.EVENT, MessageRole.LISTENS, ":\\s*subscribe\\s*\\(\\s*Events\\s*\\.\\s*(\\w+)"),
		Rule(MessageKind.SIGNAL, MessageRole.DECLARES, "\\b\\w+\\s*\\.\\s*(\\w+)\\s*=\\s*Signal\\s*[.:]\\s*create\\b"),
		Rule(MessageKind.SIGNAL, MessageRole.SENDS, "\\.\\s*(\\w+)\\s*:\\s*fire\\s*\\("),
		Rule(MessageKind.SIGNAL, MessageRole.LISTENS, "\\.\\s*(\\w+)\\s*:\\s*connect\\s*\\("))
	private val WIRED = Regex("^[ \\t]*(\\w+)[ \\t]+@signal[ \\t]*=((?:[^\\\\\\n]++|\\\\\\n?)*+)", RegexOption.MULTILINE)
	private val TARGET = Regex("(?<![\\w\"])[\\w-]+\\s+\"(\\w+)\"")
	private val HANDLER = Regex("[^\"';{}()]*,\\s*[\"'](\\w+)[\"']")

	val CPP_FILES = setOf("cpp", "cc", "cxx", "hpp", "hh", "hxx", "h", "inl")

	fun scan(extension: String?, text: CharSequence): List<Mention> = when (extension?.lowercase()) {
		in CPP_FILES -> code(text, CPP, false)
		"lua" -> code(text, LUA, true).let { it + handlers(text, it) }
		"tnode" -> WIRED.findAll(text).flatMap { line ->
			val name = line.groups[1]!!
			TARGET.findAll(line.groupValues[2]).map { Mention(MessageKind.SIGNAL, name.value, MessageRole.LISTENS, name.range.first, it.groupValues[1]) }
		}.toList()
		else -> emptyList()
	}

	private fun code(text: CharSequence, rules: List<Rule>, isLua: Boolean): List<Mention> {
		val code = withoutComments(text, isLua)
		return rules.flatMap { rule ->
			rule.regex.findAll(code).map { match ->
				val name = match.groups[1]!!
				val handler = if (rule.role == MessageRole.LISTENS) HANDLER.matchAt(text, match.range.last + 1)?.groupValues?.get(1) else null
				Mention(rule.kind, name.value, rule.role, name.range.first, handler.orEmpty())
			}
		}.sortedBy { it.offset }
	}

	private fun handlers(text: CharSequence, mentions: List<Mention>): List<Mention> {
		val named = mentions.filter { it.handler.isNotEmpty() }.distinctBy { Triple(it.kind, it.name, it.handler) }
		if (named.isEmpty()) return emptyList()
		val functions = NodeFunctions.inScript(text)
		return named.mapNotNull { Mention(it.kind, it.name, MessageRole.HANDLES, functions[it.handler] ?: return@mapNotNull null, it.handler) }
	}
}
