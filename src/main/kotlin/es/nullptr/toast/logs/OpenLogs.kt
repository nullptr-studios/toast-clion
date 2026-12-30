package es.nullptr.toast.logs

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.Separator
import com.intellij.openapi.application.EDT
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.NlsSafe
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.dsl.listCellRenderer.listCellRenderer
import com.intellij.util.text.DateFormatUtil
import com.intellij.util.ui.JBUI
import es.nullptr.toast.ToastScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

abstract class OpenLogs : DumbAwareAction() {
	override fun getActionUpdateThread() = ActionUpdateThread.BGT
	override fun update(e: AnActionEvent) {
		e.presentation.isEnabled = e.project != null
	}

	override fun actionPerformed(e: AnActionEvent) {
		open(e.project ?: return)
	}
	protected abstract fun open(project: Project)
}

class ConnectAction : OpenLogs() {
	override fun open(project: Project) {
		val dialog = ConnectDialog(project)
		if (dialog.showAndGet()) LogToolWindow.open(project, LogSource.Server(dialog.server ?: return))
	}
}

class OpenLogFile : OpenLogs() {
	override fun open(project: Project) {
		ToastScope.of(project).launch(Dispatchers.IO) {
			val folder = Sessions.folder()?.let { LocalFileSystem.getInstance().findFileByNioFile(it) }
			withContext(Dispatchers.EDT) {
				FileChooser.chooseFile(FileChooserDescriptorFactory.createSingleFileDescriptor("csv").withTitle("Open Log File"), project, folder) { LogToolWindow.open(project, LogSource.Saved(it.toNioPath())) }
			}
		}
	}
}

class RemoteAction : OpenLogs() {
	override fun open(project: Project) = RemoteDialog(project).show()
}

private val Session.title: @NlsSafe String get() = StringUtil.capitalize(DateFormatUtil.formatPrettyDateTime(start))
private val Session.info: @NlsSafe String get() = listOfNotNull(length(duration), StringUtil.formatFileSize(size), "crashed".takeIf { isCrashed }).joinToString(", ")
private fun Session.source() = LogSource.Saved(file, title)

fun length(millis: Long): String {
	val seconds = millis / 1000
	return when {
		seconds < 60 -> "$seconds s"
		seconds < 3600 -> "${seconds / 60} m ${seconds % 60} s"
		else -> "${seconds / 3600} h ${seconds % 3600 / 60} m"
	}
}

class RecentSessions : ActionGroup(), DumbAware {
	override fun getActionUpdateThread() = ActionUpdateThread.BGT

	override fun getChildren(e: AnActionEvent?): Array<AnAction> {
		if (e?.project == null) return emptyArray()
		val sessions = Sessions.all(limit = 5).ifEmpty { return emptyArray() }
		return arrayOf(Separator.create("Recent Sessions"), *sessions.map(::Open).toTypedArray())
	}

	private class Open(private val session: Session) : DumbAwareAction() {
		init {
			templatePresentation.setText("${session.title}  (${session.info})", false)
			templatePresentation.icon = if (session.isCrashed) AllIcons.General.Error else AllIcons.FileTypes.Text
		}

		override fun actionPerformed(e: AnActionEvent) {
			LogToolWindow.open(e.project ?: return, session.source())
		}
	}
}

class AllSessions : OpenLogs() {
	override fun open(project: Project) {
		ToastScope.of(project).launch(Dispatchers.IO) {
			val sessions = Sessions.all()
			withContext(Dispatchers.EDT) {
				val factory = JBPopupFactory.getInstance()
				if (sessions.isEmpty()) return@withContext factory.createMessage("No sessions were saved on this computer").showCenteredInCurrentWindow(project)
				factory.createPopupChooserBuilder(sessions).setTitle("Sessions").setNamerForFiltering { "${it.title} ${it.file.fileName}" }.setRenderer(listCellRenderer {
					icon(if (value.isCrashed) AllIcons.General.Error else AllIcons.FileTypes.Text)
					text(value.title)
					text(value.info) { foreground = greyForeground }
				}).setMinSize(JBUI.size(360, 0)).setItemChosenCallback { LogToolWindow.open(project, it.source()) }.createPopup().showCenteredInCurrentWindow(project)
			}
		}
	}
}
