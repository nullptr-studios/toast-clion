package es.nullptr.toast.form

import com.intellij.icons.AllIcons
import com.intellij.ide.dnd.DnDEvent
import com.intellij.ide.dnd.DnDSupport
import com.intellij.ide.dnd.FileCopyPasteUtil
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.Separator
import com.intellij.openapi.actionSystem.impl.ActionButton
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.MessageType
import com.intellij.openapi.ui.popup.Balloon
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileContentChangeEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.ide.projectView.ProjectView
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.awt.RelativeRectangle
import com.intellij.ui.dsl.builder.DslComponentProperty
import com.intellij.ui.dsl.builder.VerticalComponentGap
import com.intellij.ui.dsl.gridLayout.UnscaledGaps
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.TextTransferable
import es.nullptr.toast.assets.Asset
import es.nullptr.toast.assets.AssetIndex
import es.nullptr.toast.assets.MetaFile
import es.nullptr.toast.assets.Uid
import es.nullptr.toast.project.ToastProject
import es.nullptr.toast.view.FileIcons
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.datatransfer.DataFlavor
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.DefaultComboBoxModel
import javax.swing.Icon
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.KeyStroke

class AssetBox(private val project: Project, private val type: String, parent: Disposable, private val identify: (Asset) -> String = Asset::uri) : JPanel(BorderLayout(JBUI.scale(2), 0)) {
	private sealed interface Shown {
		data object Nothing : Shown
		class Found(val name: String, val uri: String, val icon: Icon?, val file: VirtualFile) : Shown
		class Missing(val text: String) : Shown

		class Unknown(val text: String) : Shown
	}

	private class Choice(val asset: Asset?, val icon: Icon?)

	var value: String = ""
		set(value) {
			if (field == value) return
			field = value
			shown = if (value.isEmpty()) Shown.Nothing else Shown.Unknown(value)
			refresh()
		}

	var onChange: (String) -> Unit = {}

	private var shown: Shown = Shown.Nothing
		set(value) {
			field = value
			combo.repaint()
			toolTipText = when (value) {
				is Shown.Found -> value.uri
				is Shown.Missing -> "There's no asset ${value.text}"
				is Shown.Unknown -> value.text
				Shown.Nothing -> null
			}
			accessibleContext?.accessibleDescription = toolTipText
		}

	val isMissing: Boolean get() = shown is Shown.Missing
	val isFound: Boolean get() = shown is Shown.Found

	private val typeName = type.replace('_', ' ').ifEmpty { "asset" }

	private val combo = object : ComboBox<Any>(DefaultComboBoxModel(arrayOf<Any>(Unit))) {
		override fun contains(x: Int, y: Int) = false
		override fun processKeyBinding(ks: KeyStroke, e: KeyEvent, condition: Int, pressed: Boolean): Boolean {
			if (condition != WHEN_FOCUSED && condition != WHEN_ANCESTOR_OF_FOCUSED_COMPONENT || !isEnabled) return super.processKeyBinding(ks, e, condition, pressed)
			if (e.id != KeyEvent.KEY_PRESSED) return super.processKeyBinding(ks, e, condition, pressed)
			when (e.keyCode) {
				KeyEvent.VK_SPACE, KeyEvent.VK_ENTER, KeyEvent.VK_DOWN -> choose()
				KeyEvent.VK_DELETE, KeyEvent.VK_BACK_SPACE -> pick("")
				KeyEvent.VK_F4 -> open()
				else -> return super.processKeyBinding(ks, e, condition, pressed)
			}
			return true
		}
	}

	private val openAction = object : DumbAwareAction("Open Asset", null, AllIcons.General.ArrowRight) {
		override fun getActionUpdateThread() = ActionUpdateThread.EDT
		override fun update(e: AnActionEvent) {
			e.presentation.isEnabled = isFound
		}
		override fun actionPerformed(e: AnActionEvent) = open()
	}

