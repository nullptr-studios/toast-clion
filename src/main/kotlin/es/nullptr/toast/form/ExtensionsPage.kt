package es.nullptr.toast.form

import com.intellij.ide.BrowserUtil
import com.intellij.ide.DataManager
import com.intellij.ide.actions.RevealFileAction
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.text.HtmlChunk
import com.intellij.ui.ColoredTableCellRenderer
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.ToolbarDecorator
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.Align
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.Panel
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import es.nullptr.toast.ToastScope
import es.nullptr.toast.view.Lucide
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.nio.file.Path
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JTable
import javax.swing.ListSelectionModel
import javax.swing.table.AbstractTableModel

class ExtensionsPage(private val form: FormFiles, private val isGame: Boolean) : FormPage(KEY, "Extensions") {
	override val files = listOf(form.manifestPath)
	private val path = listOf("dependencies")

	var found: List<ExtensionInfo> = emptyList()
		set(value) {
			field = value
			refresh()
		}

	private var rows: List<ExtensionInfo> = emptyList()

	val names: List<String> get() = rows.map { it.name }

	private fun dependencies() = (form.toml(form.manifestPath)?.get(path) as? List<*>).orEmpty().filterIsInstance<String>().map(::Dependency)
	private val isEditable get() = form.toml(form.manifestPath)?.error == null

	private val hasState get() = ExtensionState.isFine(form.text(ExtensionState.DISABLED), form.text(ExtensionState.FOLDERS))

	private val model = object : AbstractTableModel() {
		override fun getRowCount() = rows.size
		override fun getColumnCount() = COLUMNS.size
		override fun getColumnName(column: Int) = COLUMNS[column]
		override fun getValueAt(row: Int, column: Int): Any = rows[row]
	}

	val table = JBTable(model).apply {
		setShowGrid(false)
		selectionModel.selectionMode = ListSelectionModel.SINGLE_SELECTION
		emptyText.text = "No extensions"
		setDefaultRenderer(Any::class.java, object : ColoredTableCellRenderer() {
			override fun customizeCellRenderer(table: JTable, value: Any?, selected: Boolean, hasFocus: Boolean, row: Int, column: Int) {
				val extension = value as? ExtensionInfo ?: return
				val style = if (extension.isEnabled) SimpleTextAttributes.REGULAR_ATTRIBUTES else SimpleTextAttributes.GRAYED_ATTRIBUTES
				when (column) {
					0 -> {
						icon = Lucide.extension(extension.icon, extension.color, extension.isEnabled)
						append(extension.name, style)
					}
					1 -> append(extension.version, style)
					2 -> append(extension.author, style)
					else -> append(status(extension), if (extension.source == null && extension.dependency?.isUrl == false) SimpleTextAttributes.ERROR_ATTRIBUTES else SimpleTextAttributes.GRAYED_ATTRIBUTES)
				}
			}
		})
		listOf(200, 70, 150, 180).forEachIndexed { i, width -> columnModel.getColumn(i).preferredWidth = JBUI.scale(width) }
		selectionModel.addListSelectionListener { if (!it.valueIsAdjusting) showDetails() }
	}

	private fun status(extension: ExtensionInfo): String = when {
		extension.source == null -> if (extension.dependency?.isUrl != false) "Not downloaded" else "Not found"
		!extension.isEnabled -> "Disabled"
		extension.dependency == null -> "Needed by another"
		extension.isLocal -> "Local folder"
		else -> ""
	}

	private val details = JPanel(BorderLayout())
	private var detailed: ExtensionInfo? = null
	private val selected get() = rows.getOrNull(table.selectedRow)

	override fun create(): JComponent {
		val list = ToolbarDecorator.createDecorator(table).setAddAction { button ->
			val group = DefaultActionGroup(Item("Git Repository…", ::addRepository), Item("Local Folder…", ::addFolder))
			val popup = JBPopupFactory.getInstance().createActionGroupPopup(null, group, DataManager.getInstance().getDataContext(table), JBPopupFactory.ActionSelectionAid.SPEEDSEARCH, true)
			button.preferredPopupPoint?.let(popup::show) ?: popup.showInBestPositionFor(DataManager.getInstance().getDataContext(table))
		}.setAddActionUpdater { isEditable }
			.setRemoveAction { selected?.let(::remove) }.setRemoveActionUpdater { isEditable && selected?.let(::canRemove) == true }
			.setEditAction { selected?.dependency?.let(::edit) }.setEditActionUpdater { isEditable && selected?.dependency?.isUrl == true }
			.disableUpDownActions().createPanel()
		return panel {
			row { label(fullTitle).bold() }
			savedIn(form, files)
			row {
				cell(OnePixelSplitter(true, "es.nullptr.toast.form.extensions", 0.6f).apply {
					firstComponent = list
					secondComponent = details
				}).align(Align.FILL)
			}.resizableRow()
		}.apply { border = JBUI.Borders.empty(8, 20, 20, 20) }
	}

