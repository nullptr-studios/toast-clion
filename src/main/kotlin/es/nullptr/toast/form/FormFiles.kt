package es.nullptr.toast.form

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.application.runReadAction
import com.intellij.openapi.application.runWriteAction
import com.intellij.openapi.command.CommandProcessor
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.util.ThrowableComputable
import com.intellij.openapi.vfs.ReadonlyStatusHandler
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.util.concurrency.AppExecutorUtil
import java.io.IOException

class FormFiles(val project: Project, val manifest: VirtualFile, private val parent: Disposable) {
	private class Parsed(val stamp: Long, val toml: TomlText)

	private var documents = mapOf<String, Document>()
	private val parsed = HashMap<Document, Parsed>()
	private val heard = HashSet<Document>()

	private val waiting = HashMap<String, MutableList<() -> Unit>>()

	var onChange: () -> Unit = {}

	private val listener = object : DocumentListener {
		override fun documentChanged(event: DocumentEvent) = onChange()
	}

	val manifestPath: String get() = manifest.name
	val all: Collection<Document> get() = documents.values

	fun load(paths: Collection<String>): Map<String, Document> {
		val dir = manifest.takeIf { it.isValid }?.parent ?: return emptyMap()
		return (listOf(manifestPath) + paths).mapNotNull { path -> document(dir, path)?.let { path to it } }.toMap()
	}

	private fun find(dir: VirtualFile, path: String) = dir.findFileByRelativePath(path)?.takeIf { !it.isDirectory }
	private fun document(dir: VirtualFile, path: String) = find(dir, path)?.let(FileDocumentManager.getInstance()::getDocument)

	fun read(path: String): String? = manifest.takeIf { it.isValid }?.parent?.let { document(it, path) }?.text

	fun discover(paths: Collection<String>) {
		val dir = manifest.takeIf { it.isValid }?.parent ?: return
		val folders = ReadAction.compute<List<VirtualFile>, RuntimeException> {
			paths.map { it.substringBeforeLast('/', "") }.distinct().map { path -> path.split('/').fold(dir) { folder, name -> folder.findChild(name) ?: folder } }.distinct()
		}
		if (folders.isNotEmpty()) VfsUtil.markDirtyAndRefresh(false, false, true, *folders.toTypedArray())
	}

	fun show(loaded: Map<String, Document>) {
		val dir = manifest.takeIf { it.isValid }?.parent
		documents = documents.filter { (path, document) -> isThere(document) && dir != null && find(dir, path) == FileDocumentManager.getInstance().getFile(document) } + loaded.filterValues(::isThere)
		parsed.keys.retainAll(documents.values.toSet())
		for (document in documents.values) if (heard.add(document)) document.addDocumentListener(listener, parent)
	}

	private fun isThere(document: Document) = FileDocumentManager.getInstance().getFile(document)?.isValid == true
	private fun known(path: String) = documents[path]?.takeIf(::isThere)

	fun isKnown(path: String): Boolean = path !in waiting && (known(path) != null || manifest.takeIf { it.isValid }?.parent?.let { find(it, path) } == null)

	fun toml(path: String): TomlText? = known(path)?.let(::parse)

	fun text(path: String): String? = known(path)?.text

	private fun parse(document: Document): TomlText {
		parsed[document]?.takeIf { it.stamp == document.modificationStamp }?.let { return it.toml }
		val toml = ReadAction.compute<TomlText, RuntimeException> { TomlText.parse(project, document.text) }
		parsed[document] = Parsed(document.modificationStamp, toml)
		return toml
	}

	fun change(path: String, name: String, group: Any?, others: List<Pair<Document, (TomlText) -> List<TextEdit>>> = emptyList(), edits: (TomlText) -> List<TextEdit>) = write(path, name, group, others) { document ->
		(document?.let(::parse) ?: TomlText.parse(project, "")).takeIf { it.error == null }?.let(edits).orEmpty()
	}

	fun rewrite(path: String, name: String, edit: (String) -> String?) = write(path, name, Any(), emptyList()) { document ->
		val old = document?.text.orEmpty()
		edit(old)?.takeIf { it != old }?.let { listOf(TextEdit(TextRange(0, old.length), it)) }.orEmpty()
	}

	fun together(name: String, changes: () -> Unit) = CommandProcessor.getInstance().executeCommand(project, changes, name, Any())

	private fun write(path: String, name: String, group: Any?, others: List<Pair<Document, (TomlText) -> List<TextEdit>>>, find: (Document?) -> List<TextEdit>) {
		if (!isKnown(path)) return whenRead(path) { write(path, name, group, others, find) }
		val known = known(path)
		var changes = ReadAction.compute<List<TextEdit>, RuntimeException> { find(known) }
		if (changes.isEmpty()) return
		val document = known ?: create(path) ?: return
		if (known == null && document.textLength > 0) {
			changes = ReadAction.compute<List<TextEdit>, RuntimeException> { find(document) }
			onChange()
			if (changes.isEmpty()) return
		}
		val file = FileDocumentManager.getInstance().getFile(document) ?: return
		val more = ReadAction.compute<List<Pair<Document, List<TextEdit>>>, RuntimeException> { others.map { (other, its) -> other to TomlText.parse(project, other.text).let { if (it.error == null) its(it) else emptyList() } } }
		if (ReadonlyStatusHandler.getInstance(project).ensureFilesWritable(listOf(file) + more.mapNotNull { FileDocumentManager.getInstance().getFile(it.first) }).hasReadonlyFiles()) return
		CommandProcessor.getInstance().executeCommand(project, {
			runWriteAction {
				TomlText.apply(document, changes)
				for ((other, its) in more) TomlText.apply(other, its)
			}
		}, name, group, document)
	}

	private fun whenRead(path: String, change: () -> Unit) {
		waiting[path]?.let {
			it += change
			return
		}
		waiting[path] = mutableListOf(change)
		ReadAction.nonBlocking<Document?> { manifest.takeIf { it.isValid }?.parent?.let { document(it, path) } }.expireWith(parent).finishOnUiThread(ModalityState.defaultModalityState()) { document ->
			if (document != null) show(documents + (path to document))
			val changes = waiting.remove(path).orEmpty()
			if (isKnown(path)) for (its in changes) its()
			onChange()
		}.submit(AppExecutorUtil.getAppExecutorService())
	}

	private fun create(path: String): Document? {
		val dir = manifest.parent ?: return null
		var made: VirtualFile? = null
		CommandProcessor.getInstance().runUndoTransparentAction {
			made = try {
				WriteCommandAction.writeCommandAction(project).compute(ThrowableComputable<VirtualFile?, IOException> {
					val folder = VfsUtil.createDirectoryIfMissing(dir, path.substringBeforeLast('/'))
					folder?.let { it.findChild(path.substringAfterLast('/')) ?: it.createChildData(this, path.substringAfterLast('/')) }
				})
			} catch (_: IOException) {
				null
			}
		}
		val document = runReadAction { made?.let(FileDocumentManager.getInstance()::getDocument) } ?: return null
		show(documents + (path to document))
		return document
	}
}
