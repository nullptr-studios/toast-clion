package es.nullptr.toast.lua

import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.impl.LoadTextUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VirtualFile
import es.nullptr.toast.code.closing
import es.nullptr.toast.code.split
import es.nullptr.toast.code.withoutComments
import es.nullptr.toast.messages.MessageKind
import es.nullptr.toast.messages.MessageRole
import es.nullptr.toast.messages.MessageScanner
import es.nullptr.toast.messages.Messages
import es.nullptr.toast.messages.Place
import es.nullptr.toast.reflect.ReflectDatabase

data class Connection(val kind: MessageKind, val message: String, val source: List<String>, val handler: String, val range: TextRange, val forwards: Boolean) {
	companion object {
		private val EVENT = Regex("Events\\s*\\.\\s*(\\w+)")
		private val NAME = Regex("[A-Za-z_]\\w*")

		fun find(script: LuaScript, isSelf: (Int) -> Boolean): List<Connection> = script.members.mapNotNull { member ->
			val arguments = member.arguments?.takeIf { member.isMethod && it.size >= 2 } ?: return@mapNotNull null
			val handler = string(script, arguments[1]) ?: return@mapNotNull null
			val name = handler.substring(script.text.toString())
			val first = script.code.substring(arguments[0].startOffset, arguments[0].endOffset)
			when (member.name) {
				"connect" -> {
					if (first != "self" || member.path.size < 2 || member.path.last().isEmpty() || !isSelf(member.range.startOffset)) return@mapNotNull null
					Connection(MessageKind.SIGNAL, member.path.last(), member.path.dropLast(1), name, handler, arguments.getOrNull(2)?.let { script.code.substring(it.startOffset, it.endOffset) } != "false")
				}
				"subscribe" -> {
					if (member.path != listOf("self", "listener") || !isSelf(member.range.startOffset)) return@mapNotNull null
					Connection(MessageKind.EVENT, EVENT.matchEntire(first)?.groupValues?.get(1) ?: return@mapNotNull null, emptyList(), name, handler, true)
				}
				else -> null
			}
		}

		fun string(script: LuaScript, argument: TextRange): TextRange? {
			val quote = script.code[argument.startOffset]
			if (quote != '"' && quote != '\'' || argument.length < 3 || script.code[argument.endOffset - 1] != quote) return null
			val inside = TextRange(argument.startOffset + 1, argument.endOffset - 1)
			return inside.takeIf { NAME.matches(it.subSequence(script.text)) }
		}
	}
}

data class Parameter(val name: String, val type: String)

class Payloads(private val project: Project, private val node: ScriptNode, private val file: VirtualFile) {
	private val reflected = ReflectDatabase.of(project)
	private val messages = Messages(project)
	private val texts = HashMap<VirtualFile, CharSequence>()

	private data class Declared(val arguments: List<Parameter>?, val isLua: Boolean)

	fun parameters(connection: Connection): List<Parameter> {
		if (!connection.forwards) return emptyList()
		if (connection.kind == MessageKind.EVENT) return listOf(Parameter("e", connection.message))
		val declared = declarations(connection)
		return named(connection.message, declared.firstNotNullOfOrNull { it.arguments }.orEmpty())
	}

	fun most(connection: Connection): Int? {
		if (!connection.forwards) return 0
		if (connection.kind == MessageKind.EVENT) return 1
		val declared = declarations(connection).ifEmpty { return null }
		val fired = if (declared.any { it.isLua }) fires(connection.message).map { it?.size ?: return null } else emptyList()
		return (declared.map { it.arguments?.size ?: return null } + fired).max()
	}

	fun fields(event: String): List<String> {
		reflected.eventFields[event]?.let { return it }
		val place = messages.places(MessageKind.EVENT, event).firstOrNull { it.mention.role == MessageRole.DECLARES } ?: return emptyList()
		val code = withoutComments(text(place.file), false)
		val open = code.indexOf('{', place.mention.offset).takeIf { it >= 0 } ?: return emptyList()
		return code.substring(open + 1, closing(code, open)).split(';').mapNotNull { FIELD.matchEntire(it.trim())?.groupValues?.get(1) }
	}

