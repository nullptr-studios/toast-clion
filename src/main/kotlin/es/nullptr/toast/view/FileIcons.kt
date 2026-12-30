package es.nullptr.toast.view

import com.intellij.icons.AllIcons
import com.intellij.ide.FileIconProvider
import com.intellij.ide.IconProvider
import com.intellij.ide.projectView.PresentationData
import com.intellij.ide.projectView.ProjectViewNode
import com.intellij.ide.projectView.ProjectViewNodeDecorator
import com.intellij.ide.projectView.impl.nodes.PsiDirectoryNode
import com.intellij.openapi.fileTypes.PlainTextLikeFileType
import com.intellij.openapi.fileTypes.UnknownFileType
import com.intellij.openapi.fileTypes.ex.FakeFileType
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import es.nullptr.toast.ToastIcons
import es.nullptr.toast.assets.AssetIndex
import es.nullptr.toast.assets.MetaFile
import es.nullptr.toast.project.ToastProject
import es.nullptr.toast.reflect.AssetLook
import es.nullptr.toast.reflect.ReflectDatabase
import javax.swing.Icon

class FileIcons : FileIconProvider {
	override fun getIcon(file: VirtualFile, flags: Int, project: Project?): Icon? {
		if (file.isDirectory || project == null) return null
		val manifest = ToastProject.of(project).manifest ?: return null
		return if (file == manifest) Lucide.get("settings", "") else of(project, file)
	}

	companion object {
		private val BUILT_IN = mapOf("node" to AssetLook("box", "Red"), "data" to AssetLook("database", "Cyan"), "schema" to AssetLook("settings", "Cyan"))

		fun any(project: Project, file: VirtualFile): Icon? = of(project, file) ?: file.fileType.icon

		fun of(project: Project, file: VirtualFile): Icon? {
			if (file.extension == "lua" || MetaFile.of(file) == null) return null
			val types = ReflectDatabase.of(project)
			val type = AssetIndex.of(project).byFile(file)?.type ?: types.assetTypeOf(file.name) ?: when {
				file.name.endsWith(".schema.json") -> "schema"
				file.extension == "tnode" -> "node"
				file.extension == "toml" -> "data"
				else -> return null
			}
			val look = types.look(type) ?: BUILT_IN[type]
			return when {
				look != null -> Lucide.get(look.icon, look.color)
				types.isData(type) -> AllIcons.Nodes.DataTables
				file.fileType !is UnknownFileType && file.fileType !is PlainTextLikeFileType && file.fileType !is FakeFileType && file.fileType.icon != null -> null
				file.fileType.isBinary -> AllIcons.FileTypes.BinaryData
				else -> AllIcons.FileTypes.Any_type
			}
		}
	}
}

class ElementIcons : IconProvider(), DumbAware {
	override fun getIcon(element: PsiElement, flags: Int): Icon? =
		(element as? PsiFile)?.virtualFile?.let { FileIcons().getIcon(it, flags, element.project) }
}

class FolderIcons : ProjectViewNodeDecorator {
	override fun decorate(node: ProjectViewNode<*>, data: PresentationData) {
		if (node !is PsiDirectoryNode) return
		val folder = node.virtualFile ?: return
		data.setIcon(of(node.project ?: return, folder) ?: return)
	}

	companion object {
		fun of(project: Project, folder: VirtualFile): Icon? {
			val toast = ToastProject.of(project)
			return when {
				toast.roots.any { it.dir == folder } -> AllIcons.Modules.ResourcesRoot
				toast.lib == folder -> ToastIcons.CodeFolder
				else -> null
			}
		}
	}
}
