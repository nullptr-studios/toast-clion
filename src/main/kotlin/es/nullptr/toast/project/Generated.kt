package es.nullptr.toast.project

import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile

internal fun isGenerated(project: Project, file: VirtualFile): Boolean {
	if (file.name.endsWith(".d.lua")) return true
	val toast = ToastProject.of(project)
	val path = "/" + (toast.dir?.let { VfsUtilCore.getRelativePath(file, it) } ?: return false)
	if ("/.toast/" in path || "/build/" in path) return true
	val code = if (toast.isGame) "/lib/" else "/"
	return listOf("include/", "generated/", "out/").any { path.startsWith(code + it) }
}
