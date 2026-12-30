package es.nullptr.toast.project

import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.impl.DirectoryIndexExcludePolicy
import com.intellij.openapi.vfs.VfsUtilCore

class Autosaves(private val project: Project) : DirectoryIndexExcludePolicy {
	override fun getExcludeUrlsForProject(): Array<String> {
		val folder = project.basePath ?: return emptyArray()
		return arrayOf(VfsUtilCore.pathToUrl("$folder/.toast/cache/autosaves"), VfsUtilCore.pathToUrl("$folder/.toast/autosaves"))
	}
}
