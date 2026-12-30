package es.nullptr.toast.lua

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.codeInsight.daemon.impl.HintRenderer
import com.intellij.codeInsight.intention.IntentionAction
import com.intellij.codeInsight.intention.preview.IntentionPreviewInfo
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.EditorKind
import com.intellij.openapi.editor.Inlay
import com.intellij.openapi.editor.RangeMarker
import com.intellij.openapi.editor.colors.CodeInsightColors
import com.intellij.openapi.editor.event.EditorFactoryEvent
import com.intellij.openapi.editor.event.EditorFactoryListener
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.impl.LoadTextUtil
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileContentChangeEvent
import com.intellij.openapi.vfs.newvfs.events.VFileDeleteEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.util.diff.Diff
import com.intellij.util.diff.FilesTooBigForDiffException
import es.nullptr.toast.assets.AssetIndex
import es.nullptr.toast.checks.Check
import es.nullptr.toast.checks.CheckedFile
import es.nullptr.toast.checks.Problem
import es.nullptr.toast.editor.EditorConnection
import es.nullptr.toast.logs.LogClient
import es.nullptr.toast.logs.LogEntry
import es.nullptr.toast.logs.LogLinks
import es.nullptr.toast.logs.Severity
import es.nullptr.toast.project.ToastProject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class ScriptError(val path: String, val line: Int, val message: String, val where: String, val isLoading: Boolean) {
	companion object {
		private val CALL = Regex("Error in (?:event method |fan-out for |Lua fan-out for )?(.+?): ([\\s\\S]*)")
		private val LOAD = Regex("ScriptInstance: (?:failed to load|error running) '([^\\n]*?)': ([\\s\\S]*)")
		private val NO_TABLE = Regex("ScriptInstance: '([^\\n]*)' did not return a table")
		private val PLACE = Regex("([^\\n]+?):(\\d+): ([\\s\\S]*)")
		private val TRACED = Regex("^\\s*(\\S*://[^\\n]*?):(\\d+): in ", RegexOption.MULTILINE)
		private val FIRST = setOf("load()", "init()", "begin()")

		fun of(entry: LogEntry): ScriptError? {
			if (entry.severity < Severity.ERROR || entry.sink != "Lua") return null
			NO_TABLE.matchEntire(entry.message)?.let { return ScriptError(it.groupValues[1], 0, "The script doesn't return a table, so it does nothing", "", true) }
			val load = LOAD.matchEntire(entry.message)
			val call = if (load == null) CALL.matchEntire(entry.message) ?: return null else null
			val text = (load ?: call)!!.groupValues[2]
			val where = call?.groupValues?.get(1)?.trim('\'').orEmpty()
			val error = text.substringBefore("\nstack traceback:")
			val isLoading = load != null || where in FIRST
			PLACE.matchEntire(error)?.takeIf { "://" in it.groupValues[1] }?.let { return ScriptError(it.groupValues[1], it.groupValues[2].toIntOrNull() ?: return null, it.groupValues[3].trim(), where, isLoading) }
			val traced = TRACED.find(text, error.length.coerceAtMost(text.length)) ?: return null
			return ScriptError(traced.groupValues[1], traced.groupValues[2].toIntOrNull() ?: return null, error.trim(), where, isLoading)
		}
	}
}

@Service(Service.Level.PROJECT)
class ScriptErrors(private val project: Project, private val scope: CoroutineScope) : Disposable {
	private class Shown(val error: ScriptError, val nanos: Long) {
		var marker: RangeMarker? = null

		@Volatile
		var isHidden = false
	}

	private class Saved(val nanos: Long, val isPlaying: Boolean)

	private val lock = Any()
	private val errors = HashMap<VirtualFile, MutableList<Shown>>()
	private val saved = HashMap<VirtualFile, Saved>()
	private val batches = Channel<List<LogEntry>>(Channel.UNLIMITED)

	@Volatile
	private var isPlaying: Boolean? = null

