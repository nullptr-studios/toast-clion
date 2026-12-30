package es.nullptr.toast.manifest

import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.lang.annotation.Annotator
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement
import org.toml.lang.psi.TomlArray
import org.toml.lang.psi.TomlFile
import org.toml.lang.psi.TomlKeyValue
import org.toml.lang.psi.TomlLiteral
import org.toml.lang.psi.ext.TomlLiteralKind
import org.toml.lang.psi.ext.kind

class ManifestAnnotator : Annotator {
	override fun annotate(element: PsiElement, holder: AnnotationHolder) {
		val file = element.containingFile.originalFile.virtualFile ?: return
		if (file.extension != "toast") return
		if (element is TomlFile) {
			val missing = REQUIRED - element.children.filterIsInstance<TomlKeyValue>().map { it.key.text }.toSet()
			if (missing.isNotEmpty()) holder.newAnnotation(HighlightSeverity.WARNING, "The project needs ${missing.joinToString(" and ")}").fileLevel().create()
		}
		if (element !is TomlKeyValue || element.parent !is TomlFile) return
		when (element.key.text) {
			"version" -> version(element, holder)
			"dependencies" -> dependencies(element, file.parent ?: return, holder)
		}
	}

	private fun version(entry: TomlKeyValue, holder: AnnotationHolder) {
		val parts = (entry.value as? TomlArray)?.elements
		if (parts?.size == 3 && parts.all { it.text.toUIntOrNull() != null }) return
		holder.newAnnotation(HighlightSeverity.WARNING, "The version is three numbers: [1, 0, 0]").range(entry.value ?: entry).create()
	}

	private fun dependencies(entry: TomlKeyValue, dir: VirtualFile, holder: AnnotationHolder) {
		val items = (entry.value as? TomlArray)?.elements
		if (items == null) {
			holder.newAnnotation(HighlightSeverity.WARNING, "The dependencies are a list of folders and git URLs").range(entry.value ?: entry).create()
			return
		}
		for (item in items) {
			val path = ((item as? TomlLiteral)?.kind as? TomlLiteralKind.String)?.value
			if (path == null) holder.newAnnotation(HighlightSeverity.WARNING, "A dependency is a text: a folder or a git URL").range(item).create()
			else if ("://" !in path && !path.startsWith("git@") && !isExtension(dir, path)) {
				holder.newAnnotation(HighlightSeverity.WARNING, "There's no extension in $path; folders are relative to this file").range(item).create()
			}
		}
	}

	private fun isExtension(dir: VirtualFile, path: String): Boolean {
		val folder = (if (path.startsWith('/') || path.getOrNull(1) == ':') dir.fileSystem.findFileByPath(path) else dir.findFileByRelativePath(path)) ?: return false
		return folder.children.any { !it.isDirectory && it.extension == "toast" }
	}

	private companion object {
		val REQUIRED = linkedSetOf("name", "id")
	}
}
