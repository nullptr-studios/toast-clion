package es.nullptr.toast.cpp

import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import es.nullptr.toast.lua.LuaFunction
import es.nullptr.toast.lua.LuaScript

data class ToCppSpec(val name: String, val returnType: String, val parameters: List<CppParameter>, val isMoved: Boolean)

object MoveCode {
	private fun lines(text: String): List<String> {
		val all = text.lines().dropWhile { it.isBlank() }.dropLastWhile { it.isBlank() }
		val shared = all.filter { it.isNotBlank() }.minOfOrNull { line -> line.length - line.trimStart().length } ?: 0
		return all.map { it.drop(minOf(shared, it.length - it.trimStart().length)).trimEnd() }
	}

	private fun bodyOf(script: LuaScript, function: LuaFunction): String {
		val open = script.code.indexOf('(', function.range.endOffset)
		val from = es.nullptr.toast.code.closing(script.code, open) + 1
		return script.text.substring(from, maxOf(from, function.end - 3))
	}

	fun toCpp(script: LuaScript, function: LuaFunction, nodes: List<NodeBase>): ToCppSpec {
		val text = script.text.toString()
		val comments = LuaEdits.comments(text, function).substring(text)
		val written = Regex("---\\s*@param\\s+(\\w+)(\\?)?\\s+([^\\s]+)").findAll(comments).associate { it.groupValues[1] to it.groupValues[3] }
		val returned = Regex("---\\s*@return\\s+([^\\s,]+)").find(comments)?.groupValues?.get(1)
		val body = bodyOf(script, function)
		val parameters = function.parameters.filter { it != "..." }.map { CppParameter(written[it]?.let { type -> LuaTypes.toCpp(type, nodes) } ?: LuaTypes.guess(it, body), it, null) }
		val name = if (function.name == "_end") "end" else function.name
		return if (name in TickScanner.LIFECYCLE) ToCppSpec(name, "void", emptyList(), false) else ToCppSpec(name, returned?.let { LuaTypes.toCpp(it, nodes) } ?: LuaTypes.guessReturn("()$body"), parameters, false)
	}

	fun problem(node: NodeClass, name: String): String? = when {
		!CppNames.isName(name) -> "This isn't a C++ name"
		name !in TickScanner.LIFECYCLE && node.type.members.any { it.name == name } -> "${node.type.name} has a $name already"
		else -> null
	}

	fun createInCpp(changes: Changes, node: NodeClass, file: VirtualFile, function: String, spec: ToCppSpec) {
		val script = LuaScript.parse(changes.text(file))
		val from = script.function(function) ?: return
		val comment = comment("//", file.name, lines(bodyOf(script, from)))
		val editor = NodeEditor(changes, node)
		if (spec.name in TickScanner.LIFECYCLE) editor.addTo(spec.name, comment)
		else editor.function(Access.PUBLIC, spec.name, spec.returnType, spec.parameters, comment + if (spec.returnType == "void") "" else "\nreturn {};", "[[Reflect]]")
		if (spec.isMoved) changes.edit(file) { text -> remove(text, function) }
	}

	private fun comment(mark: String, from: String, lines: List<String>) =
		if (lines.isEmpty()) "$mark From $from, where it was empty" else (listOf("$mark From $from, still to be written here:") + lines.map { "$mark ${it.replace("\t", "    ")}".trimEnd() }).joinToString("\n") { it.trimEnd('\\') }

	private fun remove(text: String, name: String): Edit? {
		val function = LuaScript.parse(text).function(name) ?: return null
		var end = CppEdits.lineEnd(text, function.end)
		if (text.substring(function.end, end).isNotBlank()) return Edit(TextRange(LuaEdits.comments(text, function).startOffset, function.end), "")
		while (end < text.length && text[end].isWhitespace()) end++
		return Edit(TextRange(LuaEdits.comments(text, function).startOffset, CppEdits.lineStart(text, end).takeIf { end < text.length } ?: text.length), "")
	}

	fun problem(script: LuaScript, method: CppMethod): String? = NewLuaScript.luaName(method.name).let { name ->
		when {
			!CppNames.isLuaName(name) -> "$name is a word of Lua"
			script.function(name) != null -> "The script has a function $name already"
			else -> null
		}
	}

	fun createInLua(changes: Changes, node: NodeClass, method: CppMethod, script: VirtualFile) {
		val definition = node.definition(method.name)
		val (code, body) = if (method.body != null) node.headerCode to method.body else node.sourceCode to definition?.body
		val lines = body?.let { lines(code!!.text.substring(it.startOffset + 1, maxOf(it.startOffset + 1, it.endOffset - 1))) }.orEmpty()
		val parameters = method.parameters.mapIndexed { i, each -> each.copy(name = each.name.ifEmpty { "arg${i + 1}" }.let { if (CppNames.isLuaName(it)) it else "${it}_" }) }
		val comments = parameters.map { "---@param ${it.name} ${LuaTypes.ofCpp(it.type)}" } + if (method.returnType == "void") emptyList() else listOf("---@return ${LuaTypes.ofCpp(method.returnType)}")
		changes.edit(script) { LuaEdits.function(it, NewLuaScript.luaName(method.name), parameters.map { p -> p.name }, comments, comment("--", (if (method.body != null) node.header else node.source ?: node.header).name, lines)) }
	}

	private fun CharSequence.substring(from: Int, to: Int) = subSequence(from, to).toString()
}

