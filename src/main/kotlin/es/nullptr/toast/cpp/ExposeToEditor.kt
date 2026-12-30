package es.nullptr.toast.cpp

import com.intellij.codeInsight.intention.FileModifier
import com.intellij.codeInsight.intention.IntentionAction
import com.intellij.codeInsight.intention.preview.IntentionPreviewInfo
import com.intellij.icons.AllIcons
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.psi.PsiFile
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.RightGap
import com.intellij.ui.dsl.builder.columns
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.dsl.listCellRenderer.listCellRenderer
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import es.nullptr.toast.code.closing
import es.nullptr.toast.code.split
import es.nullptr.toast.project.ToastProject

data class ExposeSpec(val attributes: List<String>, val hasOptions: Boolean = false, val excluded: String? = null)

object ExposeToEditor {
	fun problem(type: CppType, member: CppMember, aliases: Map<String, String> = emptyMap()): String? = when {
		member.has("Reflect") -> "${member.name} is reflected already"
		member.isStatic -> "A static member can't be reflected"
		member is CppField -> when {
			"Signal<" in member.type -> "Signals are in the editor without an attribute"
			member.name in ReflectionCheck.RESERVED -> "The engine keeps the name ${member.name} for itself"
			member.indirection.contains('*') -> "A pointer can't be reflected. Use toast::Box<T> for a node"
			member.indirection.contains('[') -> "A C array can't be reflected. Use std::vector<T>"
			member.indirection.isNotEmpty() -> "A reference can't be reflected"
			member.isConst -> "A const member can't be reflected"
			FieldKind.isUnsupported(member.type, aliases) -> "The reflection generator doesn't know ${member.type}"
			else -> null
		}
		member is CppMethod -> when {
			member.name in TickScanner.LIFECYCLE -> "The engine calls ${member.name}() by itself"
			type.methods.count { it.name == member.name } > 1 -> "Reflected methods can't have overloads"
			else -> null
		}
		else -> null
	}

	fun candidates(file: CppFile, type: CppType): List<CppMember> = type.members.filter { problem(type, it, file.aliases) == null }

	fun memberAt(file: CppFile, offset: Int): Pair<CppType, CppMember>? {
		val type = file.typeAt(offset)?.takeIf { it.isNode } ?: return null
		val start = CppEdits.lineStart(file.text, offset)
		val end = CppEdits.lineEnd(file.text, offset)
		val member = type.members.firstOrNull { it.range.containsOffset(offset) } ?: type.members.singleOrNull { it.range.startOffset in start..end }
		return member?.let { type to it }
	}

	fun entries(file: CppFile, type: String): String {
		val match = Regex("\\benum\\s+(?:class\\s+|struct\\s+)?${Regex.escape(type.substringAfterLast("::"))}\\b[^{;]*\\{").find(file.code) ?: return ""
		var value = 0
		val entries = split(file.code, match.range.last + 1, closing(file.code, match.range.last)).map { part ->
			val text = part.substring(file.code.toString())
			if ('=' in text) value = text.substringAfter('=').trim().toIntOrNull() ?: return ""
			readable(text.substringBefore('=').trim()) to value++
		}
		return entries.joinToString { (name, number) -> if (entries.withIndex().all { (i, each) -> each.second == i }) name else "$name=$number" }
	}

	private fun readable(name: String) = name.split('_').filter { it.isNotEmpty() }.joinToString(" ").replaceFirstChar(Char::uppercase)

	fun apply(changes: Changes, node: NodeClass, member: String, spec: ExposeSpec) {
		attribute(changes, node, member, spec.attributes)
		val editor = NodeEditor(changes, node)
		if (spec.excluded != null) {
			val other = node.type.members.firstOrNull { it.name == spec.excluded }
			if (other == null) editor.member(node.type.members.first { it.name == member }.access, "[[Reflect, LayersExcluded]]\nu32 ${spec.excluded} = 0;", true, member)
			else if (!other.has("LayersExcluded")) attribute(changes, node, spec.excluded, listOf("LayersExcluded"))
		}
		if (spec.hasOptions) options(changes, node, member)
	}

