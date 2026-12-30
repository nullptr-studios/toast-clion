package es.nullptr.toast.run

import com.intellij.execution.ExecutionException
import com.intellij.icons.AllIcons
import com.intellij.ide.ActivityTracker
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.ide.progress.TaskCancellation
import com.intellij.platform.ide.progress.withBackgroundProgress
import es.nullptr.toast.editor.EditorConnection
import es.nullptr.toast.notify
import es.nullptr.toast.project.ToastProject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.Path

@Service(Service.Level.PROJECT)
class ExtensionBuilds(private val project: Project, private val scope: CoroutineScope) {
	private var job: Job? = null

	val isBuilding: Boolean @Synchronized get() = job?.isActive == true

	fun reload() = start {
		if (EditorConnection.of(project).state != null) inEditor() else {
			val (folder, name) = readAction { ToastProject.of(project).let { folder(it) to it.info?.name.orEmpty() } }
			here("Build Extensions", folder) { xmake, report -> if (xmake.configure(report::line) == 0 && xmake.build(null, report::line) == 0) null else "$name failed to build" }
		}
	}

	fun test(folder: VirtualFile, target: String) = start {
		here("Run $target", folder) { xmake, report ->
			if (xmake.configure(report::line) != 0 || xmake.build(target, report::line) != 0) "$target failed to build"
			else xmake.start(target, report::line).let { exit -> if (exit == 0) null else "$target failed with exit code $exit" }
		}
	}

	private fun folder(toast: ToastProject): VirtualFile? = (if (toast.isGame) toast.lib else toast.dir)?.takeIf { it.findChild("xmake.lua") != null }

	@Synchronized
	private fun start(work: suspend () -> Unit) {
		if (isBuilding) return notify(project, "A build is running already", "Wait for it to end, or stop it in the Build window.", NotificationType.INFORMATION)
		job = scope.launch {
			withContext(Dispatchers.EDT) { FileDocumentManager.getInstance().saveAllDocuments() }
			try {
				work()
			} finally {
				refreshCode()
			}
		}.also { it.invokeOnCompletion { ActivityTracker.getInstance().inc() } }
	}

	private suspend fun refreshCode() = withContext(NonCancellable) {
		readAction { ToastProject.of(project).lib }?.let { VfsUtil.markDirtyAndRefresh(true, true, true, it) }
	}

	private suspend fun inEditor() {
		val client = EditorConnection.of(project).client
		val report = BuildReport.start(project, TITLE, project.basePath.orEmpty())
		client.onBuild = report::message
		try {
			withBackgroundProgress(project, "Building and reloading extensions in the Toast editor", TaskCancellation.cancellable().withButtonText("Stop Waiting")) { client.request("extensions.reload", timeoutMs = null) }
			client.onBuild = null
			report.finish()
		} catch (e: IOException) {
			client.onBuild = null
			report.fail(e.message.orEmpty())
		} catch (e: CancellationException) {
			client.onBuild = null
			report.cancel()
			throw e
		}
	}

	private suspend fun here(title: String, folder: VirtualFile?, work: suspend (Xmake, BuildReport.Step) -> String?) {
		val path = folder?.let { it.fileSystem.getNioPath(it) }
		val report = BuildReport.start(project, title, path?.toString().orEmpty(), Stop())
		val step = report.step(path?.let(::nameOf) ?: title, listOfNotNull(path))
		val failure = try {
			val (program, sdk) = withContext(Dispatchers.IO) { Xmake.find() to Xmake.sdk(project) }
			when {
				path == null -> "This project has no C++ to build"
				program == null -> Xmake.NO_XMAKE
				sdk == null -> Xmake.NO_SDK
				else -> withBackgroundProgress(project, title, TaskCancellation.cancellable()) { work(Xmake(program, sdk, path), step) }
			}
		} catch (e: ExecutionException) {
			"xmake couldn't be started: ${e.message}"
		} catch (e: CancellationException) {
			step.cancel()
			report.cancel()
			throw e
		}
		if (failure == null) {
			step.finish()
			report.finish()
		} else {
			step.fail(failure)
			report.stop(failure)
		}
	}

	private fun nameOf(path: Path) = path.fileName.toString().let { if (it == "lib") path.parent?.fileName?.toString() ?: it else it }

	private inner class Stop : DumbAwareAction("Stop", "Stop the build", AllIcons.Actions.Suspend) {
		private val mine = synchronized(this@ExtensionBuilds) { job }

		override fun getActionUpdateThread() = ActionUpdateThread.BGT

		override fun update(e: AnActionEvent) {
			e.presentation.isEnabled = mine?.isActive == true
		}

		override fun actionPerformed(e: AnActionEvent) {
			mine?.cancel()
		}
	}

	companion object {
		const val TITLE = "Build and Reload Extensions"
		fun of(project: Project): ExtensionBuilds = project.service()
	}
}

class ReloadExtensionsAction : DumbAwareAction() {
	override fun getActionUpdateThread() = ActionUpdateThread.BGT

	override fun update(e: AnActionEvent) {
		val project = e.project
		e.presentation.isEnabledAndVisible = project != null && ToastProject.of(project).manifest != null
		if (project == null || !e.presentation.isVisible) return
		e.presentation.isEnabled = !ExtensionBuilds.of(project).isBuilding
		e.presentation.description = if (EditorConnection.of(project).state != null) templatePresentation.description else "Build with xmake. Without the Toast editor there's nothing to reload"
	}

	override fun actionPerformed(e: AnActionEvent) {
		ExtensionBuilds.of(e.project ?: return).reload()
	}

	companion object {
		const val ID = "es.nullptr.toast.ReloadExtensions"
	}
}
