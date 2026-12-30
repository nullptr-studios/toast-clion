package es.nullptr.toast.form

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.application.invokeLater
import com.intellij.openapi.application.readAction
import com.intellij.openapi.command.undo.DocumentReference
import com.intellij.openapi.command.undo.DocumentReferenceManager
import com.intellij.openapi.command.undo.DocumentReferenceProvider
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileContentChangeEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.ui.EditorNotificationPanel
import com.intellij.util.concurrency.AppExecutorUtil
import es.nullptr.toast.ToastScope
import es.nullptr.toast.sdk.ToastSdk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.beans.PropertyChangeListener
import java.nio.file.Path
import javax.swing.JComponent

class FormEditorProvider : FileEditorProvider, DumbAware {
	override fun accept(project: Project, file: VirtualFile) = !file.isDirectory && file.extension == "toast"
	override fun acceptRequiresReadAction() = false
	override fun createEditor(project: Project, file: VirtualFile): FileEditor = FormEditor(project, file)
	override fun getEditorTypeId() = ID
	override fun getPolicy() = FileEditorPolicy.PLACE_BEFORE_DEFAULT_EDITOR

	companion object {
		const val ID = "toast-form"
	}
}

class FormEditor(private val project: Project, private val file: VirtualFile) : UserDataHolderBase(), FileEditor, DocumentReferenceProvider {
	private data class Found(val isGame: Boolean, val settings: List<Setting>, val extensions: List<ExtensionInfo>, val hasSdk: Boolean)

	private data class Asked(val dependencies: List<Dependency>, val disabled: String?, val folders: String?)

	private val files = FormFiles(project, file, this)
	val view = FormView(project)
	private var found: Found? = null
	private var asked: Asked? = null

	private var look: Job? = null

	private var content: Disposable? = null
	private var isScheduled = false

	var isLoaded = false
		private set

