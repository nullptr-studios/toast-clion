package es.nullptr.toast.form

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.ui.DialogPanel
import com.intellij.openapi.ui.MessageType
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.popup.Balloon
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.text.HtmlChunk
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.ActionLink
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.BottomGap
import com.intellij.ui.dsl.builder.CollapsibleRow
import com.intellij.ui.dsl.builder.Panel
import com.intellij.ui.dsl.builder.Row
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.event.MouseEvent
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.ScrollPaneConstants

abstract class FormPage(val key: String, val title: String, val parent: FormPage? = null) {
	val component: JComponent by lazy { create().also { refresh() } }

	abstract val files: List<String>

	protected abstract fun create(): JComponent

	abstract fun refresh()

	abstract fun filter(text: String): Boolean

	val fullTitle: String get() = if (parent == null) title else "${parent.title} › $title"
}

class FormSection(val key: String, val title: String, val normal: List<FormRow>, val advanced: List<FormRow> = emptyList(), val debug: List<FormRow> = emptyList(), val table: JComponent? = null, val onRefresh: () -> Unit = {}) {
	val rows: List<FormRow> get() = normal + advanced + debug
}

class SettingsPage(key: String, title: String, private val form: FormFiles, parent: FormPage?, private val settings: List<Setting>, private val more: List<String> = emptyList(), private val everything: List<SettingValue> = emptyList(), make: () -> List<FormSection>) : FormPage(key, title, parent) {
	private class Part(val row: Row, val rows: List<FormRow>, val fold: CollapsibleRow?)

	private val sections by lazy(make)
	private val rows get() = sections.flatMap { it.rows }
	private val parts = ArrayList<Part>()

	val allRows: List<FormRow> get() = rows
	private val folds = PropertiesComponent.getInstance(form.project)
	private var isFiltered = false
	private lateinit var reset: ActionLink
	private lateinit var resetAll: ActionLink

	override val files get() = (more + rows.map { it.value.file }).distinct()

	override fun create(): JComponent {
		val content: DialogPanel = panel {
			row {
				label(fullTitle).bold()
				reset = link("Restore Defaults") {
					form.together("Restore Defaults") { rows.forEach { if (it.value.isChanged) it.value.reset(null) } }
				}.component
				resetAll = link("Restore All Defaults…") {
					val message = "The settings of every page go back to their defaults, also the ones of this computer. What the .toast says stays."
					if (Messages.showOkCancelDialog(form.project, message, "Restore All Defaults?", "Restore", Messages.getCancelButton(), null) == Messages.OK) restoreAll()
				}.component
			}
			savedIn(form, files)
			if (sections.isEmpty()) row { comment("Nothing declared here yet. The editor's own settings come with the first time it opens the project.") }
			for (section in sections) {
				val group = group(section.title) {
					section.table?.let { row { cell(it).align(AlignX.FILL) } }
					for (row in section.normal) row.addTo(this)
					fold(section, "Advanced", section.advanced, false)
					fold(section, "Debug", section.debug, true)
				}
				parts += Part(group, section.rows, null)
			}
		}
		content.border = JBUI.Borders.empty(8, 20, 20, 20)
		val holder = JPanel(BorderLayout()).apply { add(content, BorderLayout.NORTH) }
		return ScrollPaneFactory.createScrollPane(holder, true).apply {
			horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_AS_NEEDED
			verticalScrollBar.unitIncrement = JBUI.scale(16)
		}
	}

	private fun Panel.fold(section: FormSection, name: String, rows: List<FormRow>, isOpen: Boolean) {
		if (rows.isEmpty()) return
		val id = "es.nullptr.toast.form.fold.${section.key}.$name"
		val group = collapsibleGroup(name) { for (row in rows) row.addTo(this) }
		group.expanded = folds.getBoolean(id, isOpen)
		group.addExpandedListener { if (!isFiltered) folds.setValue(id, it, isOpen) }
		parts += Part(group, rows, group)
	}

	fun restoreAll() = form.together("Restore All Defaults") { everything.forEach { it.reset(null) } }

	override fun refresh() {
		if (!::reset.isInitialized) return
		val broken = files.associateWith { form.toml(it)?.error != null }
		for (section in sections) section.onRefresh()
		for (row in rows) row.refresh(broken[row.value.file] != true)
		reset.isVisible = rows.any { it.value.isChanged } && broken.values.none { it }
		resetAll.isVisible = everything.any { it.raw != null }
	}

	override fun filter(text: String): Boolean {
		val isWhole = title.contains(text.trim(), true)
		if (!::reset.isInitialized) return isWhole || settings.any { FormRow.matches(it, text) } || key == SettingPages.PROJECT && rows.any { it.matches(text) }
		val matching = rows.filter { isWhole || it.matches(text) }.toSet()
		val all = matching.isEmpty()
		isFiltered = true
		for (row in rows) row.show(all || row in matching)
		for (part in parts) {
			part.row.visible(all || part.rows.any { it in matching } || isWhole)
			if (part.fold != null && text.isNotBlank() && part.rows.any { it in matching }) part.fold.expanded = true
		}
		for (part in parts) part.fold?.let { if (!it.expanded) it.expanded = false }
		isFiltered = false
		return matching.isNotEmpty()
	}
}

internal fun Panel.savedIn(form: FormFiles, files: List<String>) {
	if (files.isEmpty()) return
	row {
		comment("Saved in " + files.joinToString(" and ") { HtmlChunk.link(it, it).toString() }) { event ->
			val path = event.description
			val file = form.manifest.parent?.findFileByRelativePath(path)
			when {
				file == form.manifest -> FileEditorManager.getInstance(form.project).openTextEditor(OpenFileDescriptor(form.project, file), true)
				file != null -> FileEditorManager.getInstance(form.project).openFile(file, true)
				else -> (event.inputEvent as? MouseEvent)?.let { mouse ->
					JBPopupFactory.getInstance().createHtmlTextBalloonBuilder("$path is made when something here isn't the default", MessageType.INFO, null).createBalloon().show(RelativePoint(mouse), Balloon.Position.below)
				}
			}
		}
	}.bottomGap(BottomGap.SMALL)
}
