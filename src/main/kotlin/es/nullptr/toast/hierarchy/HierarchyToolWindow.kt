package es.nullptr.toast.hierarchy

import com.intellij.icons.AllIcons
import com.intellij.ide.CommonActionsManager
import com.intellij.ide.DefaultTreeExpander
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonShortcuts
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.application.invokeLater
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerEvent
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.openapi.wm.ex.ToolWindowManagerListener
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.pom.Navigatable
import com.intellij.psi.PsiManager
import com.intellij.ui.DoubleClickListener
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.PopupHandler
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.TreeUIHelper
import com.intellij.ui.content.ContentFactory
import com.intellij.ui.tree.AsyncTreeModel
import com.intellij.ui.tree.StructureTreeModel
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.tree.TreeUtil
import com.intellij.xdebugger.breakpoints.XBreakpoint
import com.intellij.xdebugger.breakpoints.XBreakpointListener
import es.nullptr.toast.debug.FunctionBreakpoints
import es.nullptr.toast.debug.ToastFunctionBreakpointType
import es.nullptr.toast.editor.EditorConnection
import es.nullptr.toast.assets.AssetIndex
import es.nullptr.toast.notify
import es.nullptr.toast.project.ToastProject
import es.nullptr.toast.tnode.TnodeFile
import es.nullptr.toast.tnode.TnodeFileType
import es.nullptr.toast.uid.UidNavigation
import java.awt.datatransfer.StringSelection
import java.awt.event.MouseEvent
import javax.swing.tree.TreeSelectionModel

class HierarchyToolWindow : ToolWindowFactory, DumbAware {
	override suspend fun isApplicableAsync(project: Project) = ReadAction.nonBlocking<Boolean> { ToastProject.of(project).manifest != null }.executeSynchronously()

	override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
		val panel = HierarchyPanel(project)
		val content = ContentFactory.getInstance().createContent(panel, null, false)
		content.setDisposer(panel)
		toolWindow.contentManager.addContent(content)
		panel.onSource = { content.displayName = it }
		panel.followEditors()
		val expander = DefaultTreeExpander(panel.tree)
		toolWindow.setTitleActions(CommonActionsManager.getInstance().let { listOf(it.createExpandAllAction(expander, panel), it.createCollapseAllAction(expander, panel)) })

		val client = EditorConnection.of(project).client
		client.onHierarchy = panel::receive
		client.subscribeHierarchy(true)
		Disposer.register(panel) {
			client.onHierarchy = null
			client.subscribeHierarchy(false)
		}
		project.messageBus.connect(panel).subscribe(ToolWindowManagerListener.TOPIC, object : ToolWindowManagerListener {
			override fun stateChanged(manager: ToolWindowManager) = client.subscribeHierarchy(toolWindow.isVisible)
		})
	}

	companion object {
		const val ID = "Toast Hierarchy"
	}
}

class HierarchyPanel(private val project: Project) : SimpleToolWindowPanel(true, true), Disposable {
	private val structure = HierarchyStructure(project, false)
	private val model = StructureTreeModel(structure, this)
	val tree = Tree(AsyncTreeModel(model, this))

	private val functionStructure = HierarchyStructure(project, true)
	private val functionModel = StructureTreeModel(functionStructure, this)

	val functions = Tree(AsyncTreeModel(functionModel, this))

	init {
		for (each in listOf(tree, functions)) {
			each.isRootVisible = false
			each.showsRootHandles = true
			each.selectionModel.selectionMode = TreeSelectionModel.SINGLE_TREE_SELECTION
			TreeUIHelper.getInstance().installTreeSpeedSearch(each)
			val open = OpenRow(each).apply { registerCustomShortcutSet(CommonShortcuts.getEditSource(), each) }
			PopupHandler.installPopupMenu(each, DefaultActionGroup(open, ToggleBreakpoint(each), CopyUid(each)), "ToastHierarchyPopup")
			object : DoubleClickListener() {
				override fun onDoubleClick(event: MouseEvent): Boolean {
					val row = selected(each) ?: return false
					if (row !is Row.Call) return false
					open(row)
					return true
				}
			}.installOn(each)
		}
		tree.emptyText.text = "Open a .tnode, or the game"
		tree.emptyText.appendLine("in the Toast editor,")
		tree.emptyText.appendLine("to see its nodes")
		functions.emptyText.text = "Select a node to see its functions"
		tree.addTreeSelectionListener { showFunctions() }
		setContent(OnePixelSplitter(true, "es.nullptr.toast.hierarchy.functions", 0.65f).apply {
			firstComponent = ScrollPaneFactory.createScrollPane(tree, true)
			secondComponent = ScrollPaneFactory.createScrollPane(functions, true)
		})
		project.messageBus.connect(this).subscribe(XBreakpointListener.TOPIC, object : XBreakpointListener<XBreakpoint<*>> {
			override fun breakpointAdded(breakpoint: XBreakpoint<*>) = show(breakpoint)
			override fun breakpointRemoved(breakpoint: XBreakpoint<*>) = show(breakpoint)
			override fun breakpointChanged(breakpoint: XBreakpoint<*>) = show(breakpoint)
			private fun show(breakpoint: XBreakpoint<*>) {
				if (breakpoint.type is ToastFunctionBreakpointType) functionModel.invalidateAsync()
			}
		})
	}

	val hierarchy: Hierarchy get() = structure.hierarchy

	private fun showFunctions() {
		val id = (selected() as? Row.Node)?.id
		if (id == functionStructure.node) return
		functionStructure.node = id
		functions.emptyText.text = if (id == null) "Select a node to see its functions" else "The node has no functions"
		functionModel.invalidateAsync()
	}

