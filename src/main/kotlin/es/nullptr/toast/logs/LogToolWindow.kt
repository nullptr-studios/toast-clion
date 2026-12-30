package es.nullptr.toast.logs

import com.intellij.execution.runners.ExecutionUtil
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.Key
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.openapi.wm.ex.ToolWindowEx
import com.intellij.icons.AllIcons
import com.intellij.ui.content.Content
import com.intellij.ui.content.ContentFactory
import com.intellij.ui.content.ContentManagerEvent
import com.intellij.ui.content.ContentManagerListener
import es.nullptr.toast.ToastIcons
import es.nullptr.toast.ToastScope
import es.nullptr.toast.project.ToastProject

class LogToolWindow : ToolWindowFactory, DumbAware {
	override suspend fun isApplicableAsync(project: Project) = ReadAction.nonBlocking<Boolean> { ToastProject.of(project).manifest != null }.executeSynchronously()

	override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
		add(project, toolWindow, LogSource.Server()).isCloseable = false
		(toolWindow as? ToolWindowEx)?.setTabActions(NewTab())
		toolWindow.setAdditionalGearActions(DefaultActionGroup(menu()))
	}

	private class NewTab : DumbAwareAction("Open Logs", "Connect to another computer or open a session", AllIcons.General.Add) {
		override fun getActionUpdateThread() = ActionUpdateThread.EDT
		override fun actionPerformed(e: AnActionEvent) {
			val popup = JBPopupFactory.getInstance().createActionGroupPopup(null, menu(), e.dataContext, JBPopupFactory.ActionSelectionAid.SPEEDSEARCH, true)
			val button = e.inputEvent?.component
			if (button != null) popup.showUnderneathOf(button) else popup.showInBestPositionFor(e.dataContext)
		}
	}

	companion object {
		const val ID = "Kenzo"
		private val SOURCE = Key.create<LogSource>("es.nullptr.toast.kenzo.source")

		private fun menu() = ActionManager.getInstance().getAction("es.nullptr.toast.Kenzo.Open") as DefaultActionGroup

		fun open(project: Project, source: LogSource) {
			val window = ToolWindowManager.getInstance(project).getToolWindow(ID) ?: return
			window.activate { show(project, window, source) }
		}

		fun show(project: Project, window: ToolWindow, source: LogSource): Content {
			val content = window.contentManager.contents.find { isSame(it.getUserData(SOURCE), source) } ?: add(project, window, source)
			window.contentManager.setSelectedContent(content, true)
			return content
		}

		private fun isSame(one: LogSource?, other: LogSource) = when (other) {
			is LogSource.Server -> one is LogSource.Server && one.server == other.server
			is LogSource.Saved -> one is LogSource.Saved && one.file == other.file
		}

		private fun add(project: Project, window: ToolWindow, source: LogSource): Content {
			val panel = LogPanel(project, source)
			val content = ContentFactory.getInstance().createContent(panel, plain(source.name), false)
			content.putUserData(SOURCE, source)
			content.description = if (source is LogSource.Saved) source.file.toString() else null
			content.setDisposer(panel)
			content.preferredFocusableComponent = panel.table
			window.contentManager.addContent(content)
			var wasLive = false
			panel.listeners += {
				val isLive = panel.state == LogPanel.State.CONNECTED
				if (isLive != wasLive && !window.isDisposed) {
					wasLive = isLive
					updateIcon(window)
				}
			}
			window.contentManager.addContentManagerListener(object : ContentManagerListener {
				override fun contentRemoved(event: ContentManagerEvent) {
					if (event.content !== content) return
					window.contentManager.removeContentManagerListener(this)
					if (wasLive && !window.isDisposed) updateIcon(window)
				}
			})
			panel.start(ToastScope.of(project))
			return content
		}

		private fun updateIcon(window: ToolWindow) {
			val isAnyLive = window.contentManager.contents.any { (it.component as? LogPanel)?.state == LogPanel.State.CONNECTED }
			window.setIcon(if (isAnyLive) ExecutionUtil.getLiveIndicator(ToastIcons.Kenzo) else ToastIcons.Kenzo)
		}
	}
}