	init {
		Disposer.register(this, view)
		files.onChange = {
			if (!isScheduled) {
				isScheduled = true
				invokeLater(ModalityState.any()) {
					isScheduled = false
					if (isValid) refresh()
				}
			}
		}
		project.messageBus.connect(this).subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
			override fun after(events: List<VFileEvent>) {
				if (found != null && events.any { it.path.endsWith("/" + ExtensionState.LOCK) }) load()
				if (events.any { it !is VFileContentChangeEvent && it.path.let { path -> path.endsWith(".toml") || path.endsWith("/config") || path.endsWith("/saveData") || path.endsWith(ExtensionState.DISABLED) || path.endsWith(ExtensionState.FOLDERS) } }) reload()
			}
		})
		load()
	}

	fun load(): Job {
		look?.cancel()
		return ToastScope.of(project).launch { read() }.also { look = it }
	}

	private suspend fun read() {
		if (found == null) {
			val (isGame, documents) = readAction { isGame() to files.load(emptyList()) }
			withContext(Dispatchers.EDT + ModalityState.any().asContextElement()) {
				if (!isValid || found != null) return@withContext
				files.show(documents)
				show(Found(isGame, emptyList(), emptyList(), true), null)
			}
		}
		val (isGame, dir, wanted) = readAction {
			Triple(isGame(), file.parent?.let { it.fileSystem.getNioPath(it) }, Asked(if (file.isValid) dependencies(TomlText.parse(project, text())) else emptyList(), files.read(ExtensionState.DISABLED), files.read(ExtensionState.FOLDERS)))
		}
		val new = withContext(Dispatchers.IO) {
			val state = mapOf(ExtensionState.DISABLED to wanted.disabled, ExtensionState.FOLDERS to wanted.folders)
			val extensions = if (dir == null) emptyList() else ExtensionFinder(dir, state::get) { ExtensionFinder.manifest(project, it) }.find(wanted.dependencies)
			val sdk = if (isGame) ToastSdk.folder(project) else null
			Found(isGame, if (isGame) settings(dir, sdk, extensions) else emptyList(), extensions, sdk != null)
		}
		withContext(Dispatchers.IO) { files.discover(paths(new.settings)) }
		val documents = readAction { files.load(paths(new.settings)) }
		withContext(Dispatchers.EDT + ModalityState.any().asContextElement()) {
			if (!isValid) return@withContext
			files.show(documents)
			show(new, wanted)
			isLoaded = true
		}
	}

	private fun isGame() = file.isValid && file.parent?.let { it.findChild("xmake.lua") == null && it.findChild("src") == null } == true

	private fun text() = FileDocumentManager.getInstance().getDocument(file)?.text.orEmpty()

	private fun dependencies(toml: TomlText) = (toml[listOf("dependencies")] as? List<*>).orEmpty().filterIsInstance<String>().map(::Dependency)


	private fun settings(dir: Path?, sdk: Path?, extensions: List<ExtensionInfo>): List<Setting> {
		val engine = sdk?.let(SettingFinder::engine).orEmpty()
		if (dir == null) return engine
		val others = extensions.filter { it.isEnabled }.flatMap { SettingFinder.extension(dir, it.id, it.source) }
		val editor = SettingFinder.extension(dir, ExtensionState.EDITOR, null)
		return (engine + others + editor + SettingFinder.inFolders(listOf(dir.resolve("lib/src")))).distinctBy { it.key }
	}

	private fun paths(settings: List<Setting>) = (settings.map(SettingValue::fileOf) + AssetBrowserPage.SETTINGS.map(SettingValue::fileOf) + TagsTable.FILE + LayersPage.FILE + ExtensionState.DISABLED + ExtensionState.FOLDERS).distinct()

	private fun reload() {
		val settings = found?.settings ?: return
		ReadAction.nonBlocking<Map<String, Document>> { files.load(paths(settings)) }.expireWith(this).coalesceBy(this, "reload").finishOnUiThread(ModalityState.any()) {
			files.show(it)
			if (found?.settings != settings) reload()
			refresh()
		}.submit(AppExecutorUtil.getAppExecutorService())
	}

	private fun show(new: Found, wanted: Asked?) {
		val old = found
		found = new
		asked = wanted ?: asked()
		if (old?.settings != new.settings || old.isGame != new.isGame || content == null || names(old.extensions) != names(new.extensions)) build(new)
		view.pages.filterIsInstance<ExtensionsPage>().forEach { it.found = new.extensions }
		view.hint = if (wanted != null && new.isGame && !new.hasSdk) "The engine's settings aren't here: set ${ToastSdk.VARIABLE} to the folder of the SDK" else null
		refresh()
	}

	private fun asked() = Asked(files.toml(files.manifestPath)?.let(::dependencies).orEmpty(), files.text(ExtensionState.DISABLED), files.text(ExtensionState.FOLDERS))

	private fun names(extensions: List<ExtensionInfo>) = extensions.filter { it.namespace.isNotEmpty() }.associate { it.namespace to it.name }

	private fun build(found: Found) {
		val parent = Disposer.newDisposable(this, "Toast form")
		val pages = ArrayList<FormPage>()
		val settings = SettingPages.build(found.settings, names(found.extensions))
		val everything = if (found.isGame) (found.settings + AssetBrowserPage.SETTINGS).distinctBy { it.key }.map { SettingValue(files, it) } else emptyList()
		fun section(card: SettingCard) = FormSection(card.key, card.title, card.normal.map { FormRow.of(files, it, parent) }, card.advanced.map { FormRow.of(files, it, parent) }, card.debug.map { FormRow.of(files, it, parent) })
		val own = settings.find { it.key == SettingPages.PROJECT }
		pages += SettingsPage(SettingPages.PROJECT, "Project", files, null, own?.cards.orEmpty().flatMap { it.all }, everything = everything) {
			listOf(FormSection("project", "Project", ProjectCard.rows(files, parent))) + if (found.isGame) own?.cards.orEmpty().map(::section) else listOf(FormSection("loading", "Loading", ProjectCard.loading(files, parent)))
		}
		pages += ExtensionsPage(files, found.isGame)
		for (page in settings) {
			if (page.key == SettingPages.PROJECT || page.key == SettingPages.EDITOR) continue
			val whole = SettingsPage(page.key, page.title, files, null, page.cards.flatMap { it.all }, everything = everything) { page.cards.map(::section) }
			pages += whole
			if (page.cards.size > 1 && page.key !in SettingPages.FLAT) for (card in page.cards) pages += SettingsPage("${page.key}/${card.key}", card.title, files, whole, card.all, everything = everything) { listOf(section(card)) }
			if (found.settings.any { it.key == SettingPages.LAYER_NAMES } && page.key == SettingPages.PHYSICS) pages += LayersPage(files, whole)
		}
		if (found.isGame) {
			val cards = settings.find { it.key == SettingPages.EDITOR }?.cards.orEmpty().filter { it.key != AssetBrowserPage.KEY }
			val editor = SettingsPage(SettingPages.EDITOR, "Editor", files, null, cards.flatMap { it.all }, everything = everything) { cards.map(::section) }
			pages += editor
			for (card in cards) pages += SettingsPage("${SettingPages.EDITOR}/${card.key}", card.title, files, editor, card.all, everything = everything) { listOf(section(card)) }
			pages += AssetBrowserPage.create(files, editor, everything, parent)
		}
		view.show(pages)
		content?.let(Disposer::dispose)
		content = parent
	}

	private fun refresh() {
		val toml = files.toml(files.manifestPath)
		toml?.error?.let { problem ->
			view.banner = EditorNotificationPanel(EditorNotificationPanel.Status.Error).apply {
				text = "The file can't be read, so it can't be changed here: ${problem.message}"
				createActionLabel("Show in text") { FileEditorManager.getInstance(project).openTextEditor(OpenFileDescriptor(project, file, problem.offset), true) }
			}
		}
		if (toml?.error == null) view.banner = brokenSettings()
		view.refresh()
		if (toml != null && toml.error == null && found != null) asked().let {
			if (it == asked) return@let
			asked = it
			load()
		}
	}

	private fun brokenSettings(): EditorNotificationPanel? {
		val path = view.selected?.files?.firstOrNull { files.toml(it)?.error != null } ?: return null
		val problem = files.toml(path)?.error ?: return null
		return EditorNotificationPanel(EditorNotificationPanel.Status.Error).apply {
			text = "$path can't be read, so its settings can't be changed here: ${problem.message}"
			createActionLabel("Open file") { file.parent?.findFileByRelativePath(path)?.let { OpenFileDescriptor(project, it, problem.offset).navigate(true) } }
		}
	}

	init {
		view.onSelect = { if (found != null) refresh() }
	}

	override fun getComponent(): JComponent = view
	override fun getPreferredFocusedComponent(): JComponent = view.search.textEditor
	override fun getName() = "Form"
	override fun getFile() = file
	override fun isModified() = false
	override fun isValid() = file.isValid && !Disposer.isDisposed(view)
	override fun setState(state: FileEditorState) = Unit
	override fun addPropertyChangeListener(listener: PropertyChangeListener) = Unit
	override fun removePropertyChangeListener(listener: PropertyChangeListener) = Unit
	override fun getDocumentReferences(): Collection<DocumentReference> = files.all.map(DocumentReferenceManager.getInstance()::create)

	override fun selectNotify() {
		if (found != null) load()
	}

	override fun dispose() {
		look?.cancel()
	}
}