internal class CreateInCppDialog(place: NodeAction.Place, private val classes: List<NodeClass>, private val spec: ToCppSpec) : FormDialog(place.project, "Create in C++") {
	private val isLifecycle = spec.name in TickScanner.LIFECYCLE
	val type = ComboBox(classes.toTypedArray()).also { it.renderer = textListCellRenderer("") { each -> each.type.fullName } }
	val name = JBTextField(spec.name)
	val parameters = JBTextField(spec.parameters.joinToString { "${it.type} ${it.name}" })
	val returned = JBTextField(spec.returnType)
	val isMoved = JBCheckBox("Delete it in the script")

	val node get() = type.selectedItem as NodeClass
	val result get() = ToCppSpec(name.text.trim(), returned.text.trim(), CppNames.parameters(parameters.text).orEmpty(), isMoved.isSelected)

	override val form = panel {
		row("Class:") { cell(type).align(AlignX.FILL).focused() }
		if (!isLifecycle) {
			row("Name:") { cell(name).align(AlignX.FILL) }
			row("Parameters:") { cell(parameters).align(AlignX.FILL).applyToComponent { toolTipText = "Guessed from the function, so have a look at the types" } }
			row("Returns:") { cell(returned).align(AlignX.FILL) }
		}
		row { cell(isMoved).applyToComponent { toolTipText = "While it's in both, the engine runs both. The code is only copied as a comment" } }
	}

	init {
		start()
	}

	public override fun problem(): ValidationInfo? {
		val type = returned.text.trim()
		return MoveCode.problem(node, name.text.trim())?.let { ValidationInfo(it, name.takeIf { !isLifecycle } ?: this.type) }
			?: if (isLifecycle) null
			else if (name.text.trim() in TickScanner.LIFECYCLE) ValidationInfo("The engine calls ${name.text.trim()}() by itself. Choose another name", name)
			else if (CppNames.parameters(parameters.text) == null) ValidationInfo("Write each with its type and its name, with commas between them", parameters)
			else if (type != "void" && CppNames.parameters("$type a")?.size != 1) ValidationInfo("This isn't a C++ type", returned)
			else null
	}
}

class CreateInCppAction : NodeAction(listOf("lua")) {
	private class Found(val function: LuaFunction, val classes: List<NodeClass>, val spec: ToCppSpec)

	override fun start(place: Place) = place.compute({
		val script = LuaScript.parse(place.editor.document.immutableCharSequence)
		val function = script.functionAt(place.offset) ?: return@compute null
		val used = Scripts.types(place.project, place.file)
		val classes = NodeClasses.all(place.project).sortedByDescending { it.type.name == script.type?.base || it.type.fullName in used }
		Found(function, classes, MoveCode.toCpp(script, function, NodeBases.of(place.project)))
	}) { found ->
		if (found == null) return@compute place.say("Put the caret in a function of the script")
		if (found.classes.isEmpty()) return@compute place.say("The project has no node class in C++. New | Toast Node Class makes one")
		val dialog = CreateInCppDialog(place, found.classes, found.spec)
		if (!dialog.showAndGet()) return@compute
		val (spec, node) = dialog.result to dialog.node
		place.change {
			val now = NodeClasses.inFile(place.project, node.header, currentText(node.header)).firstOrNull { it.type.fullName == node.type.fullName } ?: return@change null
			Changes("Create ${spec.name} in C++").also {
				MoveCode.createInCpp(it, now, place.file, found.function.name, spec)
				it.focus((now.source ?: now.header).path) { text -> maxOf(text.indexOf("::${spec.name}("), text.indexOf(" ${spec.name}(").takeIf { now.source == null } ?: -1) }
			}
		}
	}
}

internal class CreateInLuaDialog(place: NodeAction.Place, private val method: CppMethod, scripts: List<ScriptFile>) : FormDialog(place.project, "Create ${method.name}() in Lua") {
	val file = ComboBox(scripts.toTypedArray())

	override val form = panel {
		row("Script:") { cell(file).align(AlignX.FILL).focused() }
		row { comment(if (method.has("Reflect") || method.name in TickScanner.LIFECYCLE) "The engine runs both, so delete the one that's too much. The code is only copied as a comment" else "The code is only copied as a comment") }
	}

	init {
		start()
	}

	public override fun problem() = MoveCode.problem((file.selectedItem as ScriptFile).script, method)?.let { ValidationInfo(it, file) }
}

class CreateInLuaAction : NodeAction(CPP) {
	private class Found(val node: NodeClass, val method: CppMethod?, val scripts: List<ScriptFile>)

	override fun start(place: Place) = place.compute({
		val node = NodeClasses.at(place.project, place.file, place.editor.document.immutableCharSequence, place.offset) ?: return@compute null
		val isHeader = place.file == node.header
		val method = if (isHeader) ExposeToEditor.memberAt(node.headerCode, place.offset)?.second as? CppMethod else node.sourceCode?.definitionAt(place.offset)?.let { node.method(it.name) }
		Found(node, method, Scripts.of(place.project, node.type.fullName))
	}) { found ->
		val method = found?.method ?: return@compute place.say("Put the caret in a method of a node class")
		if (found.scripts.isEmpty()) return@compute place.say("The project has no scripts. New | Toast Lua Script makes one")
		val dialog = CreateInLuaDialog(place, method, found.scripts)
		if (!dialog.showAndGet()) return@compute
		val script = dialog.file.selectedItem as ScriptFile
		place.change {
			Changes("Create ${method.name} in Lua").also {
				MoveCode.createInLua(it, found.node, method, script.file)
				it.focus(script.file.path) { text -> LuaScript.parse(text).function(NewLuaScript.luaName(method.name))?.range?.startOffset ?: 0 }
			}
		}
	}
}
