package es.nullptr.toast.form

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.ui.ColorChooserService
import com.intellij.ui.ColorUtil
import com.intellij.ui.ColoredTableCellRenderer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.ToolbarDecorator
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.picker.ColorListener
import com.intellij.ui.table.JBTable
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.ColorIcon
import com.intellij.util.ui.JBUI
import es.nullptr.toast.assets.AssetIndex
import es.nullptr.toast.assets.Uid
import es.nullptr.toast.project.FlatToml
import java.awt.Color
import java.awt.Cursor
import java.awt.Point
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.io.IOException
import javax.swing.DefaultCellEditor
import javax.swing.JComponent
import javax.swing.JTable
import javax.swing.JTextField
import javax.swing.ListSelectionModel
import javax.swing.table.AbstractTableModel

data class AssetTag(val id: String, val name: String, val color: Color)

class TagsTable(private val form: FormFiles, private val parent: Disposable) {
	var tags: List<AssetTag> = emptyList()
		private set
	private var uses: Map<String, Int> = emptyMap()
	private val toml get() = form.toml(FILE)
	private val isEditable get() = toml.let { it == null || it.error == null && it[PATH] == null }

	private val model = object : AbstractTableModel() {
		override fun getRowCount() = tags.size
		override fun getColumnCount() = 3
		override fun getColumnName(column: Int) = listOf("Color", "Name", "Assets")[column]
		override fun isCellEditable(row: Int, column: Int) = column == 1 && isEditable
		override fun getValueAt(row: Int, column: Int): Any = if (column == 1) tags[row].name else tags[row]
		override fun setValueAt(value: Any?, row: Int, column: Int) {
			tags.getOrNull(row)?.takeIf { it.name != value.toString().trim() && value.toString().isNotBlank() }?.let { rename(it.id, value.toString().trim()) }
		}
	}

