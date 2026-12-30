package es.nullptr.toast.checks

import com.intellij.codeHighlighting.TextEditorHighlightingPass
import com.intellij.codeHighlighting.TextEditorHighlightingPassFactory
import com.intellij.codeHighlighting.TextEditorHighlightingPassFactoryRegistrar
import com.intellij.codeHighlighting.TextEditorHighlightingPassRegistrar
import com.intellij.codeInsight.daemon.impl.HighlightInfo
import com.intellij.codeInsight.daemon.impl.HighlightInfoType
import com.intellij.codeInsight.daemon.impl.UpdateHighlightersUtil
import com.intellij.codeInsight.intention.IntentionAction
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.colors.CodeInsightColors
import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiFile
import es.nullptr.toast.project.ToastProject

enum class Severity { ERROR, WARNING, WEAK, UNUSED }

class Problem(val range: TextRange, val message: String, val severity: Severity = Severity.WARNING, val fixes: List<IntentionAction> = emptyList())

class CheckedFile(val project: Project, val file: VirtualFile, val text: CharSequence) {
	val extension: String = file.extension?.lowercase().orEmpty()
}

interface Check {
	fun appliesTo(extension: String): Boolean
	fun check(file: CheckedFile): List<Problem>

	companion object {
		val POINT = ExtensionPointName.create<Check>("es.nullptr.toast.check")
	}
}

class ChecksFactory : TextEditorHighlightingPassFactory, TextEditorHighlightingPassFactoryRegistrar {
	override fun registerHighlightingPassFactory(registrar: TextEditorHighlightingPassRegistrar, project: Project) {
		registrar.registerTextEditorHighlightingPass(this, null, null, false, -1)
	}

	override fun createHighlightingPass(file: PsiFile, editor: Editor): TextEditorHighlightingPass? {
		val virtual = file.virtualFile ?: return null
		if (ToastProject.of(file.project).manifest == null) return null
		val checks = Check.POINT.extensionList.filter { it.appliesTo(virtual.extension?.lowercase().orEmpty()) }
		return if (checks.isEmpty()) null else Pass(file, virtual, editor, checks)
	}

	private companion object {
		val UNUSED = HighlightInfoType.HighlightInfoTypeImpl(HighlightSeverity.WEAK_WARNING, CodeInsightColors.NOT_USED_ELEMENT_ATTRIBUTES)
	}

	private class Pass(file: PsiFile, private val virtual: VirtualFile, private val editor: Editor, private val checks: List<Check>) : TextEditorHighlightingPass(file.project, editor.document, false) {
		private var found = emptyList<HighlightInfo>()

		override fun doCollectInformation(progress: ProgressIndicator) {
			if (DumbService.isDumb(myProject)) return
			val file = CheckedFile(myProject, virtual, editor.document.immutableCharSequence)
			found = checks.flatMap { check ->
				ProgressManager.checkCanceled()
				check.check(file)
			}.mapNotNull(::info)
		}

		private fun info(problem: Problem): HighlightInfo? {
			val type = when (problem.severity) {
				Severity.ERROR -> HighlightInfoType.ERROR
				Severity.WARNING -> HighlightInfoType.WARNING
				Severity.WEAK -> HighlightInfoType.WEAK_WARNING
				Severity.UNUSED -> UNUSED
			}
			val builder = HighlightInfo.newHighlightInfo(type).range(problem.range).descriptionAndTooltip(problem.message)
			for (fix in problem.fixes) builder.registerFix(fix, null, null, null, null)
			return builder.create()
		}

		override fun doApplyInformationToEditor() =
			UpdateHighlightersUtil.setHighlightersToEditor(myProject, editor.document, 0, editor.document.textLength, found, colorsScheme, id)
	}
}
