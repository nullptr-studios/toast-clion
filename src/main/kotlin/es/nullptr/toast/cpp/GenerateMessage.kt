package es.nullptr.toast.cpp

import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBRadioButton
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.dsl.builder.selected
import com.intellij.ui.layout.selected
import es.nullptr.toast.lua.LuaScript
import es.nullptr.toast.messages.MessageKind
import es.nullptr.toast.messages.Messages
import es.nullptr.toast.messages.MessageScanner
import es.nullptr.toast.messages.MessageRole

data class MessageSpec(val kind: MessageKind, val name: String, val parameters: List<CppParameter>, val sendAt: Int?, val hasListener: Boolean, val script: VirtualFile?, val target: String)

object GenerateMessage {
	private fun kept(type: String) = type.trim().removePrefix("const ").trimEnd('&', ' ').trim()

	fun handler(name: String) = "on" + CppNames.pascal(name)

	fun event(name: String, parameters: List<CppParameter>): String {
		val head = "struct $name : event::Event<$name> {"
		if (parameters.isEmpty()) return "$head };"
		val list = parameters.joinToString { "${kept(it.type)} ${it.name}" }
		return "$head\n" + parameters.joinToString("") { "\t${kept(it.type)} ${it.name};\n" } + "\n\t${if (parameters.size == 1) "explicit " else ""}$name($list) : ${parameters.joinToString { "${it.name}(${it.name})" }} { }\n};"
	}

	fun signal(name: String, parameters: List<CppParameter>) = "signals::Signal<${parameters.joinToString { kept(it.type) }}> $name;"

	fun send(spec: MessageSpec): String = spec.parameters.joinToString { it.name }.let { if (spec.kind == MessageKind.EVENT) "event::send<${spec.name}>($it);" else "${spec.name}.fire($it);" }

	fun apply(changes: Changes, node: NodeClass, place: VirtualFile, spec: MessageSpec) {
		if (spec.sendAt != null) changes.edit(place) { text -> insertLine(text, spec.sendAt, send(spec)) }
		val editor = NodeEditor(changes, node)
		val handler = handler(spec.name)
		if (spec.kind == MessageKind.EVENT) {
			editor.include("toast/events/event.hpp")
			editor.beforeClass(event(spec.name, spec.parameters))
			if (spec.hasListener) {
				editor.addTo("init", "listener().subscribe<${spec.name}>([this](${spec.name}& e) { $handler(e); });")
				editor.function(Access.PRIVATE, handler, "void", listOf(CppParameter("${spec.name}&", "e", null)), "")
			}
		} else {
			editor.include("toast/events/signals.hpp")
			editor.member(Access.PUBLIC, signal(spec.name, spec.parameters), true, node.type.fields.lastOrNull { "Signal<" in it.type && it.access == Access.PUBLIC }?.name)
			if (spec.hasListener) {
				val list = spec.parameters.map { CppParameter(kept(it.type), it.name, null) }
				editor.addTo("init", "${spec.name}.connect(*this, [this](${list.joinToString { "${it.type} ${it.name}" }}) { $handler(${list.joinToString { it.name }}); });")
				editor.function(Access.PRIVATE, handler, "void", list, "")
			}
		}
		if (spec.script != null) listen(changes, spec.script, spec)
	}

	private fun listen(changes: Changes, script: VirtualFile, spec: MessageSpec) {
		val handler = handler(spec.name)
		if (spec.kind == MessageKind.EVENT) {
			changes.edit(script) { LuaEdits.addTo(it, "init", "self.listener:subscribe(Events.${spec.name}, \"$handler\")") }
			val fields = if (spec.parameters.isEmpty()) "" else "-- ${spec.parameters.joinToString { "e.${it.name}" }}"
			changes.edit(script) { LuaEdits.function(it, handler, listOf("e"), emptyList(), fields) }
		} else {
			changes.edit(script) { LuaEdits.addTo(it, if (spec.target == "self") "init" else "begin", "${spec.target}.${spec.name}:connect(self, \"$handler\")") }
			changes.edit(script) { text -> LuaEdits.function(text, handler, spec.parameters.map { it.name }, spec.parameters.map { "---@param ${it.name} ${LuaTypes.ofCpp(it.type)}" }, "") }
		}
	}

