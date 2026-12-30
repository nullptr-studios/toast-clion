package es.nullptr.toast.uid

import com.intellij.codeInsight.hints.declarative.HintColorKind
import com.intellij.codeInsight.hints.declarative.HintFontSize
import com.intellij.codeInsight.hints.declarative.HintFormat
import com.intellij.codeInsight.hints.declarative.HintMarginPadding
import com.intellij.codeInsight.hints.declarative.InlayActionData
import com.intellij.codeInsight.hints.declarative.InlayHintsCollector
import com.intellij.codeInsight.hints.declarative.InlayHintsProvider
import com.intellij.codeInsight.hints.declarative.InlayTreeSink
import com.intellij.codeInsight.hints.declarative.InlineInlayPosition
import com.intellij.codeInsight.hints.declarative.PsiPointerInlayActionNavigationHandler
import com.intellij.codeInsight.hints.declarative.PsiPointerInlayActionPayload
import com.intellij.codeInsight.hints.declarative.SharedBypassCollector
import com.intellij.openapi.editor.Editor
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.SmartPointerManager
import es.nullptr.toast.assets.AssetIndex
import es.nullptr.toast.project.ToastProject
import es.nullptr.toast.tnode.TnodeNode
import es.nullptr.toast.tnode.TnodeUid

class UidHints : InlayHintsProvider {
	override fun createCollector(file: PsiFile, editor: Editor): InlayHintsCollector? =
		if (ToastProject.of(file.project).manifest == null) null else Collector

	private object Collector : SharedBypassCollector {
		override fun collectFromElement(element: PsiElement, sink: InlayTreeSink) {
			val (name, target) = of(element) ?: return
			val action = InlayActionData(PsiPointerInlayActionPayload(SmartPointerManager.createPointer(target)), PsiPointerInlayActionNavigationHandler.HANDLER_ID)
			sink.addPresentation(InlineInlayPosition(element.textRange.endOffset, true), hintFormat = FORMAT) { text(name, action) }
		}
	}

	companion object {
		private val FORMAT = HintFormat(HintColorKind.Parameter, HintFontSize.ABitSmallerThanInEditor, HintMarginPadding.MarginAndSmallerPadding)

		fun of(element: PsiElement): Pair<String, PsiElement>? {
			if (element !is TnodeUid || element.isDefinition) return null
			val target = UidNavigation.targets(element.project, element.uid, element.containingFile.originalFile).firstOrNull() ?: return null
			return ((target as? TnodeNode)?.name ?: AssetIndex.of(element.project).byUid(element.uid)?.name ?: return null) to target
		}
	}
}