	private fun showDetails() {
		if (selected == detailed && details.componentCount > 0) return
		detailed = selected
		details.removeAll()
		val extension = selected
		if (extension != null) details.add(panel {
			fun Panel.line(name: String, text: String) {
				if (text.isNotEmpty()) row("$name:") { cell(JBLabel(text).setCopyable(true)) }
			}
			if (extension.description.isNotEmpty()) row { text(HtmlChunk.text(extension.description).toString()) }
			row {
				checkBox("Enabled").enabled(canToggle(extension)).applyToComponent {
					isSelected = extension.isEnabled
					addActionListener { setEnabled(extension, isSelected) }
				}
				if (canUseFolder(extension)) link("Use Local Folder…") { chooseFolder("Select ${extension.name}")?.let { useFolder(extension, it) } }
				if (canUseRepository(extension)) link("Use Repository") { useRepository(extension) }
			}
			line("Id", extension.id)
			if (extension.url.isNotEmpty()) row("Repository:") { if (extension.url.startsWith("http")) link(extension.url) { BrowserUtil.browse(extension.url) } else label(extension.url) }
			if (extension.isLocal || extension.source != null) (extension.source ?: extension.dependency?.folder(folder() ?: Path.of("")))?.let { source ->
				row("Folder:") { if (extension.source != null) link(source.toString()) { RevealFileAction.openDirectory(source) } else label(source.toString()) }
			}
			if (extension.dependency?.isUrl == true) line("Requested version", extension.dependency.version.ifEmpty { "Latest" })
			line("Commit", extension.commit)
			line("Icon", extension.icon)
		}.apply { border = JBUI.Borders.emptyTop(12) }, BorderLayout.NORTH)
		details.revalidate()
		details.repaint()
	}

	private fun folder(): Path? = form.manifest.parent?.let { it.fileSystem.getNioPath(it) }

	private inner class Item(text: String, private val action: () -> Unit) : DumbAwareAction(text) {
		override fun getActionUpdateThread() = ActionUpdateThread.EDT
		override fun actionPerformed(e: AnActionEvent) = action()
	}

	private fun change(name: String, new: List<Dependency>) {
		form.change(form.manifestPath, name, Any()) { toml -> toml.setList(path, new.map { it.text }, true) { TomlText.quote(it as String, false) } }
	}

	fun add(new: Dependency) {
		val all = dependencies()
		if (all.none { isSame(it, new) }) change("Add Extension", all + new)
	}

	fun canRemove(extension: ExtensionInfo) = extension.dependency != null && extension.id != ExtensionState.EDITOR

	fun remove(extension: ExtensionInfo) {
		if (canRemove(extension)) change("Remove ${extension.name}", dependencies() - extension.dependency!!)
	}

	fun canToggle(extension: ExtensionInfo) = extension.id.isNotEmpty() && extension.id != ExtensionState.EDITOR && hasState

	fun setEnabled(extension: ExtensionInfo, isEnabled: Boolean) {
		if (canToggle(extension)) form.rewrite(ExtensionState.DISABLED, "${if (isEnabled) "Enable" else "Disable"} ${extension.name}") { ExtensionState.setEnabled(it, extension.id, isEnabled) }
	}

	fun canUseFolder(extension: ExtensionInfo) = extension.url.isNotEmpty() && extension.id.isNotEmpty() && !extension.isLocal && hasState
	fun canUseRepository(extension: ExtensionInfo) = extension.url.isNotEmpty() && extension.id.isNotEmpty() && extension.isLocal && hasState

	fun useFolder(extension: ExtensionInfo, folder: Path) = lookIn(folder) { id ->
		if (id != extension.id) Messages.showErrorDialog(form.project, "$folder has ${if (id == null) "no .toast file with an id" else "the extension $id"}, not ${extension.id}.", "Can't Use Folder")
		else form.rewrite(ExtensionState.FOLDERS, "Use Local Folder") { ExtensionState.setFolder(it, extension.id, folder.toString().replace('\\', '/')) }
	}

	fun useRepository(extension: ExtensionInfo) = form.rewrite(ExtensionState.FOLDERS, "Use Repository") { ExtensionState.setFolder(it, extension.id, null) }

