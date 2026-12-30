package es.nullptr.toast.logs

import com.intellij.icons.AllIcons
import com.intellij.openapi.editor.colors.CodeInsightColors
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.util.text.StringUtil
import com.intellij.execution.process.ConsoleHighlighter
import com.intellij.ui.ColoredTableCellRenderer
import com.intellij.ui.JBColor
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.TableSpeedSearch
import com.intellij.ui.components.JBScrollBar
import com.intellij.ui.stripe.ErrorStripe
import com.intellij.ui.stripe.ErrorStripePainter
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.EmptyIcon
import com.intellij.util.ui.JBUI
import java.awt.Color
import java.awt.Point
import java.awt.event.KeyEvent
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JScrollPane
import javax.swing.JTable
import javax.swing.KeyStroke
import javax.swing.ListSelectionModel
import javax.swing.table.AbstractTableModel
import javax.swing.table.TableColumn

val Severity.icon: Icon
	get() = when (this) {
		Severity.TRACE -> AllIcons.General.Note
		Severity.INFO -> AllIcons.General.Information
		Severity.WARNING -> AllIcons.General.Warning
		Severity.ERROR, Severity.CRITICAL -> AllIcons.General.Error
	}

val Severity.title: String get() = StringUtil.capitalize(name.lowercase())

enum class LogColumn(val title: String, val width: Int) { SEVERITY("Severity", 90), TIME("Time", 95), SINK("Sink", 100), SOURCE("Source", 170), MESSAGE("Message", 800) }

class LogTable(private val panel: LogPanel) : JBTable() {
	val folds = Folds()

	var lines = ArrayList<LogEntry>()
		private set

	private val errors = ArrayList<Int>()
	private val stripe = ErrorStripePainter(true)
	private val content = Model()

	private val widths = LogColumn.entries.associateWith { JBUI.scale(it.width) }.toMutableMap()

	init {
		autoCreateColumnsFromModel = false
		model = content
		setShowGrid(false)
		selectionModel.selectionMode = ListSelectionModel.MULTIPLE_INTERVAL_SELECTION
		autoResizeMode = AUTO_RESIZE_LAST_COLUMN
		tableHeader.reorderingAllowed = false
		setDefaultRenderer(Any::class.java, Renderer())
		showColumns(LogColumn.entries)
		TableSpeedSearch.installOn(this) { value, cell -> if (convertColumnIndexToModel(cell.column) == LogColumn.MESSAGE.ordinal) (value as? LogEntry)?.message else null }
		val keys = getInputMap(WHEN_ANCESTOR_OF_FOCUSED_COMPONENT)
		keys.put(KeyStroke.getKeyStroke(KeyEvent.VK_HOME, 0), "selectFirstRow")
		keys.put(KeyStroke.getKeyStroke(KeyEvent.VK_END, 0), "selectLastRow")
	}

	fun showColumns(shown: Collection<LogColumn>) {
		for (column in columnModel.columns) widths[LogColumn.entries[column.modelIndex]] = column.preferredWidth
		while (columnModel.columnCount > 0) removeColumn(columnModel.getColumn(0))
		for (each in LogColumn.entries) if (each in shown || each == LogColumn.MESSAGE) addColumn(TableColumn(each.ordinal, widths.getValue(each)).apply { headerValue = each.title })
	}

	override fun doLayout() {
		if (tableHeader?.resizingColumn == null && columnCount > 0) {
			val columns = columnModel.columns.toList()
			columns.last().preferredWidth = maxOf(width - columns.dropLast(1).sumOf { it.preferredWidth }, JBUI.scale(100))
		}
		super.doLayout()
	}

	fun fitSinks(names: Collection<String>) {
		val column = columnModel.columns.toList().find { it.modelIndex == LogColumn.SINK.ordinal } ?: return
		val metrics = getFontMetrics(font)
		val width = names.maxOfOrNull { metrics.stringWidth(it.take(24)) } ?: return
		column.preferredWidth = maxOf(column.preferredWidth, width + JBUI.scale(16))
	}

	fun markErrors(pane: JScrollPane) = (pane.verticalScrollBar as JComponent).putClientProperty(JBScrollBar.TRACK, stripe)

	fun lineAt(row: Int): LogEntry? = if (row in 0 until folds.rows) lines.getOrNull(folds.at(row).position) else null

	fun replace(entries: List<LogEntry>) {
		lines = ArrayList(entries)
		folds.reset(lines)
		errors.clear()
		lines.forEachIndexed { i, each -> if (each.severity >= Severity.ERROR) errors += i }
		content.fireTableDataChanged()
		mark(0)
	}

	fun append(entries: List<LogEntry>) {
		if (entries.isEmpty()) return
		val before = folds.rows
		for (entry in entries) {
			if (entry.severity >= Severity.ERROR) errors += lines.size
			lines += entry
			folds.add(entry)
		}
		if (before > 0) content.fireTableRowsUpdated(before - 1, before - 1)
		if (folds.rows > before) content.fireTableRowsInserted(before, folds.rows - 1)
		mark(maxOf(before - 1, 0))
	}

	fun refold(change: Folds.() -> Unit) {
		val position = if (selectedRow in 0 until folds.rows) folds.at(selectedRow).position else -1
		folds.change()
		content.fireTableDataChanged()
		if (position >= 0) folds.rowOf(position).let { setRowSelectionInterval(it, it) }
		mark(0)
	}

