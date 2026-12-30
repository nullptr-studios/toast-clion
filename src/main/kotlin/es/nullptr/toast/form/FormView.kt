package es.nullptr.toast.form

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.Disposable
import com.intellij.openapi.project.Project
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBPanelWithEmptyText
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.tree.TreeUtil
import java.awt.BorderLayout
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JTree
import javax.swing.event.DocumentEvent
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath
import javax.swing.tree.TreeSelectionModel

class FormView(project: Project) : JPanel(BorderLayout()), Disposable {
	private val properties = PropertiesComponent.getInstance(project)
	private val root = DefaultMutableTreeNode()
	private val model = DefaultTreeModel(root)
	val search = SearchTextField(false)
	private val right = JPanel(BorderLayout())
	private val empty = JBPanelWithEmptyText().withEmptyText("Nothing found")
	private val note = JBLabel().apply {
		border = JBUI.Borders.empty(6, 12)
		foreground = UIUtil.getContextHelpForeground()
		isVisible = false
	}

	var pages: List<FormPage> = emptyList()
		private set
	var selected: FormPage? = null
		private set
	var onSelect: () -> Unit = {}

	var banner: JComponent? = null
		set(value) {
			if (field == null && value == null) return
			field?.let(::remove)
			field = value
			if (value != null) add(value, BorderLayout.NORTH)
			revalidate()
			repaint()
		}

	var hint: String? = null
		set(value) {
			field = value
			note.text = value.orEmpty()
			note.isVisible = value != null
		}

	val tree = Tree(model).apply {
		isRootVisible = false
		showsRootHandles = true
		background = UIUtil.SIDE_PANEL_BACKGROUND
		selectionModel.selectionMode = TreeSelectionModel.SINGLE_TREE_SELECTION
		cellRenderer = object : ColoredTreeCellRenderer() {
			override fun customizeCellRenderer(tree: JTree, value: Any?, selected: Boolean, expanded: Boolean, leaf: Boolean, row: Int, hasFocus: Boolean) {
				append(((value as? DefaultMutableTreeNode)?.userObject as? FormPage)?.title.orEmpty())
			}
		}
		addTreeSelectionListener { event -> if (!isFilling) ((event.newLeadSelectionPath?.lastPathComponent as? DefaultMutableTreeNode)?.userObject as? FormPage)?.let(::open) }
	}
	private var isFilling = false

	init {
		search.isOpaque = false
		search.textEditor.emptyText.text = "Search settings"
		search.addDocumentListener(object : DocumentAdapter() {
			override fun textChanged(e: DocumentEvent) = fill()
		})
		val left = JPanel(BorderLayout()).apply {
			background = UIUtil.SIDE_PANEL_BACKGROUND
			minimumSize = JBUI.size(140, 0)
			add(JPanel(BorderLayout()).apply {
				isOpaque = false
				border = JBUI.Borders.empty(6, 8)
				add(search, BorderLayout.CENTER)
			}, BorderLayout.NORTH)
			add(ScrollPaneFactory.createScrollPane(tree, true), BorderLayout.CENTER)
		}
		add(OnePixelSplitter(false, "es.nullptr.toast.form", 0.22f).apply {
			firstComponent = left
			secondComponent = right
			setHonorComponentsMinimumSize(true)
		}, BorderLayout.CENTER)
		add(note, BorderLayout.SOUTH)
	}

	fun show(new: List<FormPage>) {
		pages = new
		fill()
	}

	private fun fill() {
		val text = search.text
		val wanted = selected?.key ?: properties.getValue(PAGE)
		isFilling = true
		root.removeAllChildren()
		val nodes = HashMap<FormPage, DefaultMutableTreeNode>()
		val matching = pages.filter { it.filter(text) }
		for (page in pages) if (page in matching || matching.any { it.parent == page }) {
			val node = DefaultMutableTreeNode(page)
			nodes[page] = node
			(page.parent?.let { nodes[it] } ?: root).add(node)
		}
		model.reload()
		for ((page, node) in nodes) if (page.parent == null && text.isNotBlank()) tree.expandPath(TreePath(node.path))
		val page = nodes.keys.find { it.key == wanted } ?: nodes.keys.minByOrNull { pages.indexOf(it) }
		if (page != null) {
			val path = TreePath(nodes.getValue(page).path)
			tree.selectionPath = path
			TreeUtil.scrollToVisible(tree, path, false)
		}
		isFilling = false
		open(page)
	}

	private fun open(page: FormPage?) {
		if (page != null) {
			properties.setValue(PAGE, page.key)
			if (page === selected && right.componentCount > 0 && right.getComponent(0) === page.component) return
		}
		selected = page ?: selected
		right.removeAll()
		right.add(page?.component ?: empty, BorderLayout.CENTER)
		page?.filter(search.text)
		right.revalidate()
		right.repaint()
		if (page != null) onSelect()
	}

	fun select(key: String) {
		val node = TreeUtil.treeNodeTraverser(root).find { ((it as? DefaultMutableTreeNode)?.userObject as? FormPage)?.key == key } as? DefaultMutableTreeNode ?: return
		TreeUtil.selectPath(tree, TreePath(node.path))
	}

	fun refresh() {
		selected?.refresh()
	}

	override fun dispose() = Unit

	private companion object {
		const val PAGE = "es.nullptr.toast.form.page"
	}
}
