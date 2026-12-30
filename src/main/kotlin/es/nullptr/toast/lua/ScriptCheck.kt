package es.nullptr.toast.lua

import com.intellij.openapi.fileEditor.impl.LoadTextUtil
import com.intellij.openapi.util.TextRange
import com.intellij.util.text.EditDistance
import es.nullptr.toast.checks.Check
import es.nullptr.toast.checks.CheckedFile
import es.nullptr.toast.checks.Problem
import es.nullptr.toast.checks.Severity
import es.nullptr.toast.code.closing
import es.nullptr.toast.code.split
import es.nullptr.toast.messages.MessageKind
import es.nullptr.toast.messages.Messages
import es.nullptr.toast.reflect.ReflectDatabase

class ScriptCheck : Check {
	override fun appliesTo(extension: String) = extension == "lua"

	override fun check(file: CheckedFile): List<Problem> {
		if (!isScript(file.project, file.file)) return emptyList()
		val script = LuaScript.parse(file.text)
		val node = ScriptNode(file.project, file.file, script)
		val connections = Connection.find(script, node::isSelf)
		val payloads = Payloads(file.project, node, file.file)
		return missing(file, node, connections, payloads) + parameters(file, node, connections, payloads) + signals(node) + listOfNotNull(type(file, node))
	}

	private fun missing(file: CheckedFile, node: ScriptNode, connections: List<Connection>, payloads: Payloads): List<Problem> = connections.mapNotNull { connection ->
		val isEvent = connection.kind == MessageKind.EVENT
		if (!node.lacksFunction(connection.handler, isEvent)) return@mapNotNull null
		if (!isEvent && !Messages(file.project).isKnown(MessageKind.SIGNAL, connection.message) && !(connection.source == listOf("self") && connection.message in node.names.orEmpty())) return@mapNotNull null
		val parameters = payloads.parameters(connection)
		val function = NewFunction(connection.handler, parameters.map { it.name }, parameters.map { "---@param ${it.name} ${it.type}" }, if (isEvent) payloads.fields(connection.message).joinToString { "e.$it" } else "")
		val similar = closest(connection.handler, node.script.functions.map { it.name })
		Problem(connection.range, "There's no function '${connection.handler}' in this script, so nothing happens when ${connection.message} is ${if (isEvent) "sent" else "fired"}", Severity.ERROR, listOfNotNull(
			similar?.let { TextFix.replace("Change to '$it'", connection.range, connection.handler, it) },
			TextFix.create("Create function '${connection.handler}(${parameters.joinToString { it.name }})'", function)))
	}

	private fun parameters(file: CheckedFile, node: ScriptNode, connections: List<Connection>, payloads: Payloads): List<Problem> = connections.groupBy { it.handler }.mapNotNull { (name, connected) ->
		val script = node.script
		val function = script.functions.singleOrNull { it.name == name } ?: return@mapNotNull null
		val open = script.code.indexOf('(', function.range.endOffset).takeIf { it >= 0 } ?: return@mapNotNull null
		val close = closing(script.code, open)
		val ranges = split(script.code, open + 1, close).takeLast(function.parameters.size)
		if ("..." in function.parameters || ranges.size != function.parameters.size) return@mapNotNull null
		val most = connected.maxOf { payloads.most(it) ?: return@mapNotNull null }
		if (function.parameters.size <= most || isUsedElsewhere(file, script, function, connected)) return@mapNotNull null
		val body = script.code.subSequence(minOf(close + 1, function.end), function.end)
		val extra = ranges.drop(most)
		val wrong = extra.filter { isNeeded(body, it.substring(script.code.toString())) }
		if (wrong.isEmpty()) return@mapNotNull null
		val names = extra.joinToString(" and ") { "'${it.substring(script.code.toString())}'" }
		val from = if (most == 0) extra.first().startOffset else ranges[most - 1].endOffset
		val range = TextRange(from, extra.last().endOffset)
		val message = connected.first().message
		val sent = when (most) {
			0 -> "no arguments"
			1 -> "1 argument"
			else -> "$most arguments"
		}
		Problem(TextRange(wrong.first().startOffset, wrong.last().endOffset), "$message sends $sent, so ${if (wrong.size == 1) "this parameter is" else "these parameters are"} always nil", Severity.WARNING,
			listOf(TextFix.replace("Remove $names", range, range.substring(script.text.toString()), "")))
	}

