package es.nullptr.toast.editor

import com.intellij.ide.ActivityTracker
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import es.nullptr.toast.debug.DebugSetup
import com.intellij.openapi.vfs.VfsUtil
import es.nullptr.toast.notify
import es.nullptr.toast.project.ToastProject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.IOException
import java.nio.file.InvalidPathException
import java.nio.file.Path

@Service(Service.Level.PROJECT)
class EditorConnection(private val project: Project, private val scope: CoroutineScope) {
	val client = EditorClient(scope, ::game) { why -> notify(project, "The Toast editor refused the connection", why, NotificationType.ERROR) }

	val state: EditorState? get() = client.state.value

	private var changes: Job? = null

	init {
		client.start()
		scope.launch {
			client.state.collect { ActivityTracker.getInstance().inc() }
		}
	}

	private suspend fun game(): Path? {
		if (readAction { ToastProject.of(project).manifest } == null) return null
		return try {
			DebugSetup.game(project)?.let(Path::of)
		} catch (_: InvalidPathException) {
			null
		}
	}

	fun run(method: String, params: Map<String, Any> = emptyMap()) {
		scope.launch {
			try {
				client.request(method, params)
			} catch (e: IOException) {
				notify(project, "The Toast editor couldn't do it", e.message.orEmpty(), NotificationType.WARNING)
			}
		}
	}

	@Synchronized
	fun assetsChanged() {
		if (state == null) return
		changes?.cancel()
		changes = scope.launch {
			delay(300)
			try {
				client.request("assets.changed")
				val roots = readAction { ToastProject.of(project).roots.map { it.dir } }
				if (roots.isNotEmpty()) VfsUtil.markDirtyAndRefresh(true, true, true, *roots.toTypedArray())
			} catch (_: IOException) {
			}
		}
	}

	companion object {
		fun of(project: Project): EditorConnection = project.service()
	}
}
