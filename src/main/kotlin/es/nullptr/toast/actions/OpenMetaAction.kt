package es.nullptr.toast.actions

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.DumbAwareAction
import es.nullptr.toast.assets.MetaFile
import es.nullptr.toast.project.ToastProject

class OpenMetaAction : DumbAwareAction() {
	override fun getActionUpdateThread() = ActionUpdateThread.BGT

	private fun meta(event: AnActionEvent) = event.getData(CommonDataKeys.VIRTUAL_FILE)?.takeIf { !it.isDirectory }?.let(MetaFile::of)

	override fun update(event: AnActionEvent) {
		val project = event.project
		event.presentation.isEnabledAndVisible = project != null && ToastProject.of(project).manifest != null && meta(event) != null
	}

	override fun actionPerformed(event: AnActionEvent) {
		OpenFileDescriptor(event.project ?: return, meta(event) ?: return).navigate(true)
	}
}
