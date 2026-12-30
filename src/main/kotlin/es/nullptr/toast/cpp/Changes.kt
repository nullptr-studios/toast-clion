package es.nullptr.toast.cpp

import com.intellij.application.options.CodeStyle
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.fileEditor.impl.LoadTextUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.ReadonlyStatusHandler
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import com.intellij.util.concurrency.AppExecutorUtil
import es.nullptr.toast.notify
import es.nullptr.toast.project.ToastProject
import java.io.IOException

data class Edit(val range: TextRange, val text: String) {
	constructor(offset: Int, text: String) : this(TextRange(offset, offset), text)
}

fun currentText(file: VirtualFile): CharSequence = FileDocumentManager.getInstance().getCachedDocument(file)?.immutableCharSequence ?: LoadTextUtil.loadText(file)

fun CharSequence.with(edit: Edit): String = StringBuilder(this).replace(edit.range.startOffset, edit.range.endOffset, edit.text).toString()

class Changes(private val title: String) {
	private class New(val dir: VirtualFile, val path: String, val text: String)

	private class Change(val before: CharSequence) {
		var now = before.toString()
		val edits = ArrayList<Edit>()
	}

	private val edits = LinkedHashMap<VirtualFile, Change>()
	private val created = ArrayList<New>()
	private var focus: Pair<String, (String) -> Int>? = null

	fun text(file: VirtualFile): String = edits[file]?.now ?: currentText(file).toString()

	fun edit(file: VirtualFile, how: (String) -> Edit?) {
		val change = edits.getOrPut(file) { Change(currentText(file)) }
		val edit = how(change.now) ?: return
		change.now = change.now.with(edit)
		change.edits += edit
	}

	fun create(dir: VirtualFile, path: String, text: String) {
		created += New(dir, path, text)
	}

	fun focus(path: String, caret: (String) -> Int) {
		focus = path to caret
	}

	fun apply(project: Project): Boolean {
		val documents = FileDocumentManager.getInstance()
		if (ReadonlyStatusHandler.getInstance(project).ensureFilesWritable(edits.keys).hasReadonlyFiles()) return false
		for ((file, change) in edits) {
			if (!file.isValid || !StringUtil.equals(documents.getDocument(file)?.immutableCharSequence, change.before)) return fail(project, "${file.name} was changed in the meantime. Try it again.")
		}
		for (new in created) if (new.dir.findFileByRelativePath(new.path) != null) return fail(project, "There's a ${new.path.substringAfterLast('/')} already.")
		return try {
			val command = WriteCommandAction.writeCommandAction(project).withName(title)
			(if (edits.size + created.size > 1 || created.isNotEmpty()) command.withGlobalUndo() else command).run<IOException> {
				for (new in created) {
					val dir = VfsUtil.createDirectoryIfMissing(new.dir, new.path.substringBeforeLast('/', "")) ?: throw IOException("Can't make the folder of ${new.path}")
					val file = dir.createChildData(this, new.path.substringAfterLast('/'))
					VfsUtil.saveText(file, StringUtil.convertLineSeparators(new.text, separator(project, dir, file)))
				}
				for ((file, change) in edits) {
					val document = documents.getDocument(file)!!
					for (edit in change.edits) document.replaceString(edit.range.startOffset, edit.range.endOffset, edit.text)
					PsiDocumentManager.getInstance(project).commitDocument(document)
				}
			}
			open(project)
			true
		} catch (e: IOException) {
			fail(project, e.localizedMessage.orEmpty())
		}
	}

	private fun open(project: Project) {
		val (path, caret) = focus ?: return
		val file = edits.keys.firstOrNull { it.path == path } ?: created.firstNotNullOfOrNull { new -> new.dir.findFileByRelativePath(new.path)?.takeIf { it.path == path || new.path == path } } ?: return
		val offset = caret(currentText(file).toString()).coerceAtLeast(0)
		OpenFileDescriptor(project, file, offset).navigate(true)
	}

	private fun fail(project: Project, why: String): Boolean {
		notify(project, "$title didn't work", why, NotificationType.WARNING)
		return false
	}

	private fun separator(project: Project, dir: VirtualFile, file: VirtualFile): String =
		dir.children.firstOrNull { it != file && !it.isDirectory && it.extension in LIKE && it.length in 1..1_000_000 }?.let { LoadTextUtil.detectLineSeparator(it, true) }
			?: CodeStyle.getProjectOrDefaultSettings(project).lineSeparator

	companion object {
		private val LIKE = setOf("hpp", "cpp", "lua", "h", "cc", "cxx")

		fun <T> compute(project: Project, work: () -> T, then: (T) -> Unit) {
			ReadAction.nonBlocking<T> { work() }.expireWith(ToastProject.of(project)).finishOnUiThread(ModalityState.nonModal()) { then(it) }.submit(AppExecutorUtil.getAppExecutorService())
		}
	}
}