	private class Scene(val file: VirtualFile, val nodes: Hierarchy)

	private var live: Hierarchy? = null
	private var scene: Scene? = null
	private var shownSource: String? = null

	var onSource: (String?) -> Unit = {}

	fun followEditors() {
		project.messageBus.connect(this).subscribe(FileEditorManagerListener.FILE_EDITOR_MANAGER, object : FileEditorManagerListener {
			override fun selectionChanged(event: FileEditorManagerEvent) = readScene()
			override fun fileClosed(source: FileEditorManager, file: VirtualFile) = readScene()
		})
		EditorFactory.getInstance().eventMulticaster.addDocumentListener(object : DocumentListener {
			override fun documentChanged(event: DocumentEvent) {
				if (FileDocumentManager.getInstance().getFile(event.document)?.fileType == TnodeFileType) readScene()
			}
		}, this)
		readScene()
	}

	private fun readScene() {
		val editors = FileEditorManager.getInstance(project)
		val file = editors.selectedFiles.firstOrNull { it.fileType == TnodeFileType } ?: synchronized(this) { scene?.file }?.takeIf { it.isValid && editors.isFileOpen(it) }
		ReadAction.nonBlocking<Scene?> {
			val psi = file?.takeIf { it.isValid }?.let(PsiManager.getInstance(project)::findFile) as? TnodeFile
			psi?.let { Scene(file, Hierarchy.of(it) { uid -> AssetIndex.of(project).byUid(uid)?.uri }) }
		}.inSmartMode(project).withDocumentsCommitted(project).expireWith(this).coalesceBy(this, "scene").finishOnUiThread(ModalityState.any()) {
			synchronized(this) {
				scene = it
				if (live == null) display()
			}
		}.submit(AppExecutorUtil.getAppExecutorService())
	}

	fun receive(message: com.google.gson.JsonObject?) {
		synchronized(this) {
			live = if (message == null) null else (live ?: Hierarchy.EMPTY).after(message)
			display()
		}
	}

	private fun display() {
		val old = structure.hierarchy
		val new = live ?: scene?.nodes ?: Hierarchy.EMPTY
		structure.hierarchy = new
		functionStructure.hierarchy = new
		functionStructure.node?.let { if (old.nodes[it] != new.nodes[it]) functionModel.invalidateAsync() }
		val source = if (live != null) "Editor" else scene?.file?.name
		if (source != shownSource) {
			shownSource = source
			invokeLater(ModalityState.any()) { onSource(source) }
		}
		val changed = old.changedIn(new)
		if (changed == null) model.invalidateAsync().thenRun {
			if (old.roots.map { it.id } != new.roots.map { it.id }) invokeLater(ModalityState.any()) { TreeUtil.promiseExpand(tree, 2) }
		}
		else for (id in changed) model.invalidateAsync(Row.Node(id), true)
	}

	fun selected(from: Tree = tree): Row? = TreeUtil.getLastUserObject(from.selectionPath)?.let { (it as? com.intellij.ide.util.treeView.NodeDescriptor<*>)?.element as? Row }

	fun open(row: Row) {
		val file = synchronized(this) { scene?.file?.takeIf { live == null } }
		ReadAction.nonBlocking<Navigatable?> {
			val near = file?.takeIf { it.isValid }?.let(PsiManager.getInstance(project)::findFile)
			when (row) {
				is Row.Call -> NodeFunctions.find(project, row.call)
				is Row.Node -> hierarchy.nodes[row.id]?.let { UidNavigation.targets(project, it.uid, near).firstOrNull() as? Navigatable }
				else -> null
			}
		}.expireWith(this).finishOnUiThread(ModalityState.nonModal()) { target ->
			if (target != null) target.navigate(true)
			else notify(project, "There's nothing to open", if (row is Row.Call) "The source of ${row.call.symbol} isn't in this project or its SDK." else "No .tnode of this project has the node.", NotificationType.INFORMATION)
		}.submit(AppExecutorUtil.getAppExecutorService())
	}

	override fun dispose() = Unit

	private abstract inner class RowAction(private val from: Tree, text: String, icon: javax.swing.Icon?) : DumbAwareAction(text, null, icon) {
		protected val row get() = selected(from)
		abstract fun canDo(row: Row): Boolean
		override fun getActionUpdateThread() = ActionUpdateThread.EDT
		override fun update(e: AnActionEvent) {
			e.presentation.isEnabledAndVisible = row?.let(::canDo) == true
		}
	}

	private inner class OpenRow(from: Tree) : RowAction(from, "Go to Source", AllIcons.Actions.EditSource) {
		override fun canDo(row: Row) = row is Row.Call || row is Row.Node
		override fun actionPerformed(e: AnActionEvent) {
			open(row ?: return)
		}
	}

	private inner class ToggleBreakpoint(from: Tree) : RowAction(from, "Toggle Breakpoint", AllIcons.Debugger.Db_set_breakpoint) {
		override fun canDo(row: Row) = row is Row.Call
		override fun actionPerformed(e: AnActionEvent) {
			FunctionBreakpoints.toggle(project, (row as? Row.Call ?: return).call.symbol)
		}
	}

	private inner class CopyUid(from: Tree) : RowAction(from, "Copy UID", AllIcons.Actions.Copy) {
		override fun canDo(row: Row) = row is Row.Node
		override fun actionPerformed(e: AnActionEvent) {
			val node = hierarchy.nodes[(row as? Row.Node ?: return).id] ?: return
			CopyPasteManager.getInstance().setContents(StringSelection(node.uid))
		}
	}
}
