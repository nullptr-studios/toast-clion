package es.nullptr.toast.lua

import com.intellij.codeInsight.AutoPopupController
import com.intellij.codeInsight.completion.CompletionContributor
import com.intellij.codeInsight.completion.CompletionParameters
import com.intellij.codeInsight.completion.CompletionResultSet
import com.intellij.codeInsight.completion.InsertHandler
import com.intellij.codeInsight.completion.PrioritizedLookupElement
import com.intellij.codeInsight.editorActions.TypedHandlerDelegate
import com.intellij.codeInsight.lookup.LookupElement
import com.intellij.codeInsight.lookup.LookupElementBuilder
import com.intellij.icons.AllIcons
import com.intellij.lua.psi.LuaElementTypes
import com.intellij.lua.psi.impl.LuaIndexExprImpl
import com.intellij.lua.psi.impl.LuaNameExprImpl
import com.intellij.lua.psi.impl.LuaTableFieldImpl
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiFile
import es.nullptr.toast.messages.CodeCompletion
import es.nullptr.toast.reflect.ReflectDatabase
import es.nullptr.toast.view.NodeIcons

class LuaCompletion : CompletionContributor() {
	override fun fillCompletionVariants(parameters: CompletionParameters, result: CompletionResultSet) {
		val file = parameters.originalFile
		if (!isScript(file.project, file.virtualFile)) return
		val text = parameters.editor.document.immutableCharSequence
		val line = CodeCompletion.lineBefore(text, parameters.offset)
		CodeCompletion.openString(line)?.let { typed ->
			val before = line.dropLast(typed.length + 1)
			if (CALLS.containsMatchIn(before)) return calls(parameters, typed, result)
			val call = FINDS.find(before) ?: return
			return nodes(file, call.groupValues[1], typed, result)
		}
		if (MATH.containsMatchIn(line)) for (name in ANGLES) result.addElement(LookupElementBuilder.create(name).withIcon(AllIcons.Nodes.Function).withTailText("(x)", true).withTypeText("number"))
		val function = FUNCTION.find(line) ?: return keys(parameters, result)
		val script = LuaScript.parse(text)
		if (function.groupValues[1] != script.module) return
		val matching = result.withPrefixMatcher(function.groupValues[3])
		Lifecycle.missing(script).forEachIndexed { i, callback ->
			val element = LookupElementBuilder.create(callback.name).withIcon(AllIcons.Nodes.Function).withTailText("()", true).withTypeText(callback.runs)
				.withInsertHandler(body(if (function.groupValues[2] == ".") "self" else "", NewFunction.indent(text)))
			matching.addElement(PrioritizedLookupElement.withPriority(element, 100.0 - i))
		}
	}

	private fun calls(parameters: CompletionParameters, typed: String, result: CompletionResultSet) {
		val literal = generateSequence(parameters.position) { it.parent }.take(2).firstOrNull { it.node.elementType == LuaElementTypes.LITERAL_EXPR } ?: return
		val of = (literal.parent?.parent?.firstChild as? LuaIndexExprImpl)?.firstChild ?: return
		val values = Values.of(parameters.position.containingFile)
		val matching = result.withPrefixMatcher(typed)
		for ((name, targets) in NodeCalls.of(parameters.originalFile, values, values.of(of) ?: return)) {
			val target = targets.first()
			matching.addElement(LookupElementBuilder.create(name).withIcon(AllIcons.Nodes.Function).withTypeText((target as? NodeMember)?.owner ?: target.containingFile.name))
		}
		result.stopHere()
	}

	private fun keys(parameters: CompletionParameters, result: CompletionResultSet) {
		val name = parameters.position.parent as? LuaNameExprImpl ?: parameters.position.parent ?: return
		val field = (if (name is LuaTableFieldImpl) name else name.parent as? LuaTableFieldImpl) ?: return
		if (field.firstChild != name && field != name || field.name != null && field != name) return
		val table = field.parent?.takeIf { it.node.elementType == LuaElementTypes.TABLE_EXPR } ?: return
		val values = Values.of(table.containingFile)
		val members = values.expected(table)?.takeIf { it is Shape.Named || it is Shape.Fields }?.let(values::members) ?: return
		val there = table.children.mapNotNullTo(HashSet()) { (it as? LuaTableFieldImpl)?.takeIf { each -> each != field }?.name }
		for ((key, member) in members) if (key !in there && (!member.isMethod || member.owner != "Node")) {
			val element = LookupElementBuilder.create(key).withIcon(AllIcons.Nodes.Field).withTypeText(member.shape.toString()).withInsertHandler { context, _ ->
				val text = context.document.immutableCharSequence
				val next = (context.tailOffset until text.length).firstOrNull { text[it] != ' ' }?.let { text[it] }
				if (next != '=') {
					context.document.insertString(context.tailOffset, " = ")
					context.editor.caretModel.moveToOffset(context.tailOffset)
				}
			}
			result.addElement(PrioritizedLookupElement.withPriority(element, 100.0))
		}
	}

