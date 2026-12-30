package es.nullptr.toast.view

import com.intellij.ide.SelectInTarget
import com.intellij.ide.impl.ProjectViewSelectInTarget
import com.intellij.ide.projectView.impl.AbstractProjectViewPaneWithAsyncSupport
import com.intellij.ide.projectView.impl.ProjectViewTree
import com.intellij.ide.util.treeView.NodeDescriptor
import com.intellij.openapi.project.Project
import com.intellij.util.ui.tree.TreeUtil
import es.nullptr.toast.ToastIcons
import es.nullptr.toast.project.ToastProject
import java.awt.Color
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath

class ToastProjectViewPane(project: Project) : AbstractProjectViewPaneWithAsyncSupport(project) {
	override fun getTitle() = "Toast Engine"
	override fun getIcon() = ToastIcons.Toast
	override fun getId() = ID
	override fun getWeight() = 5
	override fun isInitiallyVisible() = ToastProject.of(myProject).manifest != null

	override fun isDefaultPane(project: Project) = isInitiallyVisible
	override fun createStructure() = ToastTreeStructure(myProject)
	override fun createTree(model: DefaultTreeModel) = object : ProjectViewTree(model) {
		override fun toString() = "$title ${super.toString()}"
		override fun getFileColorForPath(path: TreePath): Color? = if (TreeUtil.getLastUserObject(path) is PlainNode) null else super.getFileColorForPath(path)
	}

	override fun createComparator(): Comparator<NodeDescriptor<*>> = topFirst(super.createComparator())

	override fun createSelectInTarget(): SelectInTarget = object : ProjectViewSelectInTarget(myProject) {
		override fun toString() = this@ToastProjectViewPane.title
		override fun getMinorViewId() = ID
		override fun getWeight() = this@ToastProjectViewPane.weight.toFloat()
	}

	companion object {
		const val ID = "ToastEngine"

		internal fun topFirst(others: Comparator<in NodeDescriptor<*>>) = Comparator<NodeDescriptor<*>> { a, b ->
			if (a is TopNode && b is TopNode && a.place != b.place) a.place.compareTo(b.place) else others.compare(a, b)
		}
	}
}