	private fun declarations(connection: Connection): List<Declared> {
		val name = connection.message
		val isOwn = connection.source == listOf("self")
		if (isOwn && name in (node.names ?: return emptyList())) {
			val own = Regex("\\b(?:${Regex.escape(node.script.module)}|self)\\s*\\.\\s*${Regex.escape(name)}\\s*=(?!=)\\s*").findAll(node.script.code).toList()
			return own.map { Declared(created(node.script.text, node.script.code, it.range.last + 1), true) }
		}
		val places = messages.places(MessageKind.SIGNAL, name).filter { it.mention.role == MessageRole.DECLARES }
		val types = if (isOwn) node.types?.takeIf { it.isNotEmpty() }?.flatMap { reflected.chain(it) } else null
		val cpp = places.filter { it.file.extension?.lowercase() in MessageScanner.CPP_FILES }
		val sources = cpp.map { it.file.name }.toSet()
		val built = (types ?: reflected.types.values.toList()).distinct().filter { name in it.signals && it.sourceFile.substringAfterLast('/') !in sources }
		val headers = types?.map { it.sourceFile.substringAfterLast('/') }?.toSet()
		return cpp.filter { headers == null || it.file.name in headers }.map { Declared(inCpp(it), false) } +
			built.map { type -> Declared(type.signalTypes[name]?.map { Parameter("", LuaTypes.of(it)) }, false) } +
			(if (types == null) places.filter { it.file.extension == "lua" }.map { inLua(it) } else emptyList())
	}

	private fun inCpp(place: Place): List<Parameter>? {
		val text = text(place.file)
		val code = withoutComments(text, false)
		val at = place.mention.offset
		if (at > code.length) return null
		val declared = SIGNAL.findAll(code.subSequence(maxOf(0, at - 500), at)).lastOrNull() ?: return null
		val inside = declared.groupValues[1]
		val types = split(inside, 0, inside.length, isCpp = true).map { it.substring(inside) }
		val names = COMMENT.find(text.subSequence(at, text.indexOf('\n', at).let { if (it < 0) text.length else it }))?.groupValues?.get(1)?.split(',')?.map { it.trim() }
		return types.mapIndexed { i, type -> Parameter(names?.takeIf { it.size == types.size && it.all(NAME::matches) }?.get(i).orEmpty(), LuaTypes.of(type)) }
	}

	private fun inLua(place: Place): Declared {
		val text = text(place.file)
		val code = withoutComments(text, true)
		val value = code.indexOf('=', place.mention.offset)
		return Declared(if (value < 0) null else created(text, code, value + 1), true)
	}

	private fun created(text: CharSequence, code: CharSequence, from: Int): List<Parameter>? {
		val open = CREATE.matchAt(code, from)?.range?.last ?: return null
		return split(code, open + 1, closing(code, open)).map { argument ->
			val label = argument.subSequence(text)
			if (!LABEL.matches(label)) return null
			Parameter("", label.substring(1, label.length - 1))
		}
	}

	private fun fires(name: String): List<List<String>?> {
		val here = MessageScanner.scan(file.extension, node.script.text).filter { it.kind == MessageKind.SIGNAL && it.name == name && it.role == MessageRole.SENDS }.map { Place(file, it) }
		val others = messages.places(MessageKind.SIGNAL, name).filter { it.mention.role == MessageRole.SENDS && it.file != file }
		return (here + others).map { place ->
			val text = text(place.file)
			val code = withoutComments(text, place.file.extension == "lua")
			val open = FIRE.matchAt(code, minOf(place.mention.offset, code.length))?.range?.last ?: return@map null
			val arguments = split(code, open + 1, closing(code, open)).map { it.subSequence(text).toString() }
			arguments.takeIf { list -> list.lastOrNull().let { it == null || !it.endsWith(")") && it != "..." } }
		}
	}

