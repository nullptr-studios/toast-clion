package es.nullptr.toast.project

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.SimpleModificationTracker
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent

@Service(Service.Level.PROJECT)
class ManifestTracker(project: Project) : SimpleModificationTracker(), Disposable {
	init {
		project.messageBus.connect(this).subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
			override fun after(events: List<VFileEvent>) {
				if (events.any { it.path.endsWith(".toast") || it.path.endsWith("/config/project.toml") }) incModificationCount()
			}
		})
	}

	override fun dispose() = Unit

	companion object {
		fun of(project: Project): ManifestTracker = project.service()
	}
}
