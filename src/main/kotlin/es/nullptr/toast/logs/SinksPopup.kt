package es.nullptr.toast.logs

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.actionSystem.Separator
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.BooleanTableCellEditor
import com.intellij.ui.BooleanTableCellRenderer
import com.intellij.ui.ColoredTableCellRenderer
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.TableSpeedSearch
import com.intellij.ui.render.RenderingUtil
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.ThreeStateCheckBox
import com.intellij.util.ui.components.BorderLayoutPanel
import java.awt.Component
import java.awt.event.KeyEvent
import javax.swing.JComponent
import javax.swing.JTable
import javax.swing.KeyStroke
import javax.swing.SwingConstants
import javax.swing.table.AbstractTableModel
import javax.swing.table.TableCellRenderer

class SinksPopup(private val panel: LogPanel) {
	private class Level(val title: String, vararg val severities: Severity)

	private val levels = listOf(Level("Trace", Severity.TRACE), Level("Info", Severity.INFO), Level("Warnings", Severity.WARNING), Level("Errors", Severity.ERROR, Severity.CRITICAL))
	private val model = Model()
	val table = JBTable(model)
	val actions: DefaultActionGroup
	val content: JComponent

	init {
		table.setShowGrid(false)
		table.tableHeader.reorderingAllowed = false
		table.emptyText.text = "No sinks yet"
		table.columnModel.getColumn(0).cellRenderer = AllBox()
		table.columnModel.getColumn(1).cellRenderer = Text()
		table.columnModel.getColumn(2).cellRenderer = Text()
		for (i in 0 until table.columnCount) table.columnModel.getColumn(i).apply {
			preferredWidth = JBUI.scale(listOf(28, 170, 70).getOrElse(i) { 64 })
			if (i == 0) maxWidth = preferredWidth
			if (i < 3) return@apply
			cellRenderer = BooleanTableCellRenderer(SwingConstants.CENTER)
			cellEditor = BooleanTableCellEditor()
		}
		table.columnModel.getColumn(0).cellEditor = BooleanTableCellEditor()
		TableSpeedSearch.installOn(table) { value, cell -> if (cell.column == 1) value as? String else null }
		table.registerKeyboardAction({ toggleSelected() }, KeyStroke.getKeyStroke(KeyEvent.VK_SPACE, 0), JComponent.WHEN_FOCUSED)
		if (model.rowCount > 0) table.setRowSelectionInterval(0, 0)
		val all = Severity.entries.toSet()
		actions = DefaultActionGroup(
			Change("Show All", AllIcons.Actions.Selectall, { true }) { filter -> filter.withSinks(model.sinks) { all } },
			Change("Hide All", AllIcons.Actions.Unselectall, { true }) { filter -> filter.withSinks(model.sinks) { emptySet() } },
			Change("Invert", AllIcons.Actions.SwapPanels, { true }) { filter -> filter.withSinks(model.sinks) { all - filter.shown(it) } },
			Change("Show Only This Sink", AllIcons.General.Locate, { table.selectedRowCount == 1 }) { filter -> filter.only(model.sinks[table.selectedRow], model.sinks) },
			Change("Invert This Sink", AllIcons.Actions.Diff, { table.selectedRowCount > 0 }) { filter -> filter.withSinks(table.selectedRows.map { model.sinks[it] }) { all - filter.shown(it) } },
			Separator(), Undo().apply { registerCustomShortcutSet(ActionManager.getInstance().getAction(IdeActions.ACTION_UNDO).shortcutSet, table) })
		val bar = ActionManager.getInstance().createActionToolbar("KenzoSinks", actions, true).apply { targetComponent = table }
		content = BorderLayoutPanel().addToTop(bar.component).addToCenter(ScrollPaneFactory.createScrollPane(table, true)).apply {
			preferredSize = JBUI.size(560, (table.rowCount * 24 + 80).coerceIn(160, 480))
		}
	}

	fun show(under: Component?) {
		val popup = JBPopupFactory.getInstance().createComponentPopupBuilder(content, table).setTitle("Sinks").setRequestFocus(true).setFocusable(true).setResizable(true).setMovable(true).setCancelOnClickOutside(true).createPopup()
		val update = { model.refresh() }
		panel.listeners += update
		com.intellij.openapi.util.Disposer.register(popup) { panel.listeners -= update }
		com.intellij.openapi.util.Disposer.register(panel, popup)
		if (under != null) popup.showUnderneathOf(under) else popup.showInCenterOf(panel)
	}

	private fun toggle(rows: List<Int>) {
		val sinks = rows.map { model.sinks[it] }
		val isHidden = sinks.all { panel.filter.shown(it).isEmpty() }
		change("${if (isHidden) "Show" else "Hide"} ${sinks.singleOrNull()?.let(::nameOf) ?: "${sinks.size} Sinks"}") { filter -> filter.withSinks(sinks) { if (isHidden) Severity.entries.toSet() else emptySet() } }
	}