	private fun text(file: VirtualFile): CharSequence = texts.getOrPut(file) {
		if (file == this.file) node.script.text else FileDocumentManager.getInstance().getCachedDocument(file)?.immutableCharSequence ?: LoadTextUtil.loadText(file)
	}

	private fun named(signal: String, parameters: List<Parameter>): List<Parameter> {
		if (parameters.isEmpty()) return parameters
		val fired = fires(signal).filterNotNull().filter { it.size == parameters.size }
		val names = parameters.mapIndexed { i, parameter ->
			parameter.name.ifEmpty { null } ?: fired.map { it[i].removePrefix("m_") }.firstOrNull { NAME.matches(it) && it !in KEYWORDS } ?: LuaTypes.nameOf(parameter.type)
		}
		return parameters.mapIndexed { i, parameter -> parameter.copy(name = if (names.count { it == names[i] } == 1) names[i] else names[i] + (names.take(i).count { it == names[i] } + 1)) }
	}

	private companion object {
		val FIELD = Regex("[^()]*[\\w>&*\\]]\\s+(\\w+)\\s*(?:=.*|\\{.*)?", RegexOption.DOT_MATCHES_ALL)
		val SIGNAL = Regex("\\bSignal\\s*<([^;(){}]*)>\\s+$")
		val COMMENT = Regex("//+<?\\s*(.*?)\\s*$")
		val NAME = Regex("[A-Za-z_]\\w*")
		val CREATE = Regex("\\s*Signal\\s*[.:]\\s*create\\s*\\(")
		val LABEL = Regex("\"[^\"]*\"|'[^']*'")
		val FIRE = Regex("\\w+\\s*(?:\\.|->|:)\\s*fire\\s*\\(")
		val KEYWORDS = setOf("self", "this", "nil", "true", "false", "nullptr", "and", "or", "not", "end", "function", "local", "then", "repeat", "until", "in", "elseif", "e")
	}
}

object LuaTypes {
	private val INTEGERS = setOf("i8", "i16", "i32", "i64", "u8", "u16", "u32", "u64", "isize", "usize", "char")

	fun of(cpp: String): String {
		val type = cpp.trim()
		fun inside(prefix: String) = if (type.startsWith(prefix) && type.endsWith(">")) type.substring(prefix.length, type.length - 1) else null
		inside("std::optional<")?.let { return of(it) + "|nil" }
		inside("std::vector<")?.let { return of(it) + "[]" }
		if ("Box<" in type) return ScriptNode.luaName(type.substringAfter("Box<").trimEnd('>', '&', ' '))
		if ("Handle<" in type) return ScriptNode.luaName(type.substringAfter("Handle<").trimEnd('>', '&', ' ')).ifEmpty { "Asset" }
		val bare = type.replace("const", "").replace("&", "").trim()
		return when {
			"bool" in type -> "boolean"
			"float" in type || "double" in type || bare == "f32" || bare == "f64" -> "number"
			"string" in type -> "string"
			"vec4" in type -> "vec4"
			"vec3" in type -> "vec3"
			"vec2" in type -> "vec2"
			"quat" in type -> "quat"
			bare in INTEGERS || Regex("\\b(?:u?int(?:\\d+_t)?|long|short|unsigned)\\b").containsMatchIn(type) -> "integer"
			else -> "any"
		}
	}

	fun nameOf(type: String): String = when {
		type == "string" -> "text"
		type in setOf("boolean", "number", "integer", "any", "quat") || type.startsWith("vec") || !type.all { it.isLetterOrDigit() || it == '_' } -> "value"
		else -> type.replaceFirstChar(Char::lowercase).let { if (it == "function" || it == "end") "value" else it }
	}
}
