package es.nullptr.toast.cpp

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.RightGap
import com.intellij.ui.dsl.builder.RowLayout
import com.intellij.ui.dsl.builder.panel
import es.nullptr.toast.assets.MetaFile
import es.nullptr.toast.lua.LuaScript
import es.nullptr.toast.project.ToastProject

data class LuaScriptSpec(val file: String, val type: String, val base: String, val folder: String, val functions: List<String>)

object NewLuaScript {
	class Setup(val bases: List<NodeBase>, val folder: String, val types: Set<String>)

	private fun scripts(project: Project): List<VirtualFile> {
		val found = ArrayList<VirtualFile>()
		for (root in ToastProject.of(project).roots) VfsUtilCore.iterateChildrenRecursively(root.dir, null) { file ->
			ProgressManager.checkCanceled()
			if (!file.isDirectory && file.extension == "lua") found += file
			true
		}
		return found
	}

	fun setup(project: Project, selected: VirtualFile?): Setup? {
		val toast = ToastProject.of(project)
		val root = toast.roots.firstOrNull() ?: return null
		val scripts = scripts(project)
		val folder = selected?.let { if (it.isDirectory) it else it.parent }?.takeIf { dir -> toast.roots.any { VfsUtilCore.isAncestor(it.dir, dir, false) } }
			?: scripts.groupBy { it.parent }.maxByOrNull { it.value.size }?.key ?: root.dir
		return Setup(NodeBases.of(project), uri(toast, folder), scripts.mapNotNull { LuaScript.parse(currentText(it)).type?.name }.toSet())
	}

	private fun uri(toast: ToastProject, folder: VirtualFile) = toast.uriOf(folder) ?: toast.roots.first { it.dir == folder }.prefix

	private fun place(project: Project, spec: LuaScriptSpec): Pair<VirtualFile, String>? {
		val root = ToastProject.of(project).roots.firstOrNull { "${spec.folder.trimEnd('/')}/".startsWith(it.prefix) || spec.folder == it.prefix } ?: return null
		val folder = spec.folder.removePrefix(root.prefix).trim('/')
		return root.dir to (if (folder.isEmpty()) "" else "$folder/") + spec.file + ".lua"
	}

	fun exists(project: Project, folder: String, file: String): Boolean = place(project, LuaScriptSpec(file, "", "", folder, emptyList()))?.let { (root, path) -> root.findFileByRelativePath(path) != null } ?: false
	fun isFolder(project: Project, folder: String): Boolean = place(project, LuaScriptSpec("a", "", "", folder, emptyList()))?.let { (root, path) ->
		path.substringBeforeLast('/', "").let { at -> at.isEmpty() || at.split('/').all { Regex("[\\w. -]+").matches(it) && it.any { c -> c != '.' } } && root.findFileByRelativePath(at)?.isDirectory != false }
	} ?: false

	fun create(project: Project, spec: LuaScriptSpec): Changes? {
		val (root, path) = place(project, spec) ?: return null
		val changes = Changes("Create ${spec.file}.lua")
		if (root.findFileByRelativePath("$path.${MetaFile.EXTENSION}") == null) changes.create(root, "$path.${MetaFile.EXTENSION}", MetaFile.create("script"))
		changes.create(root, path, text(spec))
		changes.focus(path) { text -> Regex("^function .*\\n\\t", RegexOption.MULTILINE).find(text)?.let { it.range.last + 1 } ?: 0 }
		return changes
	}

	fun text(spec: LuaScriptSpec): String =
		"---@class ${spec.type} : ${spec.base}\nlocal M = {}\n\n" + spec.functions.joinToString("") { "function M:${luaName(it)}()\n\t\nend\n\n" } + "return M\n"

	fun luaName(function: String) = if (function == "end") "_end" else function

	fun typeName(file: String) = CppNames.pascal(file).let { if (it.endsWith("Script")) it else "${it}Script" }
}

internal class NewLuaScriptDialog(private val project: Project, private val setup: NewLuaScript.Setup) : FormDialog(project, "New Toast Lua Script") {
	val name = JBTextField()
	private val base = nodeField(project, setup.bases, "Node3D", false)
	private val folder = JBTextField(setup.folder)
	private val functions = FUNCTIONS.associateWith { JBCheckBox("${NewLuaScript.luaName(it)}()", it == "begin" || it == "tick") }

	val spec: LuaScriptSpec
		get() = name.text.trim().removeSuffix(".lua").let { file -> LuaScriptSpec(file, NewLuaScript.typeName(file), base.text.trim().substringAfterLast("::"), folder.text.trim(), FUNCTIONS.filter { functions.getValue(it).isSelected }) }

	override val form = panel {
		row("Name:") { cell(name).align(AlignX.FILL).focused() }
		row("Node type:") { cell(base).align(AlignX.FILL).applyToComponent { toolTipText = "What the script will be on, for completion" } }
		row("Folder:") { cell(folder).align(AlignX.FILL) }
		group("Functions") {
			for (row in functions.values.chunked(3)) row { for (box in row) cell(box).gap(RightGap.COLUMNS) }.layout(RowLayout.PARENT_GRID)
		}
	}

	init {
		start()
	}

	public override fun problem(): ValidationInfo? {
		val file = name.text.trim().removeSuffix(".lua")
		val type = NewLuaScript.typeName(file)
		return when {
			file.isEmpty() -> ValidationInfo("Enter a name", name)
			!Regex("[\\w-]+").matches(file) || !CppNames.isLuaName(type) -> ValidationInfo("Use letters, digits and _, and start with a letter", name)
			setup.bases.none { it.shortName == base.text.trim().substringAfterLast("::") } -> ValidationInfo("There's no node type with this name", base)
			!NewLuaScript.isFolder(project, folder.text.trim()) -> ValidationInfo("This isn't a folder for assets, like ${setup.folder}", folder)
			NewLuaScript.exists(project, folder.text.trim(), file) -> ValidationInfo("There's a $file.lua already", name)
			type in setup.types || setup.bases.any { it.shortName == type } -> ValidationInfo("Another type is called $type already", name)
			else -> null
		}
	}

	private companion object {
		val FUNCTIONS = listOf("init", "begin", "tick", "fixedTick", "earlyTick", "lateTick", "onEnable", "onDisable", "end")
	}
}

class NewLuaScriptAction : AnAction(), DumbAware {
	override fun getActionUpdateThread() = ActionUpdateThread.BGT

	override fun update(e: AnActionEvent) {
		val project = e.project
		e.presentation.isEnabledAndVisible = project != null && ToastProject.of(project).roots.isNotEmpty()
	}

	override fun actionPerformed(e: AnActionEvent) {
		val project = e.project ?: return
		val selected = e.getData(CommonDataKeys.VIRTUAL_FILE)
		Changes.compute(project, { NewLuaScript.setup(project, selected) }) { setup ->
			val dialog = NewLuaScriptDialog(project, setup ?: return@compute)
			if (dialog.showAndGet()) dialog.spec.let { spec -> Changes.compute(project, { NewLuaScript.create(project, spec) }) { it?.apply(project) } }
		}
	}
}