	private fun attribute(changes: Changes, node: NodeClass, member: String, attributes: List<String>) = changes.edit(node.header) { text ->
		val found = CppFile.parse(text).type(node.type.fullName)?.members?.firstOrNull { it.name == member } ?: return@edit null
		val list = found.lists.firstOrNull()
		val all = listOfNotNull("Reflect".takeIf { !found.has("Reflect") }) + attributes.filter { !found.has(it.substringBefore('(')) }
		when {
			all.isEmpty() -> null
			list != null -> Edit(list.startOffset + 2, all.joinToString() + if (list.length > 4) ", " else "")
			else -> Edit(found.range.startOffset, "[[${all.joinToString()}]]\n${CppEdits.indentAt(text, found.range.startOffset)}")
		}
	}

	private fun options(changes: Changes, node: NodeClass, field: String) {
		val lines = "if (field_name == \"$field\") {\n\treturn { };\n}"
		val function = "inspectorOptions"
		val inline = node.method(function)
		val definition = node.definition(function)
		if (inline == null) {
			val base = node.type.bases.firstOrNull()?.name ?: "toast::Node"
			val signature = "(std::string_view field_name)"
			val body = "\n" + (lines + "\nreturn $base::$function(field_name);").lines().joinToString("") { "\t$it\n" }
			val editor = NodeEditor(changes, node)
			if (node.source == null) editor.member(Access.PROTECTED, "auto $function$signature -> std::vector<std::string> override {$body}", true)
			else {
				editor.member(Access.PROTECTED, "auto $function$signature -> std::vector<std::string> override;", true)
				changes.edit(node.source) { text -> CppEdits.definition(CppFile.parse(text), node.type) { "auto $it::$function$signature -> std::vector<std::string> {$body}" } }
			}
			return
		}
		val name = inline.parameters.firstOrNull()?.name?.ifEmpty { null } ?: definition?.parameters?.firstOrNull()?.name ?: "field_name"
		val (file, isInline) = if (inline.body != null) node.header to true else (node.source?.takeIf { definition != null } ?: return) to false
		changes.edit(file) { text ->
			val code = CppFile.parse(text)
			val body = (if (isInline) code.type(node.type.fullName)?.methods?.firstOrNull { it.name == function }?.body else CppEdits.definitions(code, node.type).firstOrNull { it.name == function }?.body) ?: return@edit null
			val indent = CppEdits.indentAt(text, body.startOffset) + CppEdits.unit(text)
			Edit(body.startOffset + 1, "\n" + lines.replace("field_name", name).lines().joinToString("\n") { indent + it })
		}
	}

	fun ask(place: NodeAction.Place, node: NodeClass, member: CppMember) {
		val name = node.type.fullName
		val dialog = ExposeDialog(place.project, node, member)
		if (!dialog.showAndGet()) return
		val spec = dialog.spec
		place.change {
			val now = NodeClasses.inFile(place.project, node.header, currentText(node.header)).firstOrNull { it.type.fullName == name } ?: return@change null
			Changes("Expose ${member.name}").also { apply(it, now, member.name, spec) }
		}
	}
}

internal class ExposeDialog(project: Project, private val node: NodeClass, private val member: CppMember) : FormDialog(project, "Expose ${member.name} to the Editor") {
	private val field = member as? CppField
	private val kind = field?.let { FieldKind.of(it.type) }
	private val isArray = field != null && FieldKind.isArray(field.type)
	private val isNumber = kind?.isNumber == true
	private val isVector = kind == FieldKind.VEC2 || kind == FieldKind.VEC3 || kind == FieldKind.VEC4
	private val isMethod = member is CppMethod
	private val canButton = member is CppMethod && member.returnType == "void" && member.parameters.isEmpty()
	private val canLayers = field != null && !isArray && FieldKind.element(field.type) in setOf("u32", "uint32_t", "std::uint32_t")

	val label = JBTextField()
	val group = JBTextField()
	val subgroup = JBTextField()
	val unit = JBTextField()
	val min = JBTextField()
	val max = JBTextField()
	val slider = JBCheckBox("Slider")
	val color = JBCheckBox("Color picker")
	val enum = JBTextField(field?.let { ExposeToEditor.entries(node.headerCode, it.type) }.orEmpty())
	val options = JBCheckBox("Dropdown that the class fills")
	val excluded = JBTextField()
	val button = JBCheckBox("Button in the inspector", canButton)
	val editing = ComboBox(arrayOf(Editing.FREE, Editing.NOT_SAVED, Editing.READ_ONLY, Editing.SHOWN_ONLY)).also { it.renderer = textListCellRenderer("") { each -> each.text } }

