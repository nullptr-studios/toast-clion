package es.nullptr.toast.cpp

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileVisitor
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScopes
import es.nullptr.toast.project.ToastProject

class NodeClass(val type: CppType, val header: VirtualFile, val headerCode: CppFile, val source: VirtualFile?, val sourceCode: CppFile?) {
	fun method(name: String): CppMethod? = type.methods.firstOrNull { it.name == name }
	fun definition(name: String): CppDefinition? = sourceCode?.let { CppEdits.definitions(it, type) }?.firstOrNull { it.name == name }
}

object NodeClasses {
	val HEADERS = listOf("hpp", "h", "hh", "hxx")
	val SOURCES = listOf("cpp", "cc", "cxx")

	fun folder(project: Project): VirtualFile? = with(ToastProject.of(project)) { if (isGame) lib?.findChild("src")?.takeIf { it.isDirectory } else lib }

	fun isOwn(project: Project, file: VirtualFile): Boolean = folder(project)?.let { VfsUtilCore.isAncestor(it, file, true) } ?: false

	fun includePath(project: Project, file: VirtualFile): String? = folder(project)?.let { VfsUtilCore.getRelativePath(file, it, '/') }

	fun macro(project: Project): String? = ToastProject.of(project).info?.namespace?.takeIf { it.isNotEmpty() }?.let { it.uppercase() + "_API" }

	fun counterpart(project: Project, file: VirtualFile): VirtualFile? {
		val wanted = when (file.extension?.lowercase()) {
			in HEADERS -> SOURCES
			in SOURCES -> HEADERS
			else -> return null
		}
		val names = wanted.map { "${file.nameWithoutExtension}.$it" }
		names.firstNotNullOfOrNull { file.parent?.findChild(it) }?.let { return it }
		val folder = folder(project) ?: return null
		if (DumbService.isDumb(project)) return null
		return names.flatMap { FilenameIndex.getVirtualFilesByName(it, GlobalSearchScopes.directoryScope(project, folder, true)) }.singleOrNull()
	}

	fun inFile(project: Project, file: VirtualFile, text: CharSequence): List<NodeClass> {
		val other = counterpart(project, file)
		val code = CppFile.parse(text)
		val isHeader = file.extension?.lowercase() in HEADERS
		if (!isHeader && other == null) return emptyList()
		val otherCode = other?.let { CppFile.parse(currentText(it)) }
		return (if (isHeader) code else otherCode!!).nodes.map { if (isHeader) NodeClass(it, file, code, other, otherCode) else NodeClass(it, other!!, otherCode!!, file, code) }
	}

	fun at(project: Project, file: VirtualFile, text: CharSequence, offset: Int): NodeClass? {
		val all = inFile(project, file, text)
		if (file.extension?.lowercase() in HEADERS) {
			val around = generateSequence(all.firstOrNull()?.headerCode?.typeAt(offset)) { it.outer }.firstOrNull { it.isNode }
			if (around != null) return all.firstOrNull { it.type === around }
		} else all.firstOrNull()?.sourceCode?.definitionAt(offset)?.let { definition -> return all.firstOrNull { CppEdits.isOf(definition, it.type.fullName) } }
		return all.singleOrNull()
	}

	fun all(project: Project): List<NodeClass> {
		val found = ArrayList<NodeClass>()
		VfsUtilCore.visitChildrenRecursively(folder(project) ?: return emptyList(), object : VirtualFileVisitor<Unit>() {
			override fun visitFile(file: VirtualFile): Boolean {
				ProgressManager.checkCanceled()
				if (!file.isDirectory && file.extension == "hpp") {
					val text = currentText(file)
					if ("ToastNode" in text) found += inFile(project, file, text)
				}
				return true
			}
		})
		return found
	}
}