	init {
		project.messageBus.connect(this).subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
			override fun after(events: List<VFileEvent>) {
				for (event in events) if (event is VFileContentChangeEvent || event is VFileDeleteEvent) event.file?.takeIf { it.extension == "lua" }?.let(::saved)
			}
		})
		EditorFactory.getInstance().addEditorFactoryListener(object : EditorFactoryListener {
			override fun editorCreated(event: EditorFactoryEvent) {
				if (event.editor.project == project) show(event.editor)
			}
		}, this)
	}

	fun start() {
		scope.launch { for (batch in batches) take(batch) }
		LogClient(scope, retryMs = 2000, onLogs = { logs, _ -> batches.trySend(logs) }).start()
		scope.launch { EditorConnection.of(project).client.state.collect { state -> playing(state?.isPlaying) } }
	}

	fun playing(isPlaying: Boolean?, now: Long = System.currentTimeMillis() * 1_000_000) {
		val before = this.isPlaying
		this.isPlaying = isPlaying
		if (isPlaying == null || before == null || isPlaying == before) return
		synchronized(lock) { saved.clear() }
		if (isPlaying) clear { it.nanos < now - 1_000_000_000 }
	}

	suspend fun take(logs: List<LogEntry>) {
		val changed = HashSet<VirtualFile>()
		for (entry in logs) {
			if (entry.sink != "Lua" && entry.message.startsWith("Saving logs to ")) {
				synchronized(lock) { saved.values.removeIf { it.nanos <= entry.nanos } }
				clear { it.nanos <= entry.nanos }
			} else if (entry.sink == "Lua" && entry.message.startsWith("Reloaded scripts on ")) {
				synchronized(lock) { saved.values.removeIf { !it.isPlaying && it.nanos <= entry.nanos } }
			} else ScriptError.of(entry)?.let { error ->
				val isKnown = synchronized(lock) { errors.values.any { list -> list.any { it.error == error } } }
				if (!isKnown) readAction { add(error, entry.nanos) }?.let(changed::add)
			}
		}
		if (changed.isNotEmpty()) withContext(Dispatchers.EDT) { changed.forEach(::refresh) }
	}

	private fun add(error: ScriptError, nanos: Long): VirtualFile? {
		val file = fileOf(error.path) ?: return null
		if (nanos / 1_000_000 < file.timeStamp) return null
		val shown = Shown(error, nanos)
		synchronized(lock) {
			val save = saved[file]
			if (save != null && !error.isLoading) return null
			val list = errors.getOrPut(file, ::ArrayList)
			list.removeIf { it.error.line == error.line }
			list += shown
			if (list.size > MOST) list.removeFirst()
		}
		FileDocumentManager.getInstance().getCachedDocument(file)?.let { place(shown, file, it) }
		return file
	}

	private fun fileOf(path: String): VirtualFile? {
		LogLinks.find(project, path)?.let { return it }
		return if (path.length < CUT) null else AssetIndex.of(project).all.filter { it.uri.startsWith(path) }.singleOrNull()?.file
	}

	private fun place(shown: Shown, file: VirtualFile, document: Document) {
		if (shown.marker != null || document.textLength == 0) return
		var line = if (shown.error.line == 0) document.lineCount - 1 else shown.error.line - 1
		if (shown.error.line > 0 && FileDocumentManager.getInstance().isDocumentUnsaved(document)) {
			line = try {
				Diff.translateLine(LoadTextUtil.loadText(file), document.immutableCharSequence, line, false)
			} catch (_: FilesTooBigForDiffException) {
				line
			}
		}
		if (line < 0) return
		line = minOf(line, document.lineCount - 1)
		var range = lineRange(document, line)
		while (range.isEmpty && line > 0) range = lineRange(document, --line)
		if (!range.isEmpty) shown.marker = document.createRangeMarker(range)
	}

	private fun lineRange(document: Document, line: Int): TextRange {
		val text = document.immutableCharSequence
		var (from, to) = document.getLineStartOffset(line) to document.getLineEndOffset(line)
		while (from < to && text[from].isWhitespace()) from++
		while (to > from && text[to - 1].isWhitespace()) to--
		return TextRange(from, to)
	}

	private fun placed(file: VirtualFile, document: Document): List<Pair<Shown, TextRange>> {
		val list = synchronized(lock) { errors[file]?.filter { !it.isHidden } } ?: return emptyList()
		return list.mapNotNull { shown ->
			place(shown, file, document)
			val marker = shown.marker?.takeIf { it.isValid && it.document === document } ?: return@mapNotNull null
			val end = minOf(marker.endOffset, document.getLineEndOffset(document.getLineNumber(marker.startOffset)))
			TextRange(marker.startOffset, maxOf(marker.startOffset, end)).takeIf { !it.isEmpty }?.let { shown to it }
		}
	}

	fun problems(file: VirtualFile): List<Problem> {
		val document = FileDocumentManager.getInstance().getCachedDocument(file) ?: return emptyList()
		return placed(file, document).map { (shown, range) ->
			Problem(range, shown.error.message + if (shown.error.where.isEmpty()) "" else ", in ${shown.error.where}", es.nullptr.toast.checks.Severity.ERROR, listOf(Hide(file, shown.error)))
		}
	}

	private fun saved(file: VirtualFile) {
		synchronized(lock) { saved[file] = Saved(System.currentTimeMillis() * 1_000_000, isPlaying == true) }
		clear(file) { true }
	}

	private fun hide(file: VirtualFile, error: ScriptError) {
		synchronized(lock) { errors[file]?.filter { it.error == error }?.forEach { it.isHidden = true } }
		scope.launch(Dispatchers.EDT) { refresh(file) }
	}

	private fun clear(only: VirtualFile? = null, which: (Shown) -> Boolean) {
		val changed = synchronized(lock) {
			val files = errors.keys.filter { only == null || it == only }.filter { errors.getValue(it).removeIf(which) }
			errors.values.removeIf { it.isEmpty() }
			files
		}
		if (changed.isNotEmpty()) scope.launch(Dispatchers.EDT) { changed.forEach(::refresh) }
	}

	private fun refresh(file: VirtualFile) {
		if (!file.isValid || project.isDisposed) return
		val document = FileDocumentManager.getInstance().getCachedDocument(file) ?: return
		EditorFactory.getInstance().getEditors(document, project).forEach(::show)
		PsiManager.getInstance(project).findFile(file)?.let { DaemonCodeAnalyzer.getInstance(project).restart(it, "script errors") }
	}

	private fun show(editor: Editor) {
		editor.getUserData(TEXTS)?.forEach(Disposer::dispose)
		editor.putUserData(TEXTS, null)
		if (editor.editorKind != EditorKind.MAIN_EDITOR && editor.editorKind != EditorKind.UNTYPED) return
		val file = FileDocumentManager.getInstance().getFile(editor.document) ?: return
		val texts = placed(file, editor.document).mapNotNull { (shown, range) ->
			editor.inlayModel.addAfterLineEndElement(editor.document.getLineEndOffset(editor.document.getLineNumber(range.startOffset)), true, Text(shown.error.message.lineSequence().first()))
		}
		if (texts.isNotEmpty()) editor.putUserData(TEXTS, texts)
	}

	private class Text(message: String) : HintRenderer(message) {
		override fun getTextAttributes(editor: Editor): TextAttributes {
			val error = editor.colorsScheme.getAttributes(CodeInsightColors.ERRORS_ATTRIBUTES)
			return TextAttributes(error?.effectColor ?: error?.errorStripeColor ?: error?.foregroundColor, null, null, null, 0)
		}
	}

	private data class Hide(private val file: VirtualFile, private val error: ScriptError) : IntentionAction, DumbAware {
		override fun getText() = "Hide this error"
		override fun getFamilyName() = text
		override fun startInWriteAction() = false
		override fun isAvailable(project: Project, editor: Editor?, file: PsiFile?) = true
		override fun invoke(project: Project, editor: Editor?, file: PsiFile?) = of(project).hide(this.file, error)
		override fun generatePreview(project: Project, editor: Editor, file: PsiFile): IntentionPreviewInfo = IntentionPreviewInfo.EMPTY
	}

	override fun dispose() = Unit

	companion object {
		private const val MOST = 50

		private const val CUT = 59
		private val TEXTS = Key.create<List<Inlay<*>>>("es.nullptr.toast.script.errors")

		fun of(project: Project): ScriptErrors = project.service()
	}
}

class ScriptErrorCheck : Check {
	override fun appliesTo(extension: String) = extension == "lua"
	override fun check(file: CheckedFile) = ScriptErrors.of(file.project).problems(file.file)
}

class ScriptErrorsActivity : ProjectActivity {
	override suspend fun execute(project: Project) {
		if (readAction { ToastProject.of(project).manifest } == null) return
		ScriptErrors.of(project).start()
	}
}