	enum class Editing(val text: String, val attribute: String?) {
		FREE("Edit and save", null), NOT_SAVED("Edit, don't save", "NoSerialize"), READ_ONLY("Only show", "ReadOnly"), SHOWN_ONLY("Only show, but save", "InspectorNoModify")
	}

	val spec: ExposeSpec
		get() {
			fun named(name: String, field: JBTextField) = field.text.trim().ifEmpty { null }?.let { "$name(\"$it\")" }
			val attributes = if (isMethod) listOfNotNull(if (!canButton || !button.isSelected) null else if (label.text.isBlank()) "Button" else "Button(\"${label.text.trim()}\")")
			else listOfNotNull(named("Name", label), named("Group", group), named("Subgroup", subgroup), named("Unit", unit),
				if (min.text.isBlank()) null else "${if (slider.isSelected) "Slider" else "Range"}(${min.text.trim()}, ${max.text.trim()})",
				"Color".takeIf { color.isSelected }, entries().ifEmpty { null }?.joinToString(prefix = "Enum(", postfix = ")") { "\"$it\"" }, "Options".takeIf { options.isSelected },
				named("Layers", excluded), (editing.selectedItem as Editing).attribute)
			return ExposeSpec(attributes, options.isSelected, excluded.text.trim().ifEmpty { null })
		}

	private fun entries() = enum.text.split(',').map { it.trim() }.filter { it.isNotEmpty() }

	override val form = panel {
		if (field != null && field.siblings > 1) row { comment("The declaration has ${field.siblings} variables, and all of them get this") }
		if (!isMethod || canButton) row("Label:") { cell(label).align(AlignX.FILL).applyToComponent { toolTipText = "Empty to make it from the name" } }
		if (isMethod) {
			if (canButton) row { cell(button) }
			else row { comment("Scripts and signals can call it. Only a void method without parameters can have a button") }
		} else {
			row("Group:") {
				cell(group).columns(14).gap(RightGap.SMALL)
				label("Subgroup:")
				cell(subgroup).columns(14)
			}
			if (isNumber || isVector || kind == FieldKind.QUATERNION) row("Unit:") { cell(unit).columns(8) }
			if (isNumber || isVector) row("Limits:") {
				cell(min).columns(6).gap(RightGap.SMALL)
				label("to").gap(RightGap.SMALL)
				cell(max).columns(6)
				if (isNumber && !isArray) cell(slider)
			}
			if (kind == FieldKind.VEC3 || kind == FieldKind.VEC4) row { cell(color) }
			if (kind == FieldKind.INT && !isArray) row("Dropdown:") { cell(enum).align(AlignX.FILL).applyToComponent { toolTipText = "The names of its values from 0 on, or with a number for each: Off=0, On=4" } }
			if (kind == FieldKind.STRING && !isArray) row { cell(options).applyToComponent { toolTipText = "In inspectorOptions(), which is added if it's missing" } }
			if (canLayers) row("Excluded layers:") { cell(excluded).align(AlignX.FILL).applyToComponent { toolTipText = "The u32 that has the other half of a layer grid. It's added if it's missing" } }
			row("In the inspector:") { cell(editing) }
		}
	}

	init {
		start()
	}

	public override fun problem(): ValidationInfo? {
		val number = Regex("[+-]?(?:\\d+\\.?\\d*|\\.\\d+)(?:[eE][+-]?\\d+)?")
		for (text in listOf(label, unit, enum)) if (text.text.any { it in "\"\\" }) return ValidationInfo("Quotes and \\ break the generated code", text)
		for (text in listOf(group, subgroup)) if (text.text.isNotBlank() && !Regex("[A-Za-z][A-Za-z0-9 ]*").matches(text.text.trim())) return ValidationInfo("Use letters, digits and spaces: it becomes part of the generated code", text)
		return when {
			subgroup.text.isNotBlank() && group.text.isBlank() -> ValidationInfo("A subgroup needs a group", group)
			min.text.isBlank() != max.text.isBlank() -> ValidationInfo("Limits need both ends", if (min.text.isBlank()) min else max)
			min.text.isBlank() -> if (slider.isSelected) ValidationInfo("A slider needs limits", min) else enumProblem()
			!number.matches(min.text.trim()) -> ValidationInfo("This has to be a plain number", min)
			!number.matches(max.text.trim()) -> ValidationInfo("This has to be a plain number", max)
			min.text.trim().toDouble() >= max.text.trim().toDouble() -> ValidationInfo("The end has to be more than the start", max)
			else -> enumProblem()
		}
	}

