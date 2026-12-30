package es.nullptr.toast.cpp

import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileContentChangeEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import es.nullptr.toast.ToastScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.seconds

class CppSync(private val project: Project) : BulkFileListener {
	private var next: Job? = null

	override fun after(events: List<VFileEvent>) {
		val folder = if (events.any { matters(it.path, it is VFileContentChangeEvent) }) CppProject.folder(project)?.path ?: return else return
		if (events.none { it.path.startsWith("$folder/") && matters(it.path.removePrefix(folder), it is VFileContentChangeEvent) }) return
		next?.cancel()
		next = ToastScope.of(project).launch {
			delay(2.seconds)
			CppProject.refresh(project)
		}
	}

	companion object {
		private val SOURCES = setOf("cpp", "cc", "cxx", "c", "mm")

		internal fun matters(path: String, isContent: Boolean): Boolean {
			if (path.startsWith("/build/") || path.startsWith("/.xmake/")) return false
			return path.endsWith("/xmake.lua") || !isContent && path.substringAfterLast('.', "").lowercase() in SOURCES
		}
	}
}