	private fun isNeeded(body: CharSequence, name: String): Boolean {
		val word = "(?<![\\w.:])${Regex.escape(name)}\\b"
		if (!Regex(word).containsMatchIn(body)) return false
		return !Regex("$word\\s*(?:[=~]=|or\\b|and\\b|then\\b|=(?!=))|\\b(?:not|if|elseif|while|and|or)\\s+$word|[=~]=\\s*$word|\\b(?:type|tostring|assert|ipairs|pairs|print)\\s*\\(\\s*$word").containsMatchIn(body)
	}

	private fun isUsedElsewhere(file: CheckedFile, script: LuaScript, function: LuaFunction, connected: List<Connection>): Boolean {
		if (mentions(script, function.name, connected).any()) return true
		return NameIndex.files(file.project, function.name).any { other ->
			if (other == file.file) return@any false
			if (other.extension != "lua") return@any true
			val text = LuaScript.parse(LoadTextUtil.loadText(other))
			val own = text.members.filter { it.path == listOf("self") || it.path == listOf(text.module) }.map { it.range.startOffset }.toSet()
			mentions(text, function.name, Connection.find(text) { true }).any { it !in own }
		}
	}

	private fun mentions(script: LuaScript, name: String, connected: List<Connection>): Sequence<Int> {
		val known = script.functions.filter { it.name == name }.map { it.range.startOffset } + connected.map { it.range.startOffset }
		return Regex("\\b${Regex.escape(name)}\\b").findAll(script.text).map { it.range.first }.filter { at ->
			val isQuoted = script.code.getOrNull(at - 1).let { it == '"' || it == '\'' }
			when {
				at in known -> false
				isQuoted -> !DROPS.containsMatchIn(script.code.subSequence(script.code.lastIndexOf('\n', at) + 1, at))
				else -> script.code[at] == script.text[at]
			}
		}
	}

	private fun signals(node: ScriptNode): List<Problem> = node.script.members.mapNotNull { member ->
		if (!member.isMethod || member.arguments == null || member.name != "connect" && member.name != "fire" || member.path.size != 2 || member.path[0] != "self") return@mapNotNull null
		val name = member.path[1]
		if (name.isEmpty() || !node.isSelf(member.range.startOffset) || !node.lacksMember(name)) return@mapNotNull null
		val script = node.script
		val end = BEFORE.find(script.code.subSequence(0, member.range.startOffset))?.range?.first ?: return@mapNotNull null
		val range = TextRange(end - name.length, end)
		if (range.startOffset < 0 || range.substring(script.code.toString()) != name) return@mapNotNull null
		val labels = if (member.name == "fire") member.arguments.map { "\"${label(it.subSequence(script.text).toString())}\"" } else emptyList()
		val signals = node.signals()
		val similar = closest(name, signals)
		val where = node.types.orEmpty().singleOrNull()?.let { " or on ${ScriptNode.luaName(it)}" } ?: if (node.nodes.isEmpty()) "" else " or on its nodes"
		Problem(range, "There's no signal '$name' in this script$where", Severity.WARNING, listOfNotNull(
			similar?.let { TextFix.replace("Change to '$it'", range, name, it) },
			TextFix("Create signal '$name'") { text -> listOf(declare(LuaScript.parse(text), name, labels)) }))
	}

	private fun label(argument: String) = when {
		argument == "self" -> "Node"
		argument == "true" || argument == "false" -> "boolean"
		argument.first() == '"' || argument.first() == '\'' -> "string"
		argument.toLongOrNull() != null -> "integer"
		argument.toDoubleOrNull() != null -> "number"
		else -> "any"
	}

