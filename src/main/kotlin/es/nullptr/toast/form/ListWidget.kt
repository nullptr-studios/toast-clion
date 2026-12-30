package es.nullptr.toast.form

import com.intellij.ui.ToolbarDecorator
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.BorderLayout
import java.awt.Dimension
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JTextField
import javax.swing.ListSelectionModel
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer
import javax.swing.DefaultCellEditor

class ListWidget(private val empty: Any, private val print: (Any?) -> String, private val parse: (String) -> Any?) : Widget() {
	private class Item(var value: Any, var isNew: Boolean = false)

	private val items = ArrayList<Item>()

	private val model = object : AbstractTableModel() {
		override fun getRowCount() = items.size
		override fun getColumnCount() = 1
		override fun getValueAt(row: Int, column: Int): Any = print(items[row].value)
		override fun isCellEditable(row: Int, column: Int) = table.isEnabled

		override fun setValueAt(value: Any?, row: Int, column: Int) {
			val item = parse(value.toString()) ?: return
			if (row >= items.size || items[row].value == item) return
			items[row] = Item(item)
			fireTableRowsUpdated(row, row)
			tell()
		}
	}

	val table: JBTable = JBTable(model).apply {
		tableHeader = null
		setShowGrid(false)
		visibleRowCount = 4
		selectionModel.selectionMode = ListSelectionModel.SINGLE_SELECTION
		emptyText.text = "Nothing"
		putClientProperty("terminateEditOnFocusLost", true)
		setDefaultRenderer(Any::class.java, DefaultTableCellRenderer())
		setDefaultEditor(Any::class.java, DefaultCellEditor(JTextField()))
	}

	private val panel = ToolbarDecorator.createDecorator(table)
		.setAddAction {
			table.cellEditor?.stopCellEditing()
			var row = items.indexOfFirst { it.isNew }
			if (row < 0) {
				row = items.size
				items.add(Item(empty, empty == ""))
				model.fireTableRowsInserted(row, row)
				if (!items[row].isNew) tell()
			}
			table.setRowSelectionInterval(row, row)
			if (table.editCellAt(row, 0)) table.editorComponent?.requestFocusInWindow()
		}
		.setRemoveAction {
			val row = table.selectedRow
			table.cellEditor?.cancelCellEditing()
			items.removeAt(row)
			model.fireTableDataChanged()
			if (items.isNotEmpty()) minOf(row, items.size - 1).let { table.setRowSelectionInterval(it, it) }
			tell()
		}
		.setMoveUpAction { move(-1) }.setMoveDownAction { move(1) }
		.createPanel()

	override val component: JComponent = object : JPanel(BorderLayout()) {
		override fun getPreferredSize() = Dimension(JBUI.scale(320), super.getPreferredSize().height)
	}.apply { add(panel, BorderLayout.CENTER) }

	override val value: List<Any> get() = items.filter { !it.isNew }.map { it.value }

	private fun move(by: Int) {
		val row = table.selectedRow
		table.cellEditor?.stopCellEditing()
		items.add(row + by, items.removeAt(row))
		model.fireTableDataChanged()
		table.setRowSelectionInterval(row + by, row + by)
		tell()
	}

	private fun tell() = onChange(value, false)

	override fun show(value: Any?) {
		val new = (value as? List<*>)?.filterNotNull().orEmpty()
		if (new == this.value) return
		val row = table.selectedRow
		table.cellEditor?.cancelCellEditing()
		items.clear()
		new.mapTo(items) { Item(it) }
		model.fireTableDataChanged()
		if (row in items.indices) table.setRowSelectionInterval(row, row)
	}

	override fun setEnabled(isEnabled: Boolean) = UIUtil.setEnabled(component, isEnabled, true)
}
