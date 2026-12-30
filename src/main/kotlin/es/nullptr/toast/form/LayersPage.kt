package es.nullptr.toast.form

import com.intellij.ui.ColoredTableCellRenderer
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.dsl.builder.Align
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import java.awt.Dimension
import javax.swing.DefaultCellEditor
import javax.swing.JComponent
import javax.swing.JTable
import javax.swing.JTextField
import javax.swing.table.AbstractTableModel

class LayersPage(private val form: FormFiles, parent: FormPage?) : FormPage(KEY, "Layers", parent) {
	override val files = listOf(FILE)
	private val isEditable get() = form.toml(FILE)?.error == null

	private fun texts(key: String) = (form.toml(FILE)?.get(listOf("layers", key)) as? List<*>).orEmpty().map { it as? String ?: "" }
	private fun text(row: Int, key: String) = texts(key).getOrNull(row).orEmpty()

	private val model = object : AbstractTableModel() {
		override fun getRowCount() = COUNT
		override fun getColumnCount() = 3
		override fun getColumnName(column: Int) = listOf("Layer", "Short Name", "Name")[column]
		override fun isCellEditable(row: Int, column: Int) = row > 0 && column > 0 && isEditable
		override fun getValueAt(row: Int, column: Int): Any = when {
			column == 0 -> row
			row == 0 -> if (column == 1) "0" else "Default"
			else -> text(row, KEYS[column - 1])
		}

		override fun setValueAt(value: Any?, row: Int, column: Int) = set(row, KEYS[column - 1], value.toString().trim().let { if (column == 1) it.take(3) else it })
	}

	val table = JBTable(model).apply {
		setShowGrid(false)
		putClientProperty("terminateEditOnFocusLost", true)
		setDefaultEditor(Any::class.java, DefaultCellEditor(JTextField()))
		setDefaultRenderer(Any::class.java, object : ColoredTableCellRenderer() {
			override fun customizeCellRenderer(table: JTable, value: Any?, selected: Boolean, hasFocus: Boolean, row: Int, column: Int) {
				val text = value.toString()
				if (text.isEmpty()) append(if (column == 1) "$row" else "From the code", SimpleTextAttributes.GRAYED_ATTRIBUTES)
				else append(text, if (column == 0 || row == 0) SimpleTextAttributes.GRAYED_ATTRIBUTES else SimpleTextAttributes.REGULAR_ATTRIBUTES)
			}
		})
		columnModel.getColumn(0).apply { preferredWidth = JBUI.scale(60); maxWidth = JBUI.scale(60) }
		columnModel.getColumn(1).apply { preferredWidth = JBUI.scale(110); maxWidth = JBUI.scale(110) }
	}

	private fun set(row: Int, key: String, text: String) {
		val old = texts(key)
		if (old.getOrNull(row).orEmpty() == text) return
		val new = (old + List(maxOf(0, row + 1 - old.size)) { "" }).toMutableList().also { it[row] = text }.dropLastWhile { it.isEmpty() }
		val path = listOf("layers", key)
		form.change(FILE, "Change Layer $row", Any()) { toml -> if (new.isEmpty()) toml.remove(path) else toml.setList(path, new) { TomlText.quote(it as String, true) } }
	}

	override fun create(): JComponent = panel {
		row { label(fullTitle).bold() }
		savedIn(form, files)
		row { cell(ScrollPaneFactory.createScrollPane(table)).align(Align.FILL) }.resizableRow()
	}.apply {
		border = JBUI.Borders.empty(8, 20, 20, 20)
		table.preferredScrollableViewportSize = Dimension(JBUI.scale(300), JBUI.scale(200))
	}

	override fun refresh() {
		if (!table.isEditing) table.repaint()
	}

	override fun filter(text: String) = text.isBlank() || "layers names collision physics.layers.names physics.layers.abbreviations".contains(text.trim(), true) || KEYS.any { key -> texts(key).any { it.contains(text.trim(), true) } }

	companion object {
		const val KEY = "physics.layers"
		const val FILE = "config/physics.toml"
		private const val COUNT = 32
		private val KEYS = listOf("abbreviations", "names")
	}
}
