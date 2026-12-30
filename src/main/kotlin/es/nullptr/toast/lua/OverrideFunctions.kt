package es.nullptr.toast.lua

import com.intellij.codeInsight.hint.HintManager
import com.intellij.codeInsight.intention.IntentionAction
import com.intellij.codeInsight.intention.preview.IntentionPreviewInfo
import com.intellij.icons.AllIcons
import com.intellij.lang.LanguageCodeInsightActionHandler
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.psi.PsiFile
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.SimpleTextAttributes
import javax.swing.JList
import javax.swing.ListSelectionModel

object OverrideFunctions {
	const val TITLE = "Override Lifecycle Functions"

	fun choose(project: Project, editor: Editor) {
		val missing = Lifecycle.missing(LuaScript.parse(editor.document.immutableCharSequence))
		if (missing.isEmpty()) return HintManager.getInstance().showInformationHint(editor, "This script has every lifecycle function")
		JBPopupFactory.getInstance().createPopupChooserBuilder(missing)
			.setTitle(TITLE)
			.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION)
			.setSelectedValue(missing.firstOrNull { it.name == "begin" } ?: missing.first(), true)
			.setRenderer(Renderer())
			.setNamerForFiltering { it.name }
			.setVisibleRowCount(Lifecycle.CALLBACKS.size)
			.setAdText("Select more with Shift or Ctrl")
			.setItemsChosenCallback { add(project, editor, it) }
			.createPopup().showInBestPositionFor(editor)
	}

	fun add(project: Project, editor: Editor, chosen: Collection<Callback>) {
		if (chosen.isEmpty() || editor.isDisposed || !FileDocumentManager.getInstance().requestWriting(editor.document, project)) return
		WriteCommandAction.writeCommandAction(project).withName(TITLE).run<RuntimeException> {
			val functions = Lifecycle.CALLBACKS.filter { it in chosen }.map { NewFunction(it.name) }
			Edit.apply(editor.document, listOf(NewFunction.insert(LuaScript.parse(editor.document.immutableCharSequence), functions)))?.let { TextFix.goTo(editor, it) }
		}
	}

	private class Renderer : ColoredListCellRenderer<Callback>() {
		override fun customizeCellRenderer(list: JList<out Callback>, value: Callback, index: Int, selected: Boolean, hasFocus: Boolean) {
			icon = AllIcons.Nodes.Function
			append(value.name)
			append("  ${value.runs}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
		}
	}
}

class OverrideFunctionsHandler : LanguageCodeInsightActionHandler {
	override fun isValidFor(editor: Editor, file: PsiFile) = !editor.isViewer && isScript(file.project, file.originalFile.virtualFile)
	override fun startInWriteAction() = false
	override fun invoke(project: Project, editor: Editor, file: PsiFile) = OverrideFunctions.choose(project, editor)
}

class OverrideFunctionsAction : DumbAwareAction() {
	override fun getActionUpdateThread() = ActionUpdateThread.BGT

	override fun update(e: AnActionEvent) {
		val project = e.project
		e.presentation.isEnabledAndVisible = project != null && e.getData(CommonDataKeys.EDITOR)?.isViewer == false && isScript(project, e.getData(CommonDataKeys.VIRTUAL_FILE))
	}

	override fun actionPerformed(e: AnActionEvent) {
		OverrideFunctions.choose(e.project ?: return, e.getData(CommonDataKeys.EDITOR) ?: return)
	}
}

class OverrideFunctionsIntention : IntentionAction, DumbAware {
	override fun getText() = OverrideFunctions.TITLE
	override fun getFamilyName() = text
	override fun startInWriteAction() = false
	override fun generatePreview(project: Project, editor: Editor, file: PsiFile): IntentionPreviewInfo = IntentionPreviewInfo.Html("Adds functions that the engine calls, like <code>begin</code> and <code>tick</code>.")

	override fun isAvailable(project: Project, editor: Editor?, file: PsiFile?): Boolean {
		if (editor == null || !isScript(project, file?.originalFile?.virtualFile)) return false
		val script = LuaScript.parse(editor.document.immutableCharSequence)
		val offset = editor.caretModel.offset
		val around = script.functionAt(offset)
		return (around == null || offset <= around.range.endOffset) && Lifecycle.missing(script).isNotEmpty()
	}

	override fun invoke(project: Project, editor: Editor, file: PsiFile) = OverrideFunctions.choose(project, editor)
}