	private fun enumProblem(): ValidationInfo? {
		val entries = entries()
		val other = excluded.text.trim()
		return when {
			entries.isNotEmpty() && ReflectionCheck.enumProblem(entries) != null -> ValidationInfo(ReflectionCheck.enumProblem(entries)!!, enum)
			other.isEmpty() -> null
			!CppNames.isName(other) || other == member.name -> ValidationInfo("Enter the name of another member", excluded)
			node.type.members.firstOrNull { it.name == other }.let { it != null && (it !is CppField || FieldKind.of(it.type) != FieldKind.INT || FieldKind.isArray(it.type)) } -> ValidationInfo("$other isn't an integer", excluded)
			else -> null
		}
	}
}

class ExposeToEditorAction : NodeAction(NodeClasses.HEADERS) {
	override fun start(place: Place) = place.compute({
		val text = place.editor.document.immutableCharSequence
		NodeClasses.at(place.project, place.file, text, place.offset)?.let { it to ExposeToEditor.memberAt(it.headerCode, place.offset)?.second }
	}) { found ->
		val (node, member) = found ?: return@compute place.say("There's no node class here")
		val problem = member?.let { ExposeToEditor.problem(node.type, it, node.headerCode.aliases) }
		if (member != null) return@compute if (problem == null) ExposeToEditor.ask(place, node, member) else place.say(problem)
		val all = ExposeToEditor.candidates(node.headerCode, node.type)
		if (all.isEmpty()) return@compute place.say("${node.type.name} has nothing that can be exposed")
		JBPopupFactory.getInstance().createPopupChooserBuilder(all).setTitle("Expose to the Editor").setNamerForFiltering { it.name }
			.setRenderer(listCellRenderer<CppMember> {
				icon(if (value is CppMethod) AllIcons.Nodes.Method else AllIcons.Nodes.Field)
				text(if (value is CppMethod) "${value.name}()" else value.name)
			})
			.setItemChosenCallback { ExposeToEditor.ask(place, node, it) }.createPopup().showInBestPositionFor(place.editor)
	}
}

class ExposeToEditorIntention : IntentionAction, DumbAware {
	override fun getText() = "Expose to the editor"
	override fun getFamilyName() = text
	override fun startInWriteAction() = false
	override fun getFileModifierForPreview(target: PsiFile): FileModifier? = null
	override fun generatePreview(project: Project, editor: Editor, file: PsiFile): IntentionPreviewInfo = IntentionPreviewInfo.Html("Adds [[Reflect]], and the attributes you choose for this type")

	override fun isAvailable(project: Project, editor: Editor?, file: PsiFile?): Boolean {
		if (editor == null || file?.virtualFile?.extension?.lowercase() !in NodeClasses.HEADERS || ToastProject.of(project).manifest == null) return false
		val text = editor.document.immutableCharSequence
		if ("ToastNode" !in text) return false
		val code = CppFile.parse(text)
		val (type, member) = ExposeToEditor.memberAt(code, editor.caretModel.offset) ?: return false
		return ExposeToEditor.problem(type, member, code.aliases) == null
	}

	override fun invoke(project: Project, editor: Editor?, file: PsiFile?) {
		val place = NodeAction.Place(project, editor ?: return, file?.virtualFile ?: return, editor.caretModel.offset)
		place.compute({
			NodeClasses.at(project, place.file, editor.document.immutableCharSequence, place.offset)?.let { node -> ExposeToEditor.memberAt(node.headerCode, place.offset)?.let { node to it.second } }
		}) { found -> found?.let { (node, member) -> ExposeToEditor.ask(place, node, member) } }
	}
}