	fun applyInLua(changes: Changes, place: VirtualFile, spec: MessageSpec) {
		if (spec.sendAt != null) changes.edit(place) { insertLine(it, spec.sendAt, "self.${spec.name}:fire(${spec.parameters.joinToString { p -> p.name }})") }
		val types = spec.parameters.map { LuaTypes.ofCpp(it.type) }
		changes.edit(place) { text ->
			val script = LuaScript.parse(text)
			val type = if (types.isEmpty()) "Signal0" else "Signal${types.size}<${types.joinToString()}>"
			val code = "---@type $type\n${script.module}.${spec.name} = Signal.create(${types.joinToString { "\"$it\"" }})\n"
			val made = Regex("^[ \\t]*(?:local[ \\t]+)?${Regex.escape(script.module)}[ \\t]*=[ \\t]*\\{", RegexOption.MULTILINE).find(script.code) ?: return@edit null
			val end = CppEdits.lineEnd(text, es.nullptr.toast.code.closing(script.code, made.range.last))
			Edit(minOf(end + 1, text.length), (if (end == text.length) "\n" else "") + "\n" + code)
		}
		if (spec.hasListener) listen(changes, place, spec.copy(target = "self"))
		if (spec.script != null) listen(changes, spec.script, spec)
	}

	private val OPENS = Regex("\\{$|\\b(?:then|do|else|repeat)$|\\bfunction\\b[^()]*\\([^()]*\\)$")

	private fun insertLine(text: String, offset: Int, line: String): Edit {
		val start = CppEdits.lineStart(text, offset)
		val end = CppEdits.lineEnd(text, offset)
		if (text.substring(start, end).isBlank()) {
			val indent = text.substring(start, offset).ifEmpty { text.lastIndexOf('\n', maxOf(start - 2, 0)).let { CppEdits.indentAt(text, it + 1) } }
			return Edit(TextRange(start, end), indent + line)
		}
		val indent = CppEdits.indentAt(text, offset) + if (OPENS.containsMatchIn(text.substring(start, end).trimEnd())) CppEdits.unit(text) else ""
		return Edit(end, "\n$indent$line")
	}

	fun isInFunction(node: NodeClass, isHeader: Boolean, offset: Int): Boolean {
		val bodies = if (isHeader) node.type.methods.mapNotNull { it.body } else CppEdits.definitions(node.sourceCode ?: return false, node.type).map { it.body }
		return bodies.any { offset > it.startOffset && offset < it.endOffset }
	}

	fun nameProblem(kind: MessageKind, name: String, node: NodeClass?, script: LuaScript?, events: Set<String>): String? = when {
		name.isEmpty() -> "Enter a name"
		!CppNames.isName(name) || !CppNames.isLuaName(name) -> "Use letters, digits and _, and start with a letter"
		kind == MessageKind.EVENT && name in events -> "There's an event with this name. Lua can only tell them apart by it"
		kind == MessageKind.EVENT && node != null && (node.headerCode.types.any { it.name == name }) -> "The header has a type with this name"
		node != null && node.type.members.any { it.name == name } -> "${node.type.name} has a member with this name"
		script != null && (script.function(name) != null || Regex("\\b${script.module}\\.$name\\s*=").containsMatchIn(script.code)) -> "The script has something with this name"
		node != null && node.type.methods.any { it.name == handler(name) } -> "${node.type.name} has a function ${handler(name)} already"
		else -> null
	}
}

internal class MessageSetup(val node: NodeClass?, val script: LuaScript?, val scripts: List<ScriptFile>, val events: Set<String>, val canSend: Boolean)

internal class GenerateMessageDialog(place: NodeAction.Place, private val setup: MessageSetup) : FormDialog(place.project, if (setup.node != null) "Generate Event or Signal" else "Generate Signal") {
	private val offset = place.offset
	private val own = place.file
	val event = JBRadioButton("Event, for everyone who listens", setup.node != null)
	val signal = JBRadioButton("Signal of ${setup.node?.type?.name ?: "this script"}", setup.node == null)
	val name = JBTextField()
	val parameters = JBTextField()
	val send = JBCheckBox("Send it at the caret", setup.canSend)
	val listen = JBCheckBox("Listen in ${setup.node?.type?.name ?: "this script"}")
	val script = JBCheckBox("Listen in a script:")
	val file = ComboBox(setup.scripts.filter { it.file != own }.toTypedArray())
	val target: JBTextField = JBTextField(guess())
	private var guessed = target.text

	private val kind get() = if (event.isSelected) MessageKind.EVENT else MessageKind.SIGNAL
	private val chosen get() = (file.selectedItem as? ScriptFile)?.takeIf { script.isSelected }

	private fun isEnum(type: String) = setup.node != null && Regex("\\benum\\s+(?:class\\s+|struct\\s+)?${Regex.escape(type.substringAfterLast("::"))}\\b").containsMatchIn(setup.node.headerCode.code)

