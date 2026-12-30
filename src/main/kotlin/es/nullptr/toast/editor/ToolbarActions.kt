package es.nullptr.toast.editor

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.Separator
import com.intellij.openapi.actionSystem.Toggleable
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindowManager
import es.nullptr.toast.ToastIcons
import es.nullptr.toast.ToastScope
import es.nullptr.toast.cpp.CppProject
import es.nullptr.toast.debug.DebugSetup
import es.nullptr.toast.hierarchy.HierarchyToolWindow
import es.nullptr.toast.logs.LogToolWindow
import es.nullptr.toast.project.ToastProject
import es.nullptr.toast.run.ReloadExtensionsAction
import kotlinx.coroutines.launch
import javax.swing.Icon

internal const val CLOSED = "Open the game in the Toast editor to use this"

abstract class EditorAction : DumbAwareAction() {
	override fun getActionUpdateThread() = ActionUpdateThread.BGT

	override fun update(e: AnActionEvent) {
		val project = e.project
		e.presentation.isEnabledAndVisible = project != null && ToastProject.of(project).manifest != null
		if (project == null || !e.presentation.isVisible) return
		val state = EditorConnection.of(project).state
		e.presentation.description = if (state == null) CLOSED else templatePresentation.description
		update(e, project, state)
	}

	protected open fun update(e: AnActionEvent, project: Project, state: EditorState?) {
		e.presentation.isEnabled = state != null && isEnabled(state)
	}

	protected open fun isEnabled(state: EditorState) = true

	override fun actionPerformed(e: AnActionEvent) {
		EditorConnection.of(e.project ?: return).let { perform(it, it.state ?: return) }
	}

	protected open fun perform(editor: EditorConnection, state: EditorState) = Unit
}

class PlayAction : EditorAction() {
	override fun isEnabled(state: EditorState) = state.canPlay && !state.isPlaying
	override fun perform(editor: EditorConnection, state: EditorState) = editor.run("play", mapOf("mode" to "play"))
}

class SimulateAction : EditorAction() {
	override fun isEnabled(state: EditorState) = state.canPlay && !state.isPlaying
	override fun perform(editor: EditorConnection, state: EditorState) = editor.run("play", mapOf("mode" to "simulate"))
}

class PauseAction : EditorAction(), Toggleable {
	override fun isEnabled(state: EditorState) = state.isPlaying

	override fun update(e: AnActionEvent, project: Project, state: EditorState?) {
		super.update(e, project, state)
		e.presentation.isVisible = state?.isPlaying == true
		Toggleable.setSelected(e.presentation, state?.paused == true)
	}

	override fun perform(editor: EditorConnection, state: EditorState) = editor.run("pause", mapOf("paused" to !state.paused))
}

class StopAction : EditorAction() {
	override fun isEnabled(state: EditorState) = state.isPlaying
	override fun perform(editor: EditorConnection, state: EditorState) = editor.run("stop")
}

class ConnectionMenu : DefaultActionGroup(), DumbAware {
	override fun getActionUpdateThread() = ActionUpdateThread.BGT

	override fun update(e: AnActionEvent) {
		val project = e.project
		e.presentation.isEnabledAndVisible = project != null && ToastProject.of(project).manifest != null
		if (project == null || !e.presentation.isVisible) return
		val isConnected = EditorConnection.of(project).state != null
		e.presentation.icon = if (isConnected) ToastIcons.ToastOn else ToastIcons.ToastOff
		e.presentation.text = if (isConnected) "Toast Engine: Connected to the Editor" else "Toast Engine: No Editor"
	}

	override fun getChildren(e: AnActionEvent?): Array<AnAction> {
		val project = e?.project ?: return emptyArray()
		val state = EditorConnection.of(project).state
		val status = if (state == null) "Open the Game in the Toast Editor to Connect" else "Connected to the Toast Editor"
		return arrayOf(Separator.create(status), Attach(), LoadCpp(), ActionManager.getInstance().getAction(ReloadExtensionsAction.ID), Separator.create(), Show("Hierarchy", HierarchyToolWindow.ID, ToastIcons.Hierarchy), Show("Kenzo", LogToolWindow.ID, ToastIcons.Kenzo))
	}

	private class Attach : DumbAwareAction("Attach Debugger", "Debug the editor or the game that runs", AllIcons.Debugger.AttachToProcess) {
		override fun getActionUpdateThread() = ActionUpdateThread.BGT
		override fun update(e: AnActionEvent) {
			e.presentation.isEnabled = e.project?.let { !DebugSetup.isAttached(it) } == true
		}

		override fun actionPerformed(e: AnActionEvent) {
			val project = e.project ?: return
			ToastScope.of(project).launch { DebugSetup.attach(project) }
		}
	}

	private class LoadCpp : DumbAwareAction("Load C++ Code", "Tell CLion how xmake builds the C++ code", AllIcons.Actions.Refresh) {
		override fun getActionUpdateThread() = ActionUpdateThread.BGT
		override fun update(e: AnActionEvent) {
			e.presentation.isEnabledAndVisible = e.project?.let { CppProject.folder(it) } != null
		}

		override fun actionPerformed(e: AnActionEvent) {
			val project = e.project ?: return
			ToastScope.of(project).launch { CppProject.load(project) }
		}
	}

	private class Show(name: String, private val id: String, icon: Icon) : DumbAwareAction(name, null, icon) {
		override fun actionPerformed(e: AnActionEvent) {
			ToolWindowManager.getInstance(e.project ?: return).getToolWindow(id)?.activate(null)
		}
	}
}