	private fun nodes(file: PsiFile, of: String, typed: String, result: CompletionResultSet) {
		val from = when (of.substringAfter(':', "").substringBefore('(').trim()) {
			"" -> NodePaths.From.NODE
			"parent" -> NodePaths.From.PARENT
			else -> NodePaths.From.ROOT
		}
		val before = typed.substringBeforeLast('/', "")
		val project = file.project
		ReflectDatabase.of(project).types
		val matching = result.withPrefixMatcher(typed.substringAfterLast('/'))
		for (choice in NodePaths(project).choices(file.virtualFile, from, before)) {
			val name = choice.path.substringAfterLast('/')
			val tail = (if (choice.count > 1) " (${choice.count})" else "") + if (choice.parents.isEmpty()) "" else "  ${choice.parents}"
			matching.addElement(LookupElementBuilder.create(choice.path).withLookupString(name).withPresentableText(choice.path).withTailText(tail, true).withTypeText(ScriptNode.luaName(choice.type)).withIcon(NodeIcons.of(project, choice.type)))
		}
		if (before.isEmpty() && of == "self") for ((name, what) in PLACES) {
			val element = LookupElementBuilder.create("$name/").withTypeText(what).withIcon(AllIcons.Nodes.Folder)
				.withInsertHandler { context, _ -> if (name != "global") AutoPopupController.getInstance(project).scheduleAutoPopup(context.editor) }
			matching.addElement(PrioritizedLookupElement.withPriority(element, -1.0))
		}
		result.stopHere()
	}

	private fun body(parameters: String, indent: String) = InsertHandler<LookupElement> { context, _ ->
		val at = context.tailOffset
		if (context.document.immutableCharSequence.let { text -> (at until text.length).firstOrNull { text[it] != ' ' }?.let { text[it] } } == '(') return@InsertHandler
		context.document.insertString(at, "($parameters)\n$indent\nend")
		context.editor.caretModel.moveToOffset(at + parameters.length + 3 + indent.length)
	}

	companion object {
		private val FUNCTION = Regex("^\\s*function\\s+(\\w+)([.:])(\\w*)$")

		private val FINDS = Regex("(?<![\\w.:])(self(?:\\s*:\\s*(?:root|parent)\\s*\\(\\s*\\))?)\\s*:\\s*(?:find|search)\\s*\\(?\\s*$")
		private val CALLS = Regex("[\\w)\\]]\\s*:\\s*call\\s*\\(?\\s*$")
		private val MATH = Regex("(?<![\\w.:])math\\.\\w*$")
		internal val ANGLES = setOf("deg", "rad")
		private val PLACES = listOf("root" to "top of the tree", "world" to "root of the scene", "global" to "global nodes")

		fun opensAfter(line: String): Boolean {
			val typed = CodeCompletion.openString(line) ?: return FUNCTION.matches(line)
			val before = line.dropLast(typed.length + 1)
			return typed.isEmpty() && CALLS.containsMatchIn(before) || (typed.isEmpty() || typed.endsWith('/')) && FINDS.containsMatchIn(before)
		}
	}
}

class LuaTyped : TypedHandlerDelegate() {
	override fun checkAutoPopup(charTyped: Char, project: Project, editor: Editor, file: PsiFile): Result {
		if (charTyped !in ":.\"'/" || !isScript(project, file.virtualFile)) return Result.CONTINUE
		if (!LuaCompletion.opensAfter(CodeCompletion.lineBefore(editor.document.immutableCharSequence, editor.caretModel.offset) + charTyped)) return Result.CONTINUE
		AutoPopupController.getInstance(project).scheduleAutoPopup(editor)
		return Result.STOP
	}
}
