package es.nullptr.toast.logs

import com.intellij.icons.AllIcons
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.openapi.util.Disposer
import com.intellij.ui.CollectionListModel
import com.intellij.ui.DoubleClickListener
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.Align
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.dsl.listCellRenderer.listCellRenderer
import com.intellij.util.ui.JBUI
import es.nullptr.toast.ToastScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.awt.event.MouseEvent
import javax.swing.JButton
import javax.swing.JComponent

class ConnectDialog(private val project: Project, private val discovery: (onFound: (List<Discovery.Found>) -> Unit) -> Discovery = { Discovery(onFound = it) }) : DialogWrapper(project) {
	val address = JBTextField(30)
	private val found = CollectionListModel<Discovery.Found>()
	val list = JBList(found)
	val search = JButton("Search Network")
	val server: LogServer? get() = LogServer.parse(address.text)

	init {
		title = "Connect to Log Server"
		setOKButtonText("Connect")
		address.emptyText.text = "192.168.1.20 or laptop:${LogProtocol.PORT}"
		list.emptyText.text = "Search to find computers with a log server"
		list.emptyText.appendLine("It asks all computers on this network", SimpleTextAttributes.GRAYED_ATTRIBUTES, null)
		list.visibleRowCount = 5
		list.cellRenderer = listCellRenderer {
			icon(AllIcons.Nodes.PpWeb)
			text(value.name)
			text(value.server.toString()) { foreground = greyForeground }
		}
		list.addListSelectionListener { list.selectedValue?.let { address.text = it.server.toString() } }
		object : DoubleClickListener() {
			override fun onDoubleClick(event: MouseEvent): Boolean {
				if (list.selectedValue == null) return false
				doOKAction()
				return true
			}
		}.installOn(list)
		search.addActionListener { search() }
		init()
	}

	private fun search() {
		search.isEnabled = false
		list.setEmptyText("Searching\u2026")
		val searching = discovery { all -> ToastScope.of(project).launch(Dispatchers.EDT + ModalityState.any().asContextElement()) { show(all) } }.start(ToastScope.of(project))
		Disposer.register(disposable) { searching.cancel() }
	}

	private fun show(all: List<Discovery.Found>) {
		if (isDisposed) return
		val selected = list.selectedValue
		found.replaceAll(all)
		if (selected != null && selected in all) list.setSelectedValue(selected, false)
	}

	public override fun createCenterPanel(): JComponent = panel {
		row("Address:") { cell(address).align(AlignX.FILL) }
		row {
			label("On this network:").resizableColumn()
			cell(search)
		}
		row { scrollCell(list).align(Align.FILL) }.resizableRow()
	}.apply { preferredSize = JBUI.size(420, 240) }

	override fun getPreferredFocusedComponent() = address

	public override fun doValidate(): ValidationInfo? = when {
		address.text.isBlank() -> ValidationInfo("Enter an address", address)
		server == null -> ValidationInfo("It isn't an address like laptop:${LogProtocol.PORT}", address)
		else -> null
	}
}
