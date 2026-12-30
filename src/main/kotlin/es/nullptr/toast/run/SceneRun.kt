package es.nullptr.toast.run

import com.intellij.execution.lineMarker.RunLineMarkerContributor
import com.intellij.icons.AllIcons
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.readAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.ide.progress.TaskCancellation
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.psi.PsiElement
import com.intellij.psi.util.elementType
import es.nullptr.toast.ToastScope
import es.nullptr.toast.assets.MetaFile
import es.nullptr.toast.editor.CLOSED
import es.nullptr.toast.editor.EditorConnection
import es.nullptr.toast.notify
import es.nullptr.toast.project.ToastProject
import es.nullptr.toast.tnode.TnodeFile
import es.nullptr.toast.tnode.TnodeFileType
import es.nullptr.toast.tnode.TnodeNode
import es.nullptr.toast.tnode.TnodeTokens
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

class SceneRunMarker : RunLineMarkerContributor(), DumbAware {
	override fun getInfo(element: PsiElement): Info? {
		if (element.elementType != TnodeTokens.NODE_NAME) return null
		val node = element.parent?.parent as? TnodeNode ?: return null
		val file = node.parent as? TnodeFile ?: return null
		if (file.nodes.firstOrNull() != node || node.parentUid != null || ToastProject.of(file.project).manifest == null) return null
		val actions = listOf(PlaySceneAction.ID, SimulateSceneAction.ID).map { ActionManager.getInstance().getAction(it) }.toTypedArray()
		return Info(AllIcons.RunConfigurations.TestState.Run, actions) { "Play ${node.name}" }
	}
}

abstract class SceneAction(private val mode: String) : DumbAwareAction() {
	override fun getActionUpdateThread() = ActionUpdateThread.BGT

	private fun scene(e: AnActionEvent): VirtualFile? = e.getData(CommonDataKeys.VIRTUAL_FILE)?.takeIf { !it.isDirectory && it.fileType == TnodeFileType }

	override fun update(e: AnActionEvent) {
		val project = e.project
		e.presentation.isEnabledAndVisible = project != null && scene(e) != null && ToastProject.of(project).manifest != null
		if (project != null && e.presentation.isVisible) e.presentation.isEnabled = EditorConnection.of(project).state?.isPlaying != true
	}

	override fun actionPerformed(e: AnActionEvent) {
		val project = e.project ?: return
		val scene = scene(e) ?: return
		ToastScope.of(project).launch { play(project, scene) }
	}

	private suspend fun play(project: Project, scene: VirtualFile) {
		fun tell(why: String) = notify(project, "Can't play ${scene.nameWithoutExtension}", why, NotificationType.WARNING)
		val editor = EditorConnection.of(project)
		if (editor.state == null) return tell(CLOSED)
		val hadChanges = withContext(Dispatchers.EDT) {
			val documents = FileDocumentManager.getInstance()
			documents.unsavedDocuments.isNotEmpty().also { documents.saveAllDocuments() }
		}
		val uid = readAction { if (scene.isValid) MetaFile.of(scene)?.let(MetaFile::read)?.uid else null } ?: return tell("It has no .meta file with a uid yet. The Toast editor makes one when it sees the scene")
		try {
			withBackgroundProgress(project, "Starting ${scene.nameWithoutExtension} in the Toast editor", TaskCancellation.cancellable().withButtonText("Stop Waiting")) {
				if (hadChanges) delay(HOT_RELOAD_MS)
				editor.client.request("scene.play", mapOf("scene" to uid, "mode" to mode), timeoutMs = null)
			}
		} catch (e: IOException) {
			if (e.message != CANCELED) tell(e.message.orEmpty())
		}
	}

	private companion object {
		const val HOT_RELOAD_MS = 1500L

		const val CANCELED = "Canceled"
	}
}

class PlaySceneAction : SceneAction("play") {
	companion object {
		const val ID = "es.nullptr.toast.PlayScene"
	}
}

class SimulateSceneAction : SceneAction("simulate") {
	companion object {
		const val ID = "es.nullptr.toast.SimulateScene"
	}
}
