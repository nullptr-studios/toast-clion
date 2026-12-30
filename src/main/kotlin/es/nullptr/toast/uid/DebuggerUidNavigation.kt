package es.nullptr.toast.uid

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.pom.Navigatable
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.xdebugger.impl.ui.tree.XDebuggerTree
import com.intellij.xdebugger.impl.ui.tree.nodes.XValueNodeImpl
import es.nullptr.toast.project.ToastProject

class GoToUidAction : DumbAwareAction() {
	override fun getActionUpdateThread() = ActionUpdateThread.EDT

	private fun value(event: AnActionEvent) = (XDebuggerTree.getTree(event.dataContext)?.selectionPath?.lastPathComponent as? XValueNodeImpl)?.rawValue

	override fun update(event: AnActionEvent) {
		val value = value(event)
		event.presentation.isEnabledAndVisible = value != null && MAYBE.containsMatchIn(value)
	}

	override fun actionPerformed(event: AnActionEvent) {
		val project = event.project ?: return
		val value = value(event) ?: return
		ReadAction.nonBlocking<Navigatable?> {
			if (ToastProject.of(project).manifest == null) null else UidNavigation.inText(project, value).firstOrNull() as? Navigatable
		}.inSmartMode(project).expireWith(ToastProject.of(project)).finishOnUiThread(ModalityState.defaultModalityState()) { it?.navigate(true) }
			.submit(AppExecutorUtil.getAppExecutorService())
	}

	private companion object {
		val MAYBE = Regex("://|(?<![\\w-])[\\w-]{11}(?![\\w-])")
	}
}
