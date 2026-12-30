package es.nullptr.toast.cpp

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.panel
import es.nullptr.toast.code.closing
import es.nullptr.toast.code.split
import es.nullptr.toast.code.withoutComments
import es.nullptr.toast.project.ToastProject

data class NodeClassSpec(val name: String, val base: NodeBase, val namespace: String, val folder: String, val functions: List<String>)

object NewNodeClass {
	class Setup(val bases: List<NodeBase>, val namespace: String, val folder: String, val files: Set<String>)

	fun setup(project: Project, selected: VirtualFile?): Setup? {
		val root = NodeClasses.folder(project) ?: return null
		val own = NodeClasses.all(project)
		val dir = selected?.let { if (it.isDirectory) it else it.parent }?.takeIf { VfsUtilCore.isAncestor(root, it, false) }
			?: own.groupBy { it.header.parent }.maxByOrNull { it.value.size }?.key ?: root
		val near = own.filter { it.header.parent == dir }.ifEmpty { own }.mapNotNull { it.type.namespace?.fullName?.ifEmpty { null } }
		val namespace = near.groupBy { it }.maxByOrNull { it.value.size }?.key ?: ToastProject.of(project).info?.namespace.orEmpty()
		val files = HashSet<String>()
		VfsUtilCore.iterateChildrenRecursively(root, null) { file ->
			if (!file.isDirectory) VfsUtilCore.getRelativePath(file, root)?.let { files += it.lowercase() }
			true
		}
		return Setup(NodeBases.of(project), namespace, VfsUtilCore.getRelativePath(dir, root).orEmpty(), files)
	}

	fun paths(spec: NodeClassSpec): Pair<String, String> = (if (spec.folder.isEmpty()) "" else spec.folder.trim('/') + "/").let { "$it${CppNames.snake(spec.name)}.hpp" to "$it${CppNames.snake(spec.name)}.cpp" }

	fun create(project: Project, spec: NodeClassSpec): Changes? {
		val root = NodeClasses.folder(project) ?: return null
		val (header, source) = paths(spec)
		val changes = Changes("Create ${spec.name}")
		changes.create(root, header, header(spec, NodeClasses.macro(project)))
		changes.create(root, source, source(spec, header))
		build(project, root, source)?.let { (file, edit) -> changes.edit(file) { edit } }
		changes.focus(header) { text -> text.indexOf("class ").coerceAtLeast(0) }
		return changes
	}

	fun header(spec: NodeClassSpec, macro: String?): String {
		val include = spec.base.header?.let { if (spec.base.isOwn) "#include \"$it\"\n\n" else "#include <$it>\n\n" }.orEmpty()
		val functions = if (spec.functions.isEmpty()) "" else "private:\n" + spec.functions.joinToString("") { "\tvoid $it();\n" }
		return "#pragma once\n\n$include" + inNamespace(spec, "class [[ToastNode]] ${macro?.let { "$it " }.orEmpty()}${spec.name} : public ${spec.base.name} {\n$functions};\n")
	}

	fun source(spec: NodeClassSpec, header: String): String =
		"#include \"$header\"\n\n" + inNamespace(spec, spec.functions.joinToString("\n") { "void ${spec.name}::$it() {\n}\n" })

	private fun inNamespace(spec: NodeClassSpec, code: String) = if (spec.namespace.isEmpty()) code else "namespace ${spec.namespace} {\n\n$code${if (code.isEmpty()) "" else "\n"}}\n"

	private fun build(project: Project, root: VirtualFile, source: String): Pair<VirtualFile, Edit>? {
		val file = generateSequence(root) { it.parent }.take(3).takeWhile { VfsUtilCore.isAncestor(ToastProject.of(project).dir ?: root, it, false) }.firstNotNullOfOrNull { it.findChild("xmake.lua") } ?: return null
		val prefix = VfsUtilCore.getRelativePath(root, file.parent) ?: return null
		return addFiles(currentText(file), if (prefix.isEmpty()) source else "$prefix/$source")?.let { file to it }
	}

	internal fun addFiles(text: CharSequence, path: String): Edit? {
		val code = withoutComments(text, true)
		val calls = Regex("\\badd_files\\s*\\(").findAll(code).toList()
		val patterns = calls.flatMap { call -> split(code, call.range.last + 1, closing(code, call.range.last)).map { it.substring(text.toString()) } }
		if (patterns.any { !it.startsWith('"') && !it.startsWith('\'') && !it.startsWith('{') } || patterns.any { covers(it.trim('"', '\''), path) }) return null
		val last = calls.lastOrNull { ".cpp" in text.subSequence(it.range.first, closing(code, it.range.last)) } ?: return null
		val end = minOf(closing(code, last.range.last) + 1, text.length)
		return Edit(end, "\n${CppEdits.indentAt(text, last.range.first)}add_files(\"$path\")")
	}

