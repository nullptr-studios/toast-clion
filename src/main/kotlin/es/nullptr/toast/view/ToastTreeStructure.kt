package es.nullptr.toast.view

import com.intellij.icons.AllIcons
import com.intellij.ide.projectView.PresentationData
import com.intellij.ide.projectView.ProjectViewNode
import com.intellij.ide.projectView.ViewSettings
import com.intellij.ide.projectView.impl.ProjectAbstractTreeStructureBase
import com.intellij.ide.projectView.impl.nodes.PsiDirectoryNode
import com.intellij.ide.projectView.impl.nodes.PsiFileNode
import com.intellij.ide.projectView.impl.nodes.PsiFileSystemItemFilter
import com.intellij.ide.util.treeView.AbstractTreeNode
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.FileStatus
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDirectory
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.util.ui.UIUtil
import es.nullptr.toast.ToastIcons
import es.nullptr.toast.assets.MetaFile
import es.nullptr.toast.project.ToastProject
import java.awt.Color
import javax.swing.Icon

class ToastTreeStructure(private val project: Project) : ProjectAbstractTreeStructureBase(project), ViewSettings {
	private val root = RootNode(project, this)

	override fun getRootElement(): Any = root
	override fun commit() = Unit
	override fun hasSomethingToCommit() = false
}

private val WITHOUT_META = PsiFileSystemItemFilter { it !is PsiFile || it.virtualFile?.let(MetaFile::isMeta) != true }

internal interface TopNode {
	val place: Int
}

internal interface PlainNode

private class RootNode(project: Project, settings: ViewSettings) : ProjectViewNode<Project>(project, project, settings) {
	private fun folders(): List<Pair<VirtualFile, String?>> {
		val toast = ToastProject.of(project!!)
		return toast.roots.map { it.dir to it.prefix } + listOfNotNull(toast.lib?.let { it to null })
	}

	override fun getChildren(): Collection<AbstractTreeNode<*>> {
		val psi = PsiManager.getInstance(project!!)
		val headers = EngineHeaders.of(project!!).also { it.update() }.folders
		val manifest = ToastProject.of(project!!).manifest?.let(psi::findFile)?.let { ManifestNode(project!!, it, settings) }
		val folders = folders().mapIndexedNotNull { i, (dir, uri) -> psi.findDirectory(dir)?.let { FolderNode(project!!, it, settings, uri ?: it.name, FolderIcons.of(project!!, dir), i + 1) } }
		return listOfNotNull(manifest) + folders + listOfNotNull(if (headers.isEmpty()) null else EngineNode(project!!, settings))
	}

	override fun contains(file: VirtualFile): Boolean {
		val toast = ToastProject.of(project!!)
		return file == toast.manifest || folders().any { (dir) -> VfsUtilCore.isAncestor(dir, file, false) } || EngineHeaders.of(project!!).folders.any { VfsUtilCore.isAncestor(it.dir, file, false) }
	}

	override fun update(presentation: PresentationData) {
		val toast = ToastProject.of(project!!)
		presentation.presentableText = toast.info?.name?.ifEmpty { null } ?: project!!.name
		presentation.setIcon(ToastIcons.Toast)
	}
}

private class ManifestNode(project: Project, file: PsiFile, settings: ViewSettings) : PsiFileNode(project, file, settings), TopNode {
	override val place get() = 0
}

private class EngineNode(project: Project, settings: ViewSettings) : ProjectViewNode<String>(project, "engine", settings), TopNode {
	override val place get() = Int.MAX_VALUE

	private val headers get() = EngineHeaders.of(project!!).folders

	override fun getChildren(): Collection<AbstractTreeNode<*>> {
		val psi = PsiManager.getInstance(project!!)
		return headers.mapIndexedNotNull { i, each -> psi.findDirectory(each.dir)?.let { HeadersNode(project!!, it, settings, each.name, each.icon, i) } }
	}

	override fun contains(file: VirtualFile) = headers.any { VfsUtilCore.isAncestor(it.dir, file, false) }

	override fun update(presentation: PresentationData) {
		presentation.presentableText = value
		presentation.tooltip = "Headers of the engine and the extensions"
		presentation.setIcon(ToastIcons.EngineFolder)
	}
}

private class HeadersNode(project: Project, dir: PsiDirectory, settings: ViewSettings, private val name: String = dir.name, private val icon: Icon = AllIcons.Nodes.Folder, override val place: Int = -1) :
	ProjectViewNode<PsiDirectory>(project, dir, settings), TopNode, PlainNode {

	override fun getVirtualFile(): VirtualFile? = value?.virtualFile

	override fun getChildren(): Collection<AbstractTreeNode<*>> {
		val psi = PsiManager.getInstance(project!!)
		var files = virtualFile?.children.orEmpty().filter { it.isValid }
		if (place >= 0) while (files.singleOrNull()?.isDirectory == true) files = files.single().children.filter { it.isValid }
		return files.mapNotNull { file ->
			if (file.isDirectory) psi.findDirectory(file)?.let { HeadersNode(project!!, it, settings) } else psi.findFile(file)?.let { HeaderNode(project!!, it, settings) }
		}
	}

	override fun contains(file: VirtualFile) = virtualFile?.let { VfsUtilCore.isAncestor(it, file, false) } == true

	override fun update(presentation: PresentationData) {
		presentation.presentableText = name
		presentation.tooltip = if (place < 0) null else virtualFile?.presentableUrl
		presentation.setIcon(icon)
	}

	override fun getFileStatus(): FileStatus = FileStatus.NOT_CHANGED
	override fun getFileStatusColor(status: FileStatus?): Color = UIUtil.getTreeForeground()
	override fun computeBackgroundColor(): Color? = null

	override fun getTypeSortWeight(sortByType: Boolean) = 0
}

private class HeaderNode(project: Project, file: PsiFile, settings: ViewSettings) : PsiFileNode(project, file, settings), PlainNode {
	override fun getFileStatus(): FileStatus = FileStatus.NOT_CHANGED
	override fun getFileStatusColor(status: FileStatus?): Color = UIUtil.getTreeForeground()
	override fun computeBackgroundColor(): Color? = null
}

private class FolderNode(project: Project, dir: PsiDirectory, settings: ViewSettings, private val name: String, private val icon: Icon?, override val place: Int) :
	PsiDirectoryNode(project, dir, settings, WITHOUT_META), TopNode {

	override fun updateImpl(data: PresentationData) {
		super.updateImpl(data)
		data.clearText()
		data.locationString = null
		data.presentableText = name
		data.setIcon(icon ?: return)
	}
}
