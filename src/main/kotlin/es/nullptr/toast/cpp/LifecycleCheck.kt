package es.nullptr.toast.cpp

import com.intellij.codeInsight.intention.FileModifier
import com.intellij.codeInsight.intention.IntentionAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiFile
import es.nullptr.toast.checks.Check
import es.nullptr.toast.checks.CheckedFile
import es.nullptr.toast.checks.Problem
import es.nullptr.toast.checks.Severity
import es.nullptr.toast.reflect.ReflectDatabase

internal class MoveStatement(private val file: VirtualFile, private val before: CharSequence, private val type: String, private val statement: TextRange, private val function: String) : IntentionAction {
	override fun getText() = "Move to $function()"
	override fun getFamilyName() = "Move to another lifecycle function"
	override fun isAvailable(project: Project, editor: Editor?, file: PsiFile?) = editor != null && StringUtil.equals(editor.document.immutableCharSequence, before)
	override fun startInWriteAction() = false

	override fun generatePreview(project: Project, editor: Editor, file: PsiFile) = com.intellij.codeInsight.intention.preview.IntentionPreviewInfo.EMPTY
	override fun getFileModifierForPreview(target: PsiFile): FileModifier? = null

	override fun invoke(project: Project, editor: Editor?, file: PsiFile?) = Changes.compute(project, { work(project) }) { it?.apply(project) }

	private fun work(project: Project): Changes? {
		val text = currentText(file)
		if (!StringUtil.equals(text, before)) return null
		val node = NodeClasses.inFile(project, file, text).firstOrNull { it.type.fullName == type } ?: return null
		val indent = CppEdits.indentAt(text, statement.startOffset)
		val lines = statement.substring(text.toString()).lines().joinToString("\n") { it.removePrefix(indent) }
		val changes = Changes("Move to $function()")
		changes.edit(file) {
			val from = CppEdits.lineStart(it, statement.startOffset)
			val to = CppEdits.lineEnd(it, statement.endOffset)
			val isAlone = it.substring(from, statement.startOffset).isBlank() && it.substring(statement.endOffset, to).isBlank()
			Edit(if (isAlone) TextRange(from, minOf(to + 1, it.length)) else statement, "")
		}
		NodeEditor(changes, node).addTo(function, lines)
		return changes
	}
}

class LifecycleCheck : Check {
	override fun appliesTo(extension: String) = extension in NodeClasses.HEADERS || extension in NodeClasses.SOURCES

	override fun check(file: CheckedFile): List<Problem> {
		if (!NodeClasses.isOwn(file.project, file.file)) return emptyList()
		val isHeader = file.extension in NodeClasses.HEADERS
		if (isHeader && "ToastNode" !in file.text) return emptyList()
		val database = ReflectDatabase.of(file.project)
		return NodeClasses.inFile(file.project, file.file, file.text).flatMap { node ->
			val bodies = if (isHeader) node.type.methods.mapNotNull { method -> method.body?.let { method.name to it } } else CppEdits.definitions(node.sourceCode!!, node.type).map { it.name to it.body }
			val code = if (isHeader) node.headerCode else node.sourceCode!!
			val above = node.type.bases.map { it.name } + node.type.bases.flatMap { base -> database.chain(base.name).ifEmpty { database.chain("${node.type.namespace?.fullName}::${base.name}") } }.map { it.name }
			bodies.filter { it.first in TickScanner.LIFECYCLE }.flatMap { (name, body) -> Body(file.file, code, node.type, above.map { it.substringAfterLast("::") }.toSet(), name, body).check() }
		}
	}

	internal class Body(private val file: VirtualFile, private val code: CppFile, private val type: CppType, private val bases: Set<String>, private val name: String, private val body: TextRange) {
		private val found = ArrayList<Problem>()
		private val lambdas = lambdas()

		fun check(): List<Problem> {
			for (match in Regex("(?:\\b\\w+\\s*::\\s*)*\\b(\\w+)\\s*::\\s*$name\\s*\\(\\s*\\)").findAll(inside())) {
				if (match.groupValues[1] !in bases) continue
				val range = TextRange(body.startOffset + match.range.first, body.startOffset + match.range.last + 1)
				val statement = statement(range)?.takeIf { it.substring(code.code.toString()).removeSuffix(";").trim() == match.value }
				found += Problem(range, "The engine already runs ${match.groupValues[1]}::$name() before this one, so this runs it twice", Severity.WARNING, listOfNotNull(statement?.let { TextFix("Remove the call", code.text, listOf(Edit(line(it), ""))) }))
			}
			when (name) {
				"load" -> {
					calls(TREE) { call, _, _ -> report(call, "In load() the tree isn't linked yet, so ${call.substring(code.text.toString())}() finds nothing. init() is the first function where parents and children exist", Severity.WARNING, "init") }
					val boxes = type.fields.filter { BOX.containsMatchIn(it.type) && it.has("Reflect") }.map { it.name }
					if (boxes.isNotEmpty()) for (match in Regex("(?<![\\w.>:])(${boxes.joinToString("|")})\\s*(?:->|\\.\\s*exists\\b)").findAll(inside())) {
						val range = TextRange.from(body.startOffset + match.range.first, match.groupValues[1].length)
						if (range.startOffset !in lambdas) report(range, "In load() ${match.groupValues[1]} is still empty: saved nodes are filled in once the tree is linked. init() is the first function that can use it", Severity.WARNING, "init")
					}
				}
				"init" -> {
					calls(MAKERS) { call, _, _ -> report(call, "A node that's loaded with its scene isn't in the running tree yet in init(), so ${call.substring(code.text.toString())}() returns an empty Box. It works from begin() on", Severity.WARNING, "begin") }
					calls(listOf("find", "search")) { call, open, close ->
						val query = code.text.subSequence(open + 1, close).trim()
						if (OUTSIDE.containsMatchIn(query)) report(call, "Nodes outside of this prefab may not be there yet in init(). Look them up in begin()", Severity.WEAK, "begin")
					}
				}
			}
			return found
		}

