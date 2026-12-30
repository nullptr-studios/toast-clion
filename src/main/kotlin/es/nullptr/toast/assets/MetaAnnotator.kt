package es.nullptr.toast.assets

import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.lang.annotation.Annotator
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import es.nullptr.toast.project.ToastProject
import org.toml.lang.psi.TomlFile
import org.toml.lang.psi.TomlKeyValue

class MetaAnnotator : Annotator {
	override fun annotate(element: PsiElement, holder: AnnotationHolder) {
		val file = element.containingFile.originalFile.virtualFile ?: return
		if (!MetaFile.isMeta(file) || ToastProject.of(element.project).manifest == null) return
		if (element is TomlFile) malformed(element, holder)
		else if (element is TomlKeyValue && element.key.text == "uid" && element.parent is PsiFile) duplicate(element, holder)
	}

	private fun malformed(file: TomlFile, holder: AnnotationHolder) {
		if (MetaFile.parse(file.text) != null) return
		holder.newAnnotation(HighlightSeverity.WARNING, "The engine can't read this asset: its .meta needs a uid of ${Uid.LENGTH} characters and a type").fileLevel().create()
	}

	private fun duplicate(entry: TomlKeyValue, holder: AnnotationHolder) {
		val here = entry.containingFile.originalFile.virtualFile
		val uid = MetaFile.parse(entry.containingFile.text)?.uid ?: return
		val others = AssetIndex.of(entry.project).allWith(uid).filter { it.meta != here }
		if (others.isEmpty()) return
		holder.newAnnotation(HighlightSeverity.WARNING, "${others.joinToString { it.uri }} has the same uid. References can only reach one of them")
			.range(entry.value ?: entry).create()
	}
}