	fun toggleSelected() {
		val rows = table.selectedRows.toList()
		val column = table.columnModel.selectionModel.leadSelectionIndex
		if (rows.isEmpty()) return
		if (column <= 2) return toggle(rows)
		val level = levels[column - 3]
		val isOn = rows.all { model.getValueAt(it, column) == true }
		change(level, rows.map { model.sinks[it] }, !isOn)
	}

	private fun change(level: Level, sinks: List<String>, isOn: Boolean) = change("${if (isOn) "Show" else "Hide"} ${level.title} in ${sinks.singleOrNull()?.let(::nameOf) ?: "${sinks.size} Sinks"}") { filter ->
		filter.withSinks(sinks) { if (isOn) filter.shown(it) + level.severities else filter.shown(it) - level.severities.toSet() }
	}

	private fun change(name: String, change: (LogFilter) -> LogFilter) {
		panel.filter(name, change)
		table.repaint()
	}

	private fun nameOf(sink: String) = plain(sink).ifEmpty { "(No Sink)" }

	private inner class Model : AbstractTableModel() {
		var sinks = panel.sinks.toList()

		fun refresh() {
			val now = panel.sinks.toList()
			if (now == sinks) return table.repaint()
			val selected = table.selectedRows.map { sinks[it] }
			sinks = now
			fireTableDataChanged()
			for (row in now.indices) if (now[row] in selected) table.addRowSelectionInterval(row, row)
		}

		override fun getRowCount() = sinks.size
		override fun getColumnCount() = 3 + levels.size
		override fun getColumnName(column: Int) = when (column) {
			0 -> ""
			1 -> "Sink"
			2 -> "Lines"
			else -> levels[column - 3].title
		}

		override fun getColumnClass(column: Int): Class<*> = if (column in 1..2) String::class.java else Boolean::class.javaObjectType
		override fun isCellEditable(row: Int, column: Int) = column == 0 || column > 2
		override fun getValueAt(row: Int, column: Int): Any = when (column) {
			0 -> panel.filter.shown(sinks[row]).isNotEmpty()
			1 -> nameOf(sinks[row])
			2 -> panel.counts[sinks[row]]?.sum()?.toString() ?: "0"
			else -> levels[column - 3].severities.all { it in panel.filter.shown(sinks[row]) }
		}

		override fun setValueAt(value: Any?, row: Int, column: Int) {
			val sink = sinks.getOrNull(row) ?: return
			if (column == 0) return toggle(listOf(row))
			change(levels[column - 3], listOf(sink), value == true)
		}
	}

	private inner class AllBox : TableCellRenderer {
		private val box = ThreeStateCheckBox().apply {
			horizontalAlignment = SwingConstants.CENTER
			isOpaque = true
		}

		override fun getTableCellRendererComponent(table: JTable, value: Any?, isSelected: Boolean, hasFocus: Boolean, row: Int, column: Int): Component = box.apply {
			val shown = panel.filter.shown(this@SinksPopup.model.sinks[row]).size
			state = if (shown == 0) ThreeStateCheckBox.State.NOT_SELECTED else if (shown == Severity.entries.size) ThreeStateCheckBox.State.SELECTED else ThreeStateCheckBox.State.DONT_CARE
			background = RenderingUtil.getBackground(table, isSelected)
		}
	}

	private inner class Text : ColoredTableCellRenderer() {
		override fun customizeCellRenderer(table: JTable, value: Any?, selected: Boolean, hasFocus: Boolean, row: Int, column: Int) {
			val isHidden = panel.filter.shown(model.sinks[row]).isEmpty()
			setTextAlign(if (column == 2) SwingConstants.RIGHT else SwingConstants.LEFT)
			append(value.toString(), if (isHidden || column == 2) SimpleTextAttributes.GRAYED_ATTRIBUTES else SimpleTextAttributes.REGULAR_ATTRIBUTES)
		}
	}

	private inner class Undo : DumbAwareAction("Undo", null, AllIcons.Actions.Undo) {
		override fun getActionUpdateThread() = ActionUpdateThread.EDT
		override fun update(e: AnActionEvent) {
			e.presentation.isEnabled = panel.undoName != null
			e.presentation.setText("Undo ${plain(panel.undoName.orEmpty())}".trim(), false)
		}

		override fun actionPerformed(e: AnActionEvent) {
			panel.undo()
			table.repaint()
		}
	}

	private inner class Change(private val name: String, icon: javax.swing.Icon, private val isEnabled: () -> Boolean, private val how: (LogFilter) -> LogFilter) : DumbAwareAction(name, null, icon) {
		override fun getActionUpdateThread() = ActionUpdateThread.EDT
		override fun update(e: AnActionEvent) {
			e.presentation.isEnabled = model.rowCount > 0 && isEnabled()
		}

		override fun actionPerformed(e: AnActionEvent) = change(name, how)
	}
}