	private fun mark(from: Int) {
		if (from == 0) stripe.clear()
		stripe.setErrorStripeCount(folds.rows)
		val scheme = EditorColorsManager.getInstance().globalScheme
		val error = scheme.getAttributes(CodeInsightColors.ERRORS_ATTRIBUTES)?.errorStripeColor ?: JBColor.RED
		val warning = scheme.getAttributes(CodeInsightColors.WARNINGS_ATTRIBUTES)?.errorStripeColor ?: JBColor.YELLOW
		for (row in from until folds.rows) {
			val severity = lineAt(row)?.severity ?: continue
			if (severity >= Severity.WARNING) stripe.addErrorStripe(row, ErrorStripe.create(if (severity == Severity.WARNING) warning else error, severity.ordinal))
		}
	}

	fun nextError(from: Int, isForward: Boolean): Int {
		val found = errors.binarySearch(from)
		return if (isForward) errors.getOrElse(if (found >= 0) found + 1 else -found - 1) { -1 } else errors.getOrElse(if (found >= 0) found - 1 else -found - 2) { -1 }
	}

	fun isArrow(point: Point): Boolean {
		val row = rowAtPoint(point)
		val column = columnAtPoint(point)
		if (row < 0 || column < 0 || convertColumnIndexToModel(column) != LogColumn.MESSAGE.ordinal) return false
		return folds.at(row).let { it.count > 1 && it.offset == 0 } && point.x - getCellRect(row, column, false).x < JBUI.scale(22)
	}

	private inner class Model : AbstractTableModel() {
		override fun getRowCount() = folds.rows
		override fun getColumnCount() = LogColumn.entries.size
		override fun getColumnName(column: Int) = LogColumn.entries[column].title
		override fun getValueAt(row: Int, column: Int): Any = lineAt(row) ?: ""
	}

	private inner class Renderer : ColoredTableCellRenderer() {
		init {
			setFocusBorderAroundIcon(true)
		}

		override fun customizeCellRenderer(table: JTable, value: Any?, selected: Boolean, hasFocus: Boolean, row: Int, column: Int) {
			val entry = value as? LogEntry ?: return
			when (LogColumn.entries[table.convertColumnIndexToModel(column)]) {
				LogColumn.SEVERITY -> {
					icon = entry.severity.icon
					append(entry.severity.title, colors(entry.severity))
				}
				LogColumn.TIME -> panel.timeOf(entry).let { marked(it, SimpleTextAttributes.GRAYED_ATTRIBUTES, if (panel.settings.isRelative) emptyList() else panel.filter.marks(it, LogQuery.Field.TIME)) }
				LogColumn.SINK -> marked(entry.sink, SimpleTextAttributes.REGULAR_ATTRIBUTES, panel.filter.marks(entry.sink, LogQuery.Field.SINK))
				LogColumn.SOURCE -> entry.location.substringAfterLast('/').substringAfterLast('\\').let { marked(it, SimpleTextAttributes.GRAYED_ATTRIBUTES, panel.filter.marks(it, LogQuery.Field.FILE)) }
				LogColumn.MESSAGE -> message(entry, folds.at(row))
			}
		}

		private fun message(entry: LogEntry, place: Folds.Row) {
			if (folds.isOn) icon = when {
				place.count == 1 -> EmptyIcon.ICON_16
				place.offset > 0 -> EmptyIcon.create(28, 16)
				place.isFolded -> AllIcons.General.ArrowRight
				else -> AllIcons.General.ArrowDown
			}
			if (place.count > 1 && place.offset == 0) append("${place.count}\u00d7 ", SimpleTextAttributes.GRAYED_ATTRIBUTES)
			val end = entry.message.indexOf('\n').let { if (it < 0) entry.message.length else it }
			val line = entry.message.substring(0, minOf(end, LONGEST)).trimEnd('\r').replace('\t', ' ')
			marked(line, colors(entry.severity), panel.filter.marks(line, LogQuery.Field.MESSAGE))
			if (line.length < entry.message.length || entry.details.isNotEmpty()) append(" \u2026", SimpleTextAttributes.GRAYED_ATTRIBUTES)
		}

		private fun marked(text: String, attributes: SimpleTextAttributes, marks: List<IntRange>) {
			var at = 0
			for (mark in marks) {
				if (mark.first > at) append(text.substring(at, mark.first), attributes)
				append(text.substring(mark), attributes.derive(attributes.style or SimpleTextAttributes.STYLE_SEARCH_MATCH, null, null, null))
				at = mark.last + 1
			}
			if (at < text.length) append(text.substring(at), attributes)
		}
	}

	companion object {
		private const val LONGEST = 500

		private fun console(key: com.intellij.openapi.editor.colors.TextAttributesKey, other: Color) = EditorColorsManager.getInstance().globalScheme.getAttributes(key)?.foregroundColor ?: other

		fun colors(severity: Severity): SimpleTextAttributes = when (severity) {
			Severity.TRACE -> SimpleTextAttributes.GRAYED_ATTRIBUTES
			Severity.INFO -> SimpleTextAttributes.REGULAR_ATTRIBUTES
			Severity.WARNING -> SimpleTextAttributes(SimpleTextAttributes.STYLE_PLAIN, console(ConsoleHighlighter.YELLOW, JBColor.ORANGE))
			Severity.ERROR, Severity.CRITICAL -> SimpleTextAttributes(SimpleTextAttributes.STYLE_PLAIN, console(com.intellij.execution.ui.ConsoleViewContentType.LOG_ERROR_OUTPUT_KEY, JBColor.RED))
		}
	}
}