	private fun guess() = (file.selectedItem as? ScriptFile)?.let { chosen -> (setup.node?.type?.fullName ?: setup.script?.type?.base)?.let { Scripts.target(chosen.script, it) } } ?: "self"

	val spec: MessageSpec
		get() = MessageSpec(kind, name.text.trim(), CppNames.parameters(parameters.text).orEmpty(), offset.takeIf { setup.canSend && send.isSelected }, listen.isSelected, chosen?.file, target.text.trim())

	override val form = panel {
		if (setup.node != null) buttonsGroup {
			row { cell(event) }
			row { cell(signal) }
		}
		row("Name:") { cell(name).align(AlignX.FILL).focused() }
		row("Parameters:") { cell(parameters).align(AlignX.FILL).applyToComponent { toolTipText = "In C++: i32 amount, toast::Box<toast::Node> who" } }
		if (setup.canSend) row { cell(send) }
		row { cell(listen) }
		if (file.itemCount > 0) {
			row {
				cell(script)
				cell(file).align(AlignX.FILL).enabledIf(script.selected)
			}
			row("The node with the signal:") { cell(target).align(AlignX.FILL).applyToComponent { toolTipText = "What it's called in that script" } }.visibleIf(signal.selected).enabledIf(script.selected)
		}
	}

	init {
		file.addActionListener {
			if (target.text == guessed) target.text = guess().also { guessed = it }
		}
		start()
	}

	public override fun problem(): ValidationInfo? {
		GenerateMessage.nameProblem(kind, name.text.trim(), setup.node, setup.script, setup.events)?.let { return ValidationInfo(it, name) }
		val list = CppNames.parameters(parameters.text) ?: return ValidationInfo("Write each with its type and its name, with commas between them", parameters)
		val handler = GenerateMessage.handler(name.text.trim())
		return when {
			kind == MessageKind.SIGNAL && list.size > 4 -> ValidationInfo("A signal can have up to 4 parameters", parameters)
			list.firstOrNull { !CppNames.isLuaName(it.name) } != null -> ValidationInfo("${list.first { !CppNames.isLuaName(it.name) }.name} is a word of Lua", parameters)
			listen.isSelected && setup.script?.function(handler) != null -> ValidationInfo("The script has a function $handler already", name)
			chosen != null && kind == MessageKind.EVENT && list.any { LuaTypes.ofCpp(it.type) == "any" && !isEnum(it.type) } -> ValidationInfo("Lua doesn't get events with a ${list.first { LuaTypes.ofCpp(it.type) == "any" && !isEnum(it.type) }.type}", parameters)
			chosen?.script?.function(handler) != null -> ValidationInfo("That script has a function $handler already", file)
			chosen != null && kind == MessageKind.SIGNAL && !Regex("[A-Za-z_]\\w*(?:\\.[A-Za-z_]\\w*)*").matches(target.text.trim()) -> ValidationInfo("Enter self, or something like self.ball", target)
			else -> null
		}
	}
}

class GenerateMessageAction : NodeAction(NodeClasses.HEADERS + NodeClasses.SOURCES + "lua") {
	override fun start(place: Place) = place.compute({
		val text = place.editor.document.immutableCharSequence
		val isLua = place.file.extension == "lua"
		val node = if (isLua) null else NodeClasses.at(place.project, place.file, text, place.offset)
		if (!isLua && node == null) return@compute null
		val script = if (isLua) LuaScript.parse(text) else null
		val canSend = if (node != null) GenerateMessage.isInFunction(node, place.file == node.header, place.offset) else script!!.functionAt(place.offset)?.let { place.offset > it.range.endOffset && place.offset < it.end - 2 } == true
		val here = MessageScanner.scan(place.file.extension, text).filter { it.kind == MessageKind.EVENT && it.role == MessageRole.DECLARES }.map { it.name }
		val events = if (com.intellij.openapi.project.DumbService.isDumb(place.project)) emptySet() else Messages(place.project).events()
		MessageSetup(node, script, node?.let { Scripts.of(place.project, it.type.fullName) } ?: Scripts.all(place.project), events + here, canSend)
	}) { setup ->
		val dialog = GenerateMessageDialog(place, setup ?: return@compute place.say("There's no node class here"))
		if (!dialog.showAndGet()) return@compute
		val spec = dialog.spec
		val type = setup.node?.type?.fullName
		place.change {
			val changes = Changes("Generate ${spec.name}")
			if (type == null) GenerateMessage.applyInLua(changes, place.file, spec)
			else GenerateMessage.apply(changes, NodeClasses.inFile(place.project, place.file, currentText(place.file)).firstOrNull { it.type.fullName == type } ?: return@change null, place.file, spec)
			changes
		}
	}
}