	init {
		isOpaque = false
		putClientProperty(DslComponentProperty.VISUAL_PADDINGS, UnscaledGaps(top = 3, left = 3, bottom = 3))
		putClientProperty(DslComponentProperty.VERTICAL_COMPONENT_GAP, VerticalComponentGap(top = true, bottom = true))
		combo.renderer = Renderer { index, _ -> if (index < 0) shown else null }
		combo.setMinimumAndPreferredWidth(JBUI.scale(320))
		add(combo, BorderLayout.CENTER)
		add(ActionButton(openAction, openAction.templatePresentation.clone(), ActionPlaces.UNKNOWN, Dimension(JBUI.scale(24), JBUI.scale(24))), BorderLayout.EAST)
		addMouseListener(object : MouseAdapter() {
			override fun mousePressed(e: MouseEvent) {
				if (e.isPopupTrigger) return menu(e)
				if (e.button != MouseEvent.BUTTON1) return
				combo.requestFocusInWindow()
				if (if (SystemInfo.isMac) e.isMetaDown else e.isControlDown) open() else if (isEnabled) choose()
			}

			override fun mouseReleased(e: MouseEvent) {
				if (e.isPopupTrigger) menu(e)
			}
		})
		takeDrops(parent)
		val bus = project.messageBus.connect(parent)
		bus.subscribe(DumbService.DUMB_MODE, object : DumbService.DumbModeListener {
			override fun exitDumbMode() = refresh()
		})
		bus.subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
			override fun after(events: List<VFileEvent>) {
				if (value.isNotEmpty() && events.any { it !is VFileContentChangeEvent || it.file.extension == MetaFile.EXTENSION }) refresh()
			}
		})
	}

	val focusTarget get() = combo

	override fun setEnabled(enabled: Boolean) {
		super.setEnabled(enabled)
		combo.isEnabled = enabled
	}

	override fun getBaseline(width: Int, height: Int) = combo.getBaseline(width, height)
	override fun getBaselineResizeBehavior() = BaselineResizeBehavior.CENTER_OFFSET

	fun refresh() {
		val wanted = value
		if (wanted.isEmpty()) return
		ReadAction.nonBlocking<Shown> { find(wanted) }.expireWith(ToastProject.of(project)).coalesceBy(this, "find")
			.finishOnUiThread(ModalityState.any()) { if (value == wanted) shown = it }.submit(AppExecutorUtil.getAppExecutorService())
	}

	private fun find(text: String): Shown {
		val index = AssetIndex.of(project)
		val toast = ToastProject.of(project)
		val asset = if (Uid.isValid(text)) index.byUid(text) else index.byUri(text)
		if (asset != null) return Shown.Found(asset.name, asset.uri, AssetIcons.of(project, asset), asset.file)
		toast.fileOf(text)?.let { return Shown.Found(it.name, text, FileIcons.any(project, it), it) }
		if (DumbService.isDumb(project)) return Shown.Unknown(text)
		return if ("://" in text && toast.roots.none { text.startsWith(it.prefix) } || Uid.isValid(text)) Shown.Unknown(text) else Shown.Missing(text)
	}

	private fun accepts(asset: Asset) = accepts(type, asset.type)

	fun pick(text: String) {
		if (!isEnabled || text == value) return
		value = text
		onChange(text)
	}

	private fun open() {
		(shown as? Shown.Found)?.let { OpenFileDescriptor(project, it.file).navigate(true) }
	}

	private var isChoosing = false

	fun choose() {
		if (!isEnabled || isChoosing) return
		isChoosing = true
		ReadAction.nonBlocking<List<Choice>>(::choices).expireWith(ToastProject.of(project)).coalesceBy(this, "choose").finishOnUiThread(ModalityState.any()) {
			isChoosing = false
			if (isShowing) showList(it)
		}.submit(AppExecutorUtil.getAppExecutorService()).onError { isChoosing = false }
	}

	private fun choices() = AssetIndex.of(project).all.filter(::accepts).mapIndexed { i, asset -> Choice(asset, if (i < MAX_THUMBNAILS) AssetIcons.of(project, asset) else FileIcons.any(project, asset.file)) }

	val names: List<String> get() = choices().map(::words)

	private fun words(choice: Choice) = choice.asset?.uri ?: NONE

	private fun showList(found: List<Choice>) {
		val choices = listOf(Choice(null, null)) + found
		val popup = JBPopupFactory.getInstance().createPopupChooserBuilder(choices)
			.setRenderer(Renderer<Choice> { _, choice -> choice?.asset?.let { Shown.Found(it.name, it.uri, choice.icon, it.file) } ?: Shown.Nothing })
			.setNamerForFiltering(::words)
			.setFilterAlwaysVisible(true)
			.setSelectedValue(choices.find { it.asset != null && (it.asset.uri == value || it.asset.uid == value) } ?: choices[0], true)
			.setItemChosenCallback { pick(it.asset?.let(identify).orEmpty()) }
			.setVisibleRowCount(12).setRequestFocus(true).setResizable(true).setMovable(false)
			.setMinSize(Dimension(combo.width, 0))
			.setAccessibleName("Assets")
			.apply { if (found.isEmpty()) setAdText(if (DumbService.isDumb(project)) "The assets are there when indexing is done" else "The project has no $typeName") }
			.createPopup()
		popup.showUnderneathOf(combo)
	}

	private inner class Item(text: String, private val isOn: () -> Boolean, private val action: () -> Unit) : DumbAwareAction(text) {
		override fun getActionUpdateThread() = ActionUpdateThread.EDT
		override fun update(e: AnActionEvent) {
			e.presentation.isEnabled = isOn()
		}
		override fun actionPerformed(e: AnActionEvent) = action()
	}

	private fun menu(e: MouseEvent) {
		val pasted = CopyPasteManager.getInstance().getContents<String>(DataFlavor.stringFlavor)?.trim()?.takeIf { it.length < 1024 && '\n' !in it && ("://" in it || Uid.isValid(it)) }
		val group = DefaultActionGroup(
			Item("Select Asset…", { isEnabled }, ::choose), Item("Open Asset", ::isFound, ::open),
			Item("Select in Project View", ::isFound) { (shown as? Shown.Found)?.let { ProjectView.getInstance(project).select(null, it.file, true) } }, Separator(),
			Item("Copy", { value.isNotEmpty() }) { CopyPasteManager.getInstance().setContents(TextTransferable(value as CharSequence)) },
			Item("Paste", { isEnabled && pasted != null }) { pasted?.let(::paste) }, Item("Clear", { isEnabled && value.isNotEmpty() }) { pick("") })
		ActionManager.getInstance().createActionPopupMenu("ToastAssetBox", group).component.show(this, e.x, e.y)
	}

	private fun paste(text: String) {
		ReadAction.nonBlocking<Asset?> { AssetIndex.of(project).let { if (Uid.isValid(text)) it.byUid(text) else it.byUri(text) } }.inSmartMode(project).expireWith(ToastProject.of(project))
			.finishOnUiThread(ModalityState.any()) { if (it == null) pick(text) else take(it) }.submit(AppExecutorUtil.getAppExecutorService())
	}

	private fun take(asset: Asset) {
		if (accepts(asset)) pick(identify(asset))
		else if (isShowing) JBPopupFactory.getInstance().createHtmlTextBalloonBuilder("${asset.name} is a ${asset.type.replace('_', ' ')}, not a $typeName", MessageType.ERROR, null).createBalloon()
			.show(JBPopupFactory.getInstance().guessBestPopupLocation(combo), Balloon.Position.below)
	}

	fun drop(file: VirtualFile) {
		if (isEnabled) ReadAction.nonBlocking<Asset?> { AssetIndex.of(project).byFile(file) }.inSmartMode(project).expireWith(ToastProject.of(project))
			.finishOnUiThread(ModalityState.any()) { it?.let(::take) }.submit(AppExecutorUtil.getAppExecutorService())
	}

	private fun takeDrops(parent: Disposable) {
		fun file(event: DnDEvent) = FileCopyPasteUtil.getVirtualFileListFromAttachedObject(event.attachedObject).singleOrNull()?.takeIf { !it.isDirectory }
		DnDSupport.createBuilder(this).disableAsSource().setDisposableParent(parent)
			.setTargetChecker { event ->
				val isPossible = isEnabled && file(event) != null
				event.isDropPossible = isPossible
				if (isPossible) event.setHighlighting(RelativeRectangle(combo), DnDEvent.DropTargetHighlightingType.RECTANGLE)
				!isPossible
			}
			.setCleanUpOnLeaveCallback { repaint() }
			.setDropHandler { event -> file(event)?.let(::drop) }.install()
	}

	private inner class Renderer<T>(private val find: (index: Int, value: T?) -> Shown?) : ColoredListCellRenderer<T>() {
		override fun customizeCellRenderer(list: JList<out T>, value: T?, index: Int, selected: Boolean, hasFocus: Boolean) {
			when (val shown = find(index, value)) {
				is Shown.Found -> {
					icon = shown.icon
					append(shown.name)
					append("  " + shown.uri.removeSuffix(shown.name).removeSuffix("/").let { if (it.endsWith(":/")) "$it/" else it }, SimpleTextAttributes.GRAYED_ATTRIBUTES)
				}
				is Shown.Missing -> append(shown.text, SimpleTextAttributes.ERROR_ATTRIBUTES)
				is Shown.Unknown -> append(shown.text)
				Shown.Nothing -> append(NONE, SimpleTextAttributes.GRAYED_ATTRIBUTES)
				null -> Unit
			}
		}
	}

	companion object {
		private const val NONE = "<None>"
		private const val MAX_THUMBNAILS = 300

		fun accepts(wanted: String, type: String): Boolean = wanted.isEmpty() || wanted.equals(type, ignoreCase = true) || when (wanted.lowercase()) {
			"material" -> type == "material_instance"
			"material_texture" -> type == "texture" || type == "video"
			else -> false
		}
	}
}