	private fun lookIn(folder: Path, action: (String?) -> Unit) {
		val modality = ModalityState.defaultModalityState().asContextElement()
		ToastScope.of(form.project).launch(Dispatchers.IO) {
			val id = ExtensionFinder.manifestIn(folder)?.let { ExtensionFinder.manifest(form.project, it) }?.id?.ifEmpty { null }
			withContext(Dispatchers.EDT + modality) { if (form.manifest.isValid) action(id) }
		}
	}

	private fun isSame(a: Dependency, b: Dependency) = if (a.isUrl) b.isUrl && ExtensionFinder.normalize(a.url) == ExtensionFinder.normalize(b.url) else a.text.replace('\\', '/').trimEnd('/') == b.text.replace('\\', '/').trimEnd('/')

	private fun addRepository() {
		val dialog = RepositoryDialog(null, dependencies())
		if (dialog.showAndGet()) add(dialog.result)
	}

	private fun edit(old: Dependency) {
		val dialog = RepositoryDialog(old, dependencies() - old)
		if (dialog.showAndGet()) replace(old, dialog.result)
	}

	fun replace(old: Dependency, new: Dependency) = change("Change Extension", dependencies().map { if (it == old) new else it })

	private fun chooseFolder(title: String): Path? {
		val descriptor = FileChooserDescriptorFactory.createSingleFolderDescriptor().withTitle(title).withDescription("The folder with the .toast file of the extension")
		return FileChooser.chooseFile(descriptor, form.project, null)?.toNioPath()
	}

	private fun addFolder() {
		chooseFolder("Select Extension")?.let(::addFolder)
	}

	fun addFolder(folder: Path) = lookIn(folder) { id ->
		if (id == null) Messages.showErrorDialog(form.project, "$folder has no .toast file with an id.", "Can't Add Extension")
		else add(Dependency(relative(folder)))
	}

	private fun relative(chosen: Path): String = try {
		folder()?.relativize(chosen)
	} catch (_: IllegalArgumentException) {
		null
	}.let { it ?: chosen }.toString().replace('\\', '/').ifEmpty { "." }

	private inner class RepositoryDialog(old: Dependency?, private val others: List<Dependency>) : DialogWrapper(form.project) {
		private val url = JBTextField(old?.url.orEmpty(), 40)
		private val version = JBTextField(old?.version.orEmpty(), 20).apply { emptyText.text = "Latest" }
		val result get() = Dependency.of(url.text, version.text)

		init {
			title = if (old == null) "Add Extension" else "Change Extension"
			init()
		}

		override fun createCenterPanel() = panel {
			row("Git URL:") { cell(url).align(AlignX.FILL).applyToComponent { toolTipText = "https or ssh" } }
			row("Version:") { cell(version).applyToComponent { toolTipText = "A tag, a branch, or empty for the latest version" } }
		}

		override fun getPreferredFocusedComponent() = url
		override fun doValidate(): ValidationInfo? = when {
			!Dependency(url.text).isUrl || url.text.trim().any { it.isWhitespace() } -> ValidationInfo("Enter an address such as https://github.com/studio/extension", url)
			version.text.trim().any { it.isWhitespace() } -> ValidationInfo("A version has no spaces", version)
			others.any { isSame(it, result) } -> ValidationInfo("The project has this extension already", url)
			else -> null
		}
	}

	override fun refresh() {
		val wanted = dependencies()
		val disabled = form.text(ExtensionState.DISABLED)?.let(ExtensionState::disabled)
		val new = (wanted.map { dependency -> found.find { it.dependency == dependency } ?: ExtensionInfo(dependency, "", dependency.url.ifEmpty { dependency.text }.trimEnd('/').substringAfterLast('/').removeSuffix(".git"), "", "", "", "", "", "", null, null, !dependency.isUrl, dependency.url, "", true) }
			.sortedBy { it.name.lowercase() } + found.filter { it.dependency == null }.sortedBy { it.name.lowercase() })
			.map { if (disabled == null || it.id.isEmpty()) it else it.copy(isEnabled = it.id !in disabled) }
		if (new == rows) return
		val old = selected?.let { it.dependency?.text ?: it.id }
		rows = new
		model.fireTableDataChanged()
		val row = rows.indexOfFirst { (it.dependency?.text ?: it.id) == old }.takeIf { it >= 0 } ?: 0
		if (rows.isNotEmpty()) table.setRowSelectionInterval(row, row)
		showDetails()
	}

	override fun filter(text: String) = text.isBlank() || "extensions dependencies".contains(text.trim(), true) || rows.any { it.name.contains(text.trim(), true) }

	companion object {
		const val KEY = "extensions"
		private val COLUMNS = listOf("Name", "Version", "Author", "Status")
	}
}