		private fun inside() = code.code.subSequence(body.startOffset, body.endOffset)

		private fun report(range: TextRange, message: String, severity: Severity, target: String) {
			val statement = statement(range)?.takeIf { canMove(it) }
			found += Problem(range, message, severity, listOfNotNull(statement?.let { MoveStatement(file, code.text, type.fullName, it, target) }))
		}

		private fun calls(names: List<String>, found: (TextRange, Int, Int) -> Unit) {
			val own = names.filter { name -> type.methods.none { it.name == name } }
			if (own.isEmpty()) return
			for (match in Regex("(?<![\\w.>:])(?:this\\s*->\\s*)?(${own.joinToString("|")})\\s*(?:<[^;(){}]*>\\s*)?\\(").findAll(inside())) {
				val name = match.groups[1]!!
				val at = body.startOffset + match.range.first
				val word = Regex("(\\w+|[>&*])\\s+$").find(code.code.subSequence(maxOf(0, at - 40), at))?.groupValues?.get(1)
				if (at in lambdas || word != null && word !in BEFORE_CALL) continue
				val open = body.startOffset + match.range.last
				found(TextRange.from(body.startOffset + name.range.first, name.value.length), open, es.nullptr.toast.code.closing(code.code, open))
			}
		}

		private fun lambdas(): Set<Int> {
			val inner = HashSet<Int>()
			var at = body.startOffset + 1
			while (at < body.endOffset) {
				if (code.code[at] == '[' && at !in inner) {
					val before = code.code.subSequence(body.startOffset, at).trimEnd().lastOrNull()
					if (before == null || !(before.isLetterOrDigit() || before in "_)]")) {
						val rest = Regex("\\]\\s*(?:\\([^{;]*\\))?[^{;()]*\\{").matchAt(code.code, es.nullptr.toast.code.closing(code.code, at))
						if (rest != null) for (i in rest.range.last..es.nullptr.toast.code.closing(code.code, rest.range.last)) inner += i
					}
				}
				at++
			}
			return inner
		}

		private fun statement(range: TextRange): TextRange? {
			var from = body.startOffset + 1
			var at = from
			while (at < body.endOffset - 1) {
				when (code.code[at]) {
					'(', '[', '{' -> {
						val close = es.nullptr.toast.code.closing(code.code, at)
						if (code.code[at] == '{' && code.code.subSequence(from, at).trimEnd().lastOrNull().let { it == ')' || it == null || code.code.subSequence(from, at).trimEnd().endsWith("else") }) {
							if (range.startOffset in from..close) return null
							from = close + 1
						}
						at = close
					}
					';' -> {
						if (range.startOffset in from..at) {
							while (code.code[from].isWhitespace()) from++
							return TextRange(from, at + 1)
						}
						from = at + 1
					}
				}
				at++
			}
			return null
		}

		private fun line(range: TextRange): TextRange {
			val from = CppEdits.lineStart(code.text, range.startOffset)
			val to = CppEdits.lineEnd(code.text, range.endOffset)
			return if (code.text.subSequence(from, range.startOffset).isBlank() && code.text.subSequence(range.endOffset, to).isBlank()) TextRange(from, minOf(to + 1, code.text.length)) else range
		}

		private fun canMove(statement: TextRange): Boolean {
			val text = statement.substring(code.code.toString())
			if (KEYWORD.containsMatchIn(text) || DECLARATION.containsMatchIn(text)) return false
			val before = code.code.substring(body.startOffset + 1, statement.startOffset)
			val after = code.code.substring(statement.endOffset, body.endOffset)
			if (Regex("\\breturn\\b").containsMatchIn(before)) return false
			val words = Regex("[A-Za-z_]\\w*").findAll(text).map { it.value }.toSet()
			val locals = DECLARATION.findAll(before).map { it.groupValues[1] } + Regex("\\bauto\\b[\\s&]*\\[([^\\]]*)]").findAll(before).flatMap { it.groupValues[1].split(',') }.map { it.trim() }
			val assigned = Regex("^\\s*(?:this\\s*->\\s*)?(\\w+)\\s*=[^=]").find(text)?.groupValues?.get(1)
			return locals.none { it in words } && (assigned == null || !Regex("\\b$assigned\\b").containsMatchIn(after))
		}
	}

	private companion object {
		val TREE = listOf("parent", "children", "childrenSnapshot", "root", "find", "search", "searchType", "childrenOfType")
		val MAKERS = listOf("create", "spawn")
		val BEFORE_CALL = setOf("return", "else", "do", "not", "and", "or", "co_return", "&", "*", ">")
		val BOX = Regex("^(?:toast::)?Box\\s*<")
		val OUTSIDE = Regex("^\"(?:world|global)[\"/:]")
		val KEYWORD = Regex("^\\s*(?:if|for|while|do|switch|return|else|try|throw|case|goto)\\b")
		val DECLARATION = Regex("(?:^|(?<=[;{}(]))\\s*(?:(?:const|static|constexpr)\\s+)*(?!return\\b|else\\b|delete\\b|throw\\b)(?:auto|[A-Za-z_][\\w:]*(?:<[^;]*?>)?)[\\s&*]+(\\w+)\\s*(?:[=({;:]|$)")
	}
}
