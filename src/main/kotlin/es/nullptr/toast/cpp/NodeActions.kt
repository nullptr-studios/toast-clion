package es.nullptr.toast.cpp

import com.intellij.codeInsight.hint.HintManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import es.nullptr.toast.project.ToastProject

abstract class NodeAction(private val extensions: Collection<String>) : AnAction(), DumbAware {
	class Place(val project: Project, val editor: Editor, val file: VirtualFile, val offset: Int) {
		fun say(text: String) = HintManager.getInstance().showErrorHint(editor, text)

		fun <T> compute(work: () -> T, then: (T) -> Unit) = Changes.compute(project, work) { if (!editor.isDisposed) then(it) }

		fun change(work: () -> Changes?) = Changes.compute(project, work) { it?.apply(project) }
	}

	override fun getActionUpdateThread() = ActionUpdateThread.BGT

	override fun update(e: AnActionEvent) {
		val project = e.project
		val file = e.getData(CommonDataKeys.VIRTUAL_FILE)
		e.presentation.isEnabledAndVisible = project != null && file != null && e.getData(CommonDataKeys.EDITOR) != null && file.extension?.lowercase() in extensions && ToastProject.of(project).manifest != null && isFor(project, file)
	}

	protected open fun isFor(project: Project, file: VirtualFile) = file.extension?.lowercase() == "lua" || NodeClasses.isOwn(project, file)

	override fun actionPerformed(e: AnActionEvent) {
		val editor = e.getData(CommonDataKeys.EDITOR) ?: return
		start(Place(e.project ?: return, editor, e.getData(CommonDataKeys.VIRTUAL_FILE) ?: return, editor.caretModel.offset))
	}

	protected abstract fun start(place: Place)

	companion object {
		val CPP = NodeClasses.HEADERS + NodeClasses.SOURCES
	}
}
