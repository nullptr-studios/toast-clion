package es.nullptr.toast.cpp

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import es.nullptr.toast.lua.LuaScript
import es.nullptr.toast.project.ToastProject
import es.nullptr.toast.scenes.Scenes

class ScriptFile(val file: VirtualFile, val uri: String, val script: LuaScript) {
	override fun toString() = uri
}

object Scripts {
	fun all(project: Project): List<ScriptFile> {
		val toast = ToastProject.of(project)
		val found = ArrayList<ScriptFile>()
		for (root in toast.roots) VfsUtilCore.iterateChildrenRecursively(root.dir, null) { file ->
			ProgressManager.checkCanceled()
			if (!file.isDirectory && file.extension == "lua") toast.uriOf(file)?.let { found += ScriptFile(file, it, LuaScript.parse(currentText(file))) }
			true
		}
		return found.sortedBy { it.uri }
	}

	fun of(project: Project, type: String): List<ScriptFile> {
		val short = type.substringAfterLast("::")
		return all(project).sortedByDescending { script -> script.script.type?.base == short || type in types(project, script.file) }
	}

	fun types(project: Project, script: VirtualFile): Set<String> =
		if (DumbService.isDumb(project)) emptySet() else Scenes(project).nodesWithScript(script).map { it.typeName }.toSet()

	fun target(script: LuaScript, type: String): String? {
		if (script.type?.base == type.substringAfterLast("::")) return "self"
		return script.vars.firstOrNull { it.value.substring(script.code.toString()).let { value -> value == type.replace("::", ".") || value == type.substringAfterLast("::") } }?.let { "self.${it.name}" }
	}
}
