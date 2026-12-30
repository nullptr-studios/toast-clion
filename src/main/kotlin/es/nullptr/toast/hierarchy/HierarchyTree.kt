package es.nullptr.toast.hierarchy

import com.intellij.icons.AllIcons
import com.intellij.ide.projectView.PresentationData
import com.intellij.ide.util.treeView.AbstractTreeStructure
import com.intellij.ide.util.treeView.NodeDescriptor
import com.intellij.ide.util.treeView.PresentableNodeDescriptor
import com.intellij.openapi.project.Project
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.tree.LeafState
import es.nullptr.toast.debug.FunctionBreakpoints
import es.nullptr.toast.reflect.ReflectDatabase
import es.nullptr.toast.view.NodeIcons

sealed interface Row {
	data object Root : Row
	data class Node(val id: String) : Row
	data class Function(val node: String, val name: String) : Row
	data class Call(val node: String, val call: FunctionCall) : Row
}

class HierarchyStructure(private val project: Project, private val isFunctions: Boolean) : AbstractTreeStructure() {
	@Volatile
	var hierarchy: Hierarchy = Hierarchy.EMPTY

	@Volatile
	var node: String? = null

	override fun getRootElement(): Any = Row.Root

	override fun getChildElements(element: Any): Array<Any> {
		val now = hierarchy
		return when (element) {
			is Row.Root -> if (isFunctions) node?.let { id -> functions(now, id).map { Row.Function(id, it.name) } }.orEmpty() else now.roots.map { Row.Node(it.id) }
			is Row.Node -> now.childrenOf(element.id).map { Row.Node(it.id) }
			is Row.Function -> functions(now, element.node).firstOrNull { it.name == element.name }?.calls.orEmpty().map { Row.Call(element.node, it) }
			else -> emptyList()
		}.toTypedArray()
	}

	private fun functions(now: Hierarchy, id: String): List<NodeFunction> = now.nodes[id]?.let { NodeFunctions.of(project, it.type, it.scripts) }.orEmpty()

	override fun getParentElement(element: Any): Any? = when (element) {
		is Row.Node -> hierarchy.nodes[element.id]?.let { node -> node.parent?.let(Row::Node) ?: Row.Root }
		is Row.Function -> Row.Root
		is Row.Call -> Row.Function(element.node, element.call.function)
		else -> null
	}

	override fun getLeafState(element: Any): LeafState = when (element) {
		is Row.Call -> LeafState.ALWAYS
		is Row.Node -> if (hierarchy.childrenOf(element.id).isEmpty()) LeafState.ALWAYS else LeafState.NEVER
		else -> LeafState.NEVER
	}

	override fun createDescriptor(element: Any, parent: NodeDescriptor<*>?): NodeDescriptor<*> = Descriptor(element as Row, parent)
	override fun commit() = Unit
	override fun hasSomethingToCommit() = false

	private inner class Descriptor(private val row: Row, parent: NodeDescriptor<*>?) : PresentableNodeDescriptor<Row>(project, parent) {
		override fun getElement() = row

		override fun update(data: PresentationData) {
			when (row) {
				is Row.Root -> data.presentableText = "Nodes"
				is Row.Node -> {
					val node = hierarchy.nodes[row.id] ?: return
					ReflectDatabase.of(project).types
					val gray = SimpleTextAttributes.GRAYED_ATTRIBUTES
					data.presentableText = node.name
					data.addText(node.name, if (node.enabled) SimpleTextAttributes.REGULAR_ATTRIBUTES else gray)
					data.addText("  ${node.type.substringAfterLast("::")}", gray)
					data.tooltip = "${node.type}, ${node.uid}" + if (node.enabled) "" else ", disabled"
					data.setIcon(NodeIcons.of(project, node.type).let { if (node.enabled) it else NodeIcons.disabled(it) })
				}
				is Row.Function -> {
					data.presentableText = "${row.name}()"
					data.setIcon(AllIcons.Nodes.Method)
				}
				is Row.Call -> {
					val text = "${if (row.call.isScript) row.call.owner else row.call.owner.substringAfterLast("::")}::${row.call.function}()"
					data.presentableText = text
					data.addText(text, SimpleTextAttributes.REGULAR_ATTRIBUTES)
					data.tooltip = row.call.symbol
					data.setIcon(when (FunctionBreakpoints.find(project, row.call.symbol)?.isEnabled) {
						true -> AllIcons.Debugger.Db_set_breakpoint
						false -> AllIcons.Debugger.Db_disabled_breakpoint
						null -> NodeIcons.of(project, row.call.owner)
					})
				}
			}
		}
	}
}