	val table = JBTable(model).apply {
		setShowGrid(false)
		visibleRowCount = 5
		emptyText.text = "No tags yet"
		selectionModel.selectionMode = ListSelectionModel.SINGLE_SELECTION
		putClientProperty("terminateEditOnFocusLost", true)
		setDefaultEditor(Any::class.java, DefaultCellEditor(JTextField()))
		setDefaultRenderer(Any::class.java, object : ColoredTableCellRenderer() {
			override fun customizeCellRenderer(table: JTable, value: Any?, selected: Boolean, hasFocus: Boolean, row: Int, column: Int) {
				val tag = tags.getOrNull(row) ?: return
				when (column) {
					0 -> icon = ColorIcon(JBUI.scale(14), tag.color)
					1 -> append(tag.name)
					else -> append("${uses[tag.id] ?: 0}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
				}
			}
		})
		for (i in listOf(0, 2)) columnModel.getColumn(i).apply { preferredWidth = JBUI.scale(60); maxWidth = JBUI.scale(60) }
		val mouse = object : MouseAdapter() {
			private fun isColor(e: MouseEvent) = isEditable && columnAtPoint(e.point) == 0 && rowAtPoint(e.point) >= 0
			override fun mouseClicked(e: MouseEvent) {
				if (isColor(e) && e.button == MouseEvent.BUTTON1) pickColor(rowAtPoint(e.point))
			}
			override fun mouseMoved(e: MouseEvent) {
				cursor = if (isColor(e)) Cursor.getPredefinedCursor(Cursor.HAND_CURSOR) else null
			}
		}
		addMouseListener(mouse)
		addMouseMotionListener(mouse)
	}

	val component: JComponent = ToolbarDecorator.createDecorator(table)
		.setAddAction { add() }.setAddActionUpdater { isEditable }
		.setRemoveAction { selected?.let(::remove) }.setRemoveActionUpdater { isEditable && selected != null }
		.setMoveUpAction { selected?.let { move(it, -1) } }.setMoveUpActionUpdater { isEditable && table.selectedRow > 0 }
		.setMoveDownAction { selected?.let { move(it, 1) } }.setMoveDownActionUpdater { isEditable && table.selectedRow in 0 until tags.size - 1 }
		.createPanel()

	private val selected get() = tags.getOrNull(table.selectedRow)

	val names: List<String> get() = tags.map { it.name }

	fun refresh() {
		val new = toml?.let(::read).orEmpty()
		if (new == tags) return
		val hadIds = tags.map { it.id }.toSet()
		val old = selected?.id
		table.cellEditor?.cancelCellEditing()
		tags = new
		model.fireTableDataChanged()
		val row = tags.indexOfFirst { it.id == (tags.singleOrNull { tag -> tag.id !in hadIds }?.id ?: old) }
		if (row >= 0) table.setRowSelectionInterval(row, row)
		count()
	}

	private fun read(toml: TomlText): List<AssetTag> = toml.tables(PATH).mapNotNull { table ->
		fun text(key: String) = toml.inTable(table, key) as? String
		AssetTag(text("id")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null, text("name").orEmpty(), color(text("color")))
	}.distinctBy { it.id }

	private fun color(text: String?): Color = try {
		text?.let { ColorUtil.fromHex(if (it.length == 9) "#" + it.drop(3) else it) } ?: Color.GRAY
	} catch (_: IllegalArgumentException) {
		Color.GRAY
	}

	private fun change(name: String, group: Any?, edits: (TomlText) -> List<TextEdit>) = form.change(FILE, name, group, edits = edits)

	private fun edit(id: String, key: String, value: String, name: String, group: Any?) = change(name, group) { toml ->
		toml.tables(PATH).find { toml.inTable(it, "id") == id }?.let { listOf(toml.setInTable(it, key, TomlText.quote(value, true))) }.orEmpty()
	}

	fun rename(id: String, name: String) = edit(id, "name", name, "Rename Tag", Any())

	fun add() {
		val names = tags.map { it.name.lowercase() }
		val name = (listOf("New Tag") + (2..tags.size + 2).map { "New Tag $it" }).first { it.lowercase() !in names }
		val color = COLORS[tags.size % COLORS.size]
		change("Add Tag", Any()) { it.addTable(PATH, listOf("id" to Uid.random(), "name" to name, "color" to color).map { (key, value) -> key to TomlText.quote(value, true) }) }
	}

	fun move(tag: AssetTag, by: Int) {
		change("Move Tag", Any()) { toml ->
			val tables = toml.tables(PATH)
			val from = tables.indexOfFirst { toml.inTable(it, "id") == tag.id }
			if (from < 0 || from + by !in tables.indices) emptyList() else toml.swapTables(tables[from], tables[from + by])
		}
	}

	private fun pickColor(row: Int) {
		val tag = tags.getOrNull(row) ?: return
		val cell = table.getCellRect(row, 0, false)
		val group = Any()
		ColorChooserService.getInstance().showPopup(form.project, tag.color, ColorListener { color, _ -> edit(tag.id, "color", "#" + ColorUtil.toHex(color), "Change Color of Tag", group) }, RelativePoint(table, Point(cell.x, cell.y + cell.height)))
	}

	private fun count() {
		ReadAction.nonBlocking<Map<String, Int>> { metas().flatMap { it.second }.groupingBy { it }.eachCount() }.inSmartMode(form.project).expireWith(parent).coalesceBy(this, "count")
			.finishOnUiThread(ModalityState.any()) {
				uses = it
				table.repaint()
			}.submit(AppExecutorUtil.getAppExecutorService())
	}

	private fun metas() = AssetIndex.of(form.project).all.asSequence().mapNotNull { asset ->
		val text = try {
			FileDocumentManager.getInstance().getCachedDocument(asset.meta)?.text ?: VfsUtilCore.loadText(asset.meta)
		} catch (_: IOException) {
			return@mapNotNull null
		}
		if ("tags" in text) FlatToml.parse(text)?.strings("tags")?.let { asset.meta to it } else null
	}

	fun remove(tag: AssetTag) {
		if (DumbService.isDumb(form.project)) return Messages.showInfoMessage(form.project, "Which assets use the tag isn't known until indexing is done. Try again then.", "Remove Tag")
		ReadAction.nonBlocking<List<Document>> { metas().filter { tag.id in it.second }.mapNotNull { FileDocumentManager.getInstance().getDocument(it.first) }.toList() }.inSmartMode(form.project).expireWith(parent)
			.finishOnUiThread(ModalityState.defaultModalityState()) { metas ->
				val usage = when (metas.size) {
					0 -> "No assets use it."
					1 -> "It will be removed from 1 asset."
					else -> "It will be removed from ${metas.size} assets."
				}
				if (Messages.showOkCancelDialog(form.project, usage, "Remove Tag \"${tag.name}\"?", "Remove", Messages.getCancelButton(), null) == Messages.OK) remove(tag, metas)
			}.submit(AppExecutorUtil.getAppExecutorService())
	}

	private fun remove(tag: AssetTag, metas: List<Document>) {
		val key = listOf("tags")
		form.change(FILE, "Remove Tag", Any(), metas.map { document ->
			document to { toml: TomlText ->
				val rest = (toml[key] as? List<*>).orEmpty().filterNotNull() - tag.id
				if (rest.isEmpty()) toml.remove(key) else toml.setList(key, rest) { TomlText.quote(it.toString(), false) }
			}
		}) { toml -> toml.tables(PATH).find { toml.inTable(it, "id") == tag.id }?.let(toml::removeTable).orEmpty() }
	}

	companion object {
		const val FILE = "config/editor.toml"
		private val PATH = listOf("asset_browser", "tags")
		private val COLORS = listOf("#db5c5c", "#5fad65", "#548af7", "#a571e6", "#e08855", "#d6ae58", "#24a394", "#bcae8e")
	}
}
