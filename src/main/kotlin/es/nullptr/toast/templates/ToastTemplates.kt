package es.nullptr.toast.templates

import com.intellij.codeInsight.template.TemplateActionContext
import com.intellij.codeInsight.template.TemplateContextType
import com.intellij.codeInsight.template.TemplateManager
import com.intellij.codeInsight.template.impl.TemplateContextTypes
import com.intellij.codeInsight.template.impl.TemplateImpl
import com.intellij.codeInsight.template.impl.TemplateSettings
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.ui.popup.PopupStep
import com.intellij.openapi.ui.popup.util.BaseListPopupStep
import com.intellij.psi.PsiFile
import es.nullptr.toast.code.withoutComments
import es.nullptr.toast.messages.MessageScanner
import es.nullptr.toast.project.ToastProject

abstract class ToastTemplateContext(name: String, private val isLua: Boolean) : TemplateContextType(name) {
	fun isFor(file: PsiFile): Boolean {
		val extension = (file.originalFile.virtualFile?.name ?: file.name).substringAfterLast('.', "").lowercase()
		return (if (isLua) extension == "lua" else extension in MessageScanner.CPP_FILES) && ToastProject.of(file.project).manifest != null
	}

	override fun isInContext(context: TemplateActionContext): Boolean {
		if (context.isSurrounding || !isFor(context.file)) return false
		val text = context.file.viewProvider.contents
		val before = context.startOffset - 1
		return before !in text.indices || withoutComments(text, isLua)[before] == text[before]
	}
}

class ToastLuaContext : ToastTemplateContext("Toast Engine Lua", true)
class ToastCppContext : ToastTemplateContext("Toast Engine C++", false)

class InsertTemplateAction : DumbAwareAction() {
	override fun getActionUpdateThread() = ActionUpdateThread.BGT

	private fun context(file: PsiFile): ToastTemplateContext? = TemplateContextTypes.getAllContextTypes().filterIsInstance<ToastTemplateContext>().firstOrNull { it.isFor(file) }

	override fun update(e: AnActionEvent) {
		val file = e.getData(CommonDataKeys.PSI_FILE)
		e.presentation.isEnabledAndVisible = file != null && e.getData(CommonDataKeys.EDITOR)?.isViewer == false && context(file) != null
	}

	override fun actionPerformed(e: AnActionEvent) {
		val file = e.getData(CommonDataKeys.PSI_FILE) ?: return
		val editor = e.getData(CommonDataKeys.EDITOR) ?: return
		val popup = JBPopupFactory.getInstance().createListPopup(object : BaseListPopupStep<TemplateImpl>("Toast Engine Template", templates(file)) {
			override fun getTextFor(value: TemplateImpl) = "${value.description}  (${value.key})"
			override fun isSpeedSearchEnabled() = true
			override fun onChosen(value: TemplateImpl, finalChoice: Boolean): PopupStep<*>? = doFinalStep { insert(editor, value) }
		})
		popup.showInBestPositionFor(editor)
	}

	fun templates(file: PsiFile): List<TemplateImpl> {
		val context = context(file) ?: return emptyList()
		return TemplateSettings.getInstance().templates.filter { it.groupName == GROUP && !it.isDeactivated && it.templateContext.isEnabled(context) }.sortedBy { it.description }
	}

	fun insert(editor: Editor, template: TemplateImpl) {
		TemplateManager.getInstance(editor.project ?: return).startTemplate(editor, template)
	}

	companion object {
		const val ID = "es.nullptr.toast.InsertTemplate"
		const val GROUP = "Toast Engine"
	}
}
