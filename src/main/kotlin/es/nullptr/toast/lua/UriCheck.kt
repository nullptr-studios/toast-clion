package es.nullptr.toast.lua

import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.util.text.EditDistance
import es.nullptr.toast.assets.AssetIndex
import es.nullptr.toast.checks.Check
import es.nullptr.toast.checks.CheckedFile
import es.nullptr.toast.checks.Problem
import es.nullptr.toast.code.withoutComments
import es.nullptr.toast.messages.CodeCompletion
import es.nullptr.toast.project.ToastProject

class UriCheck : Check {
	override fun appliesTo(extension: String) = CodeCompletion.hasCode(extension)

	override fun check(file: CheckedFile): List<Problem> {
		val roots = ToastProject.of(file.project).roots
		if (roots.isEmpty() || !file.text.contains("://") || file.file.name.endsWith(".d.lua")) return emptyList()
		val isLua = file.extension == "lua"
		val code = withoutComments(file.text, isLua)
		return strings(code).mapNotNull { range ->
			val uri = range.subSequence(file.text).toString()
			if (roots.none { uri.startsWith(it.prefix) } || !URI.matches(uri) || !isWhole(code, range, isLua) || MAKES.containsMatchIn(code.subSequence(maxOf(0, range.startOffset - 200), range.startOffset - 1))) return@mapNotNull null
			problem(file.project, uri, range)
		}
	}

	private fun problem(project: Project, uri: String, range: TextRange): Problem? {
		val toast = ToastProject.of(project)
		val found = toast.fileOf(uri)
		if (found != null) {
			val exact = toast.uriOf(found)
			return if (exact == null || exact == uri || !exact.equals(uri, ignoreCase = true)) null
			else Problem(range, "The asset is called $exact, and upper and lower case matter", fixes = listOf(TextFix.replace("Change to '$exact'", range, uri, exact)))
		}
		val closest = closest(project, uri)
		if (closest == null && uri.startsWith("core://")) return null
		return Problem(range, "There's no asset $uri", fixes = listOfNotNull(closest?.let { TextFix.replace("Change to '$it'", range, uri, it) }))
	}

	private fun closest(project: Project, uri: String): String? {
		val extension = uri.substringAfterLast('.')
		val all = AssetIndex.of(project).all.map { it.uri }.filter { it.substringAfterLast('.').equals(extension, ignoreCase = true) }
		val moved = all.filter { it.substringAfterLast('/').equals(uri.substringAfterLast('/'), ignoreCase = true) }
		if (moved.isNotEmpty()) return moved.singleOrNull()
		val limit = maxOf(2, uri.substringAfter("://").length / 6)
		val near = all.map { it to EditDistance.optimalAlignment(it, uri, false) }.filter { it.second <= limit }.sortedBy { it.second }
		return near.firstOrNull()?.takeIf { near.size == 1 || near[1].second > it.second }?.first
	}

	private fun strings(code: CharSequence): List<TextRange> {
		val found = ArrayList<TextRange>()
		var at = 0
		while (at < code.length) {
			val c = code[at]
			if (c == '"' || c == '\'' && (at == 0 || !code[at - 1].isLetterOrDigit())) {
				var end = at + 1
				while (end < code.length && code[end] != c && code[end] != '\n') end++
				if (end < code.length && code[end] == c && end > at + 1) found += TextRange(at + 1, end)
				at = end
			}
			at++
		}
		return found
	}

	private fun isWhole(code: CharSequence, range: TextRange, isLua: Boolean): Boolean {
		val before = code.subSequence(0, range.startOffset - 1).trimEnd()
		val after = code.subSequence(range.endOffset + 1, code.length).trimStart()
		if (isLua) return !before.endsWith("..") && !after.startsWith("..") && !after.startsWith(":")
		return before.lastOrNull().let { it != '+' && it != '"' && it != '/' } && after.firstOrNull().let { it != '+' && it != '"' && it != '/' && it?.isLetter() != true }
	}

	private companion object {
		val URI = Regex("[A-Za-z_][\\w-]*://(?:[^/%*?{}<>|$\\\\\"'#:]+/)*[^/%*?{}<>|$\\\\\"'#:]+\\.\\w+")

		val MAKES = Regex("\\b\\w*(?:save|write|create|export|exists|remove|delete)\\w*\\s*\\([^()]*$", RegexOption.IGNORE_CASE)
	}
}