	private fun covers(pattern: String, path: String): Boolean =
		Regex(Regex("\\*\\*|\\*|[^*]+").findAll(pattern.substringBefore('|').removePrefix("./").replace("(", "").replace(")", "")).joinToString("") { if (it.value == "**") ".*" else if (it.value == "*") "[^/]*" else Regex.escape(it.value) }).matches(path)
}

internal class NewNodeClassDialog(project: Project, private val setup: NewNodeClass.Setup) : FormDialog(project, "New Toast Node Class") {
	val name = JBTextField()
	private val base = nodeField(project, setup.bases, "toast::Node3D", true)
	private val namespace = JBTextField(setup.namespace)
	private val folder = JBTextField(setup.folder)
	private val functions = LIFECYCLE.associateWith { (function, _) -> JBCheckBox("$function()", function == "begin" || function == "tick") }

	val spec: NodeClassSpec get() = NodeClassSpec(name.text.trim(), NodeBases.find(setup.bases, base.text)!!, namespace.text.trim(), folder.text.trim().trim('/'), TickScanner.LIFECYCLE.filter { each -> functions.any { it.key.first == each && it.value.isSelected } })

	override val form = panel {
		row("Name:") { cell(name).align(AlignX.FILL).focused() }
		row("Base type:") { cell(base).align(AlignX.FILL) }
		row("Namespace:") { cell(namespace).align(AlignX.FILL) }
		row("Folder:") { cell(folder).align(AlignX.FILL).applyToComponent { toolTipText = "In the project's source folder. The files get the name in snake_case" } }
		group("Functions") {
			for (pair in functions.entries.chunked(2)) row { for ((function, box) in pair) cell(box).applyToComponent { toolTipText = function.second }.gap(com.intellij.ui.dsl.builder.RightGap.COLUMNS) }.layout(com.intellij.ui.dsl.builder.RowLayout.PARENT_GRID)
		}
	}

	init {
		start()
	}

	public override fun problem(): ValidationInfo? {
		val text = name.text.trim()
		val folder = folder.text.trim().trim('/')
		return when {
			text.isEmpty() -> ValidationInfo("Enter a name", name)
			!CppNames.isName(text) -> ValidationInfo("This isn't a C++ name", name)
			setup.bases.any { it.shortName.equals(text, true) && it.isOwn } -> ValidationInfo("The project has a node type with this name", name)
			NodeBases.find(setup.bases, base.text) == null -> ValidationInfo("There's no node type with this name", base)
			namespace.text.isNotBlank() && !CppNames.isNamespace(namespace.text.trim()) -> ValidationInfo("This isn't a C++ namespace", namespace)
			folder.isNotEmpty() && folder.split('/').any { !Regex("[\\w. -]+").matches(it) || it.all { c -> c == '.' } } -> ValidationInfo("This isn't a folder in the source folder", this.folder)
			else -> NewNodeClass.paths(NodeClassSpec(text, setup.bases.first(), "", folder, emptyList())).toList().firstOrNull { it.lowercase() in setup.files }?.let { ValidationInfo("There's a $it already", name) }
		}
	}

	private companion object {
		val LIFECYCLE = listOf("init" to "The tree is built, but doesn't run yet", "begin" to "The node goes live", "tick" to "Every frame", "fixedTick" to "Every fixed step", "earlyTick" to "Before every tick", "lateTick" to "After every tick",
			"onEnable" to "It was enabled", "onDisable" to "It was disabled", "end" to "It leaves the live world", "destroy" to "Before it's freed", "load" to "Its fields were read", "save" to "Before it's written")
	}
}

class NewNodeClassAction : AnAction(), DumbAware {
	override fun getActionUpdateThread() = ActionUpdateThread.BGT

	override fun update(e: AnActionEvent) {
		val project = e.project
		e.presentation.isEnabledAndVisible = project != null && NodeClasses.folder(project) != null
	}

	override fun actionPerformed(e: AnActionEvent) {
		val project = e.project ?: return
		val selected = e.getData(CommonDataKeys.VIRTUAL_FILE)
		Changes.compute(project, { NewNodeClass.setup(project, selected) }) { setup ->
			val dialog = NewNodeClassDialog(project, setup ?: return@compute)
			if (dialog.showAndGet()) dialog.spec.let { spec -> Changes.compute(project, { NewNodeClass.create(project, spec) }) { it?.apply(project) } }
		}
	}
}
