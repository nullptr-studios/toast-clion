package es.nullptr.toast.messages

import com.intellij.codeInsight.AutoPopupController
import com.intellij.codeInsight.completion.CompletionContributor
import com.intellij.codeInsight.completion.CompletionParameters
import com.intellij.codeInsight.completion.CompletionResultSet
import com.intellij.codeInsight.completion.PrefixMatcher
import com.intellij.codeInsight.editorActions.TypedHandlerDelegate
import com.intellij.codeInsight.lookup.LookupElementBuilder
import com.intellij.icons.AllIcons
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiFile
import es.nullptr.toast.assets.AssetIndex
import es.nullptr.toast.hierarchy.NodeFunctions
import es.nullptr.toast.project.ToastProject
import es.nullptr.toast.view.FileIcons

class CodeCompletion : CompletionContributor() {
	override fun fillCompletionVariants(parameters: CompletionParameters, result: CompletionResultSet) {
		val file = parameters.originalFile
		val extension = file.virtualFile?.extension?.lowercase()
		if (!hasCode(extension) || ToastProject.of(file.project).manifest == null) return
		val text = parameters.editor.document.immutableCharSequence
		val line = lineBefore(text, parameters.offset)
		val string = openString(line)
		if (string == null) {
			val event = (if (extension == "lua") EVENT_LUA else EVENT_CPP).find(line) ?: return
			val matching = result.withPrefixMatcher(event.groupValues[1])
			for (name in Messages(file.project).events()) matching.addElement(LookupElementBuilder.create(name).withTypeText("event").withIcon(AllIcons.Nodes.Class))
			return
		}
		if (extension == "lua" && LISTENS.containsMatchIn(line.dropLast(string.length + 1))) {
			val matching = result.withPrefixMatcher(string)
			for (name in NodeFunctions.inScript(text).keys) matching.addElement(LookupElementBuilder.create(name).withIcon(AllIcons.Nodes.Function))
			result.stopHere()
			return
		}
		val isUri = "://" in string
		if (!isUri && parameters.isAutoPopup) return
		val matching = result.withPrefixMatcher(UriMatcher(string))
		for (asset in AssetIndex.of(file.project).all) {
			matching.addElement(LookupElementBuilder.create(asset.uri).withPresentableText(asset.name).withTailText("  ${asset.uri.removeSuffix(asset.name)}", true).withTypeText(asset.type).withIcon(FileIcons.any(file.project, asset.file))
				.withInsertHandler { context, _ ->
					val rest = context.document.immutableCharSequence
					var end = context.tailOffset
					while (end < rest.length && rest[end] != '"' && rest[end] != '\'' && rest[end] != '\n') end++
					if (isUri && rest.getOrNull(end).let { it == '"' || it == '\'' }) context.document.deleteString(context.tailOffset, end)
				})
		}
		if (isUri) result.stopHere()
	}

	private class UriMatcher(prefix: String) : PrefixMatcher(prefix) {
		override fun prefixMatches(name: String): Boolean {
			val scheme = prefix.substringBefore("://", "")
			return name.startsWith(scheme) && name.substringAfter("://").contains(prefix.substringAfter("://"), ignoreCase = true)
		}

		override fun isStartMatch(name: String) = name.startsWith(prefix, ignoreCase = true)
		override fun cloneWithPrefix(prefix: String) = UriMatcher(prefix)
	}

	companion object {
		private val EVENT_LUA = Regex("\\bEvents\\.(\\w*)$")
		private val EVENT_CPP = Regex("\\b(?:send|subscribe)\\s*<\\s*(?:\\w+::)*(\\w*)$")
		private val LISTENS = Regex(":\\s*(?:subscribe|connect)\\s*\\([^\"'()]*,\\s*$")

		fun hasCode(extension: String?) = extension == "lua" || extension in MessageScanner.CPP_FILES

		fun lineBefore(text: CharSequence, offset: Int): String = text.subSequence(text.lastIndexOf('\n', offset - 1) + 1, offset).toString()

		fun openString(line: String): String? {
			var quote: Char? = null
			var start = 0
			var at = 0
			while (at < line.length) {
				val c = line[at]
				when {
					quote != null && c == '\\' -> at++
					quote == null && (c == '"' || c == '\'') -> {
						quote = c
						start = at + 1
					}
					c == quote -> quote = null
				}
				at++
			}
			return if (quote == null) null else line.substring(minOf(start, line.length))
		}
	}
}

class UriTyped : TypedHandlerDelegate() {
	override fun checkAutoPopup(charTyped: Char, project: Project, editor: Editor, file: PsiFile): Result {
		if (charTyped != '/' || !CodeCompletion.hasCode(file.virtualFile?.extension?.lowercase()) || ToastProject.of(project).manifest == null) return Result.CONTINUE
		val string = CodeCompletion.openString(CodeCompletion.lineBefore(editor.document.immutableCharSequence, editor.caretModel.offset)) ?: return Result.CONTINUE
		if ("://" !in "$string/") return Result.CONTINUE
		AutoPopupController.getInstance(project).scheduleAutoPopup(editor)
		return Result.STOP
	}
}
