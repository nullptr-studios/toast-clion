package es.nullptr.toast.lua

import com.intellij.codeInsight.intention.IntentionAction
import com.intellij.codeInsight.intention.preview.IntentionPreviewUtils
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiFile
import es.nullptr.toast.project.ToastProject

data class Edit(val range: TextRange, val text: String, val caret: Int? = null) {
	companion object {
		fun apply(document: Document, edits: List<Edit>): Int? {
			var caret: Int? = null
			for (edit in edits.sortedByDescending { it.range.startOffset }) {
				document.replaceString(edit.range.startOffset, edit.range.endOffset, edit.text)
				caret = if (edit.caret != null) edit.range.startOffset + edit.caret else caret?.plus(edit.text.length - edit.range.length)
			}
			return caret
		}
	}
}

data class TextFix(private val title: String, private val edits: (CharSequence) -> List<Edit>) : IntentionAction {
	override fun getText() = title
	override fun getFamilyName() = title
	override fun startInWriteAction() = true
	override fun isAvailable(project: Project, editor: Editor?, file: PsiFile?) = editor != null && edits(editor.document.immutableCharSequence).isNotEmpty()

	override fun invoke(project: Project, editor: Editor, file: PsiFile) {
		val caret = Edit.apply(editor.document, edits(editor.document.immutableCharSequence)) ?: return
		if (!IntentionPreviewUtils.isIntentionPreviewActive()) goTo(editor, caret)
	}

	companion object {
		fun replace(title: String, range: TextRange, old: String, new: String) = TextFix(title) { text ->
			if (range.endOffset <= text.length && range.subSequence(text).toString() == old) listOf(Edit(range, new)) else emptyList()
		}

		fun create(title: String, function: NewFunction) = TextFix(title) { text ->
			val script = LuaScript.parse(text)
			if (script.function(function.name) == null) listOf(NewFunction.insert(script, listOf(function))) else emptyList()
		}

		fun goTo(editor: Editor, offset: Int) {
			editor.caretModel.moveToOffset(offset)
			editor.selectionModel.removeSelection()
			editor.scrollingModel.scrollToCaret(ScrollType.MAKE_VISIBLE)
		}
	}
}

data class NewFunction(val name: String, val parameters: List<String> = emptyList(), val comments: List<String> = emptyList(), val hint: String = "") {
	companion object {
		private val INDENT = Regex("^(\\t| {2,8})\\S", RegexOption.MULTILINE)

		fun indent(text: CharSequence): String = INDENT.find(text)?.groupValues?.get(1) ?: "\t"

		fun insert(script: LuaScript, functions: List<NewFunction>): Edit {
			val at = script.insertion
			val before = script.text.subSequence(0, at)
			val indent = indent(script.text)
			val out = StringBuilder(when {
				before.isBlank() || before.endsWith("\n\n") -> ""
				before.endsWith("\n") -> "\n"
				else -> "\n\n"
			})
			var caret = 0
			functions.forEachIndexed { i, function ->
				if (i > 0) out.append("\n\n")
				for (line in function.comments) out.append(line).append('\n')
				out.append("function ${script.module}:${function.name}(${function.parameters.joinToString()})\n")
				if (function.hint.isNotEmpty()) out.append("$indent-- ${function.hint}\n")
				out.append(indent)
				if (i == 0) caret = out.length
				out.append("\nend")
			}
			out.append(if (at < script.text.length) "\n\n" else "\n")
			return Edit(TextRange(at, at), out.toString(), caret)
		}
	}
}

internal fun CharSequence.endsWith(end: String) = length >= end.length && subSequence(length - end.length, length).toString() == end

internal fun isScript(project: Project, file: VirtualFile?) = file?.extension?.lowercase() == "lua" && !file.name.endsWith(".d.lua") && ToastProject.of(project).manifest != null
