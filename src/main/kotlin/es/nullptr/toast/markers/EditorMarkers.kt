package es.nullptr.toast.markers

import com.intellij.codeInsight.daemon.impl.HintRenderer
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.editor.DefaultLanguageHighlighterColors
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.EditorKind
import com.intellij.openapi.editor.Inlay
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.editor.event.EditorFactoryEvent
import com.intellij.openapi.editor.event.EditorFactoryListener
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.ex.FocusChangeListener
import com.intellij.openapi.editor.ex.util.EditorUtil
import com.intellij.openapi.editor.markup.GutterIconRenderer
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.DumbAwareToggleAction
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Key
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.util.Alarm
import com.intellij.util.concurrency.AppExecutorUtil
import es.nullptr.toast.cpp.TickMarker
import es.nullptr.toast.messages.MessageMarker
import es.nullptr.toast.messages.MessageScanner
import es.nullptr.toast.project.ToastProject
import es.nullptr.toast.run.TestTargets

data class LineMarker(val offset: Int, val length: Int, val ghost: String?, val icon: GutterIconRenderer)

class EditorMarkersListener : EditorFactoryListener {
	override fun editorCreated(event: EditorFactoryEvent) {
		val editor = event.editor as? EditorEx ?: return
		val project = editor.project ?: return
		if (editor.editorKind != EditorKind.MAIN_EDITOR && editor.editorKind != EditorKind.UNTYPED) return
		val file = FileDocumentManager.getInstance().getFile(editor.document) ?: return
		if (file.extension?.lowercase() !in EXTENSIONS) return
		EditorUtil.disposeWithEditor(editor, EditorMarkers(project, editor, file))
	}

	private companion object {
		val EXTENSIONS = MessageScanner.CPP_FILES + "lua"
	}
}

class EditorMarkers(private val project: Project, private val editor: EditorEx, private val file: VirtualFile) : Disposable {
	private class Shown(val marker: LineMarker, val icon: RangeHighlighter, val ghost: Inlay<*>?)

	private val typing = Alarm(this)
	private var shown = emptyList<Shown>()
	private var shownGhosts = false

	init {
		editor.putUserData(KEY, this)
		editor.document.addDocumentListener(object : DocumentListener {
			override fun documentChanged(event: DocumentEvent) = later(300)
		}, this)
		editor.addFocusListener(object : FocusChangeListener {
			override fun focusGained(editor: Editor) = later(0)
		}, this)
		project.messageBus.connect(this).subscribe(DumbService.DUMB_MODE, object : DumbService.DumbModeListener {
			override fun exitDumbMode() = later(0)
		})
		later(0)
	}

	private fun later(ms: Int) {
		typing.cancelAllRequests()
		typing.addRequest(::update, ms)
	}

	fun update() {
		val text = editor.document.immutableCharSequence
		val stamp = editor.document.modificationStamp
		ReadAction.nonBlocking<List<LineMarker>> { if (ToastProject.of(project).manifest == null) emptyList() else find(text) }
			.expireWith(this).coalesceBy(this)
			.finishOnUiThread(ModalityState.any()) { if (!editor.isDisposed && editor.document.modificationStamp == stamp) show(it) }
			.submit(AppExecutorUtil.getAppExecutorService())
	}

	private fun find(text: CharSequence) = (if (file.extension in MessageScanner.CPP_FILES) TickMarker.lines(project, file.name, text) else emptyList()) +
		(if (file.name == TestTargets.FILE) TestTargets.lines(project, file, text) else emptyList()) + MessageMarker.lines(project, file, text)

	private fun show(markers: List<LineMarker>) {
		val ghosts = areGhostsOn(project)
		if (ghosts == shownGhosts && markers.size == shown.size && markers.zip(shown).all { (new, old) -> old.icon.isValid && old.icon.startOffset == new.offset && old.marker.length == new.length && old.marker.ghost == new.ghost && old.ghost?.isValid != false }) {
			markers.zip(shown).forEach { (new, old) -> if (old.icon.gutterIconRenderer != new.icon) old.icon.gutterIconRenderer = new.icon }
			return
		}
		clear()
		shownGhosts = ghosts
		shown = markers.map { marker ->
			val icon = editor.markupModel.addRangeHighlighter(null, marker.offset, marker.offset + marker.length, HighlighterLayer.ADDITIONAL_SYNTAX, HighlighterTargetArea.EXACT_RANGE)
			icon.gutterIconRenderer = marker.icon
			val line = editor.document.getLineEndOffset(editor.document.getLineNumber(marker.offset))
			Shown(marker, icon, marker.ghost?.takeIf { ghosts }?.let { editor.inlayModel.addAfterLineEndElement(line, true, Ghost(it)) })
		}
	}

	private fun clear() {
		for (each in shown) {
			each.icon.dispose()
			each.ghost?.let { Disposer.dispose(it) }
		}
		shown = emptyList()
	}

	override fun dispose() = Unit

	private class Ghost(text: String) : HintRenderer(text) {
		override fun getTextAttributes(editor: Editor): TextAttributes? = editor.colorsScheme.getAttributes(DefaultLanguageHighlighterColors.INLAY_TEXT_WITHOUT_BACKGROUND)
	}

	companion object {
		private const val GHOSTS = "es.nullptr.toast.ghosts"
		private val KEY = Key.create<EditorMarkers>("es.nullptr.toast.markers")

		private fun areGhostsOn(project: Project) = PropertiesComponent.getInstance(project).getBoolean(GHOSTS, true)

		fun menu(project: Project): ActionGroup = DefaultActionGroup(object : DumbAwareToggleAction("Show Hints After the Line") {
			override fun getActionUpdateThread() = ActionUpdateThread.BGT
			override fun isSelected(e: AnActionEvent) = areGhostsOn(project)
			override fun setSelected(e: AnActionEvent, state: Boolean) {
				PropertiesComponent.getInstance(project).setValue(GHOSTS, state, true)
				EditorFactory.getInstance().allEditors.forEach { if (it.project == project) it.getUserData(KEY)?.update() }
			}
		})
	}
}