	private fun declare(script: LuaScript, name: String, labels: List<String>): Edit {
		val line = "${script.module}.$name = Signal.create(${labels.joinToString()})\n"
		fun after(offset: Int) = script.text.indexOf('\n', offset).let { if (it < 0) script.text.length else it + 1 }
		val module = Regex.escape(script.module)
		val other = Regex("^[ \\t]*$module\\.\\w+[ \\t]*=[ \\t]*Signal\\b", RegexOption.MULTILINE).findAll(script.code).lastOrNull()
		if (other != null) return after(other.range.last).let { Edit(TextRange(it, it), line) }
		val marks = MARK.findAll(script.text).toList()
		val table = Regex("^(?:local[ \\t]+)?$module[ \\t]*=[ \\t]*\\{", RegexOption.MULTILINE).find(script.code)
		val at = if (marks.size > 1) after(marks[1].range.last) else if (table != null) after(closing(script.code, table.range.last)) else script.insertion
		val isLast = at == script.text.length && !script.text.endsWith("\n")
		return Edit(TextRange(at, at), (if (isLast) "\n\n" else "\n") + line)
	}

	private fun type(file: CheckedFile, node: ScriptNode): Problem? {
		val type = node.script.type ?: return null
		val reflected = ReflectDatabase.of(file.project)
		val chains = node.types?.map { each -> reflected.chain(each).map { it.name } }.orEmpty()
		val common = chains.reduceOrNull { all, next -> all.filter { it in next } }?.firstOrNull()?.let(ScriptNode::luaName)
		val whole = TextRange(type.nameRange.startOffset, type.baseRange?.endOffset ?: type.nameRange.endOffset)
		if (type.name == TEMPLATE) {
			val name = className(file.file.nameWithoutExtension, reflected.types.keys.map(ScriptNode::luaName).toSet())
			val base = common ?: type.base.ifEmpty { null }
			return Problem(type.nameRange, "Every new script has the class $TEMPLATE, so completion on self mixes up the ones that keep it", Severity.WEAK, listOfNotNull(
				name?.let { "$it${if (base == null) "" else " : $base"}" }?.let { TextFix.replace("Change to '$it'", whole, whole.substring(node.script.text.toString()), it) }))
		}
		val base = type.baseRange ?: return null
		if (reflected.types.keys.none { ScriptNode.luaName(it) == type.base } || node.script.text.getOrNull(base.endOffset) == ',') return null
		if (common == null || chains.all { chain -> chain.any { ScriptNode.luaName(it) == type.base } }) return null
		val attached = node.types.orEmpty().filter { each -> reflected.chain(each).none { ScriptNode.luaName(it.name) == type.base } }.joinToString(limit = 3) { ScriptNode.luaName(it) }
		return Problem(base, "The scenes put this script on $attached, which isn't a ${type.base}", Severity.WARNING, listOf(TextFix.replace("Change to '$common'", base, type.base, common)))
	}

	companion object {
		private const val TEMPLATE = "NewScript"
		private val BEFORE = Regex("\\s*:\\s*$")
		private val DROPS = Regex("[.:]\\s*(?:disconnect|unsubscribe)\\s*\\([^()]*$")
		private val MARK = Regex("^[ \\t]*--[ \\t]*\\[vars][ \\t]*$", RegexOption.MULTILINE)

		private val TAKEN = setOf("Script", "Asset", "Data", "Schema", "Signal", "Events", "Time", "Debug", TEMPLATE)

		fun className(file: String, types: Set<String>): String? {
			val name = file.split(Regex("[^A-Za-z0-9]+")).joinToString("") { it.replaceFirstChar(Char::uppercase) }.trimStart { it.isDigit() }
			return (if (name in types || name in TAKEN) name + "Script" else name).takeIf { it.isNotEmpty() && !it.startsWith(TEMPLATE) }
		}

		fun closest(name: String, others: Collection<String>): String? =
			others.map { it to EditDistance.optimalAlignment(name, it, false) }.filter { (other, distance) -> distance <= minOf(2, name.length / 3) && other != name }.minByOrNull { it.second }?.first
	}
}
