package es.nullptr.toast.lua

import com.intellij.codeInsight.navigation.actions.GotoDeclarationHandler
import com.intellij.lua.psi.LuaElementTypes
import com.intellij.lua.psi.impl.LuaIndexExprImpl
import com.intellij.lua.psi.impl.LuaNameExprImpl
import com.intellij.lua.resolve.LuaScopeWalker
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiComment
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.PsiModificationTracker
import es.nullptr.toast.project.isGenerated

class LuaGoto : GotoDeclarationHandler {
	override fun getGotoDeclarationTargets(element: PsiElement?, offset: Int, editor: Editor): Array<PsiElement>? {
		val file = element?.containingFile ?: return null
		if (!isScript(file.project, file.virtualFile)) return null
		if (element is PsiComment) return type(element, offset, file)?.let { arrayOf(it) }
		marker(element, file)?.let { return arrayOf(it) }
		val literal = generateSequence(element) { it.parent }.take(2).firstOrNull { it.node.elementType == LuaElementTypes.LITERAL_EXPR } ?: return null
		return inString(literal, file).toTypedArray().ifEmpty { null }
	}

	private fun marker(element: PsiElement, file: PsiFile): PsiElement? {
		val expression = element.parent?.takeIf { it is LuaNameExprImpl || it is LuaIndexExprImpl && it.lastChild == element } ?: return null
		if (expression is LuaNameExprImpl && LuaScopeWalker.resolve(expression) != null || expression is LuaIndexExprImpl && expression.firstChild !is LuaNameExprImpl) return null
		val values = Values.of(file)
		if (expression is LuaIndexExprImpl && values.of(expression.firstChild) !is Shape.Global) return null
		val type = (values.of(expression) as? Shape.Named)?.takeIf { it.name == "TypeMarker" }?.of?.singleOrNull() as? Shape.Named ?: return null
		val classes = LuaClasses(file.project, ScriptFacts.of(file).notes)
		return NodeMember(element.text, "", file, false) { classes.find(type.name) }
	}

	private fun type(comment: PsiElement, offset: Int, file: PsiFile): PsiElement? {
		val at = offset - comment.textRange.startOffset
		val line = comment.text.let { text -> text.substring(text.lastIndexOf('\n', maxOf(0, at - 1)) + 1).substringBefore('\n') to at - (text.lastIndexOf('\n', maxOf(0, at - 1)) + 1) }
		if (!ANNOTATION.containsMatchIn(line.first)) return null
		val word = WORD.findAll(line.first).firstOrNull { line.second in it.range.first..it.range.last + 1 } ?: return null
		val classes = LuaClasses(file.project, ScriptFacts.of(file).notes)
		if (!classes.isType(word.value)) return null
		ScriptFacts.of(file).notes.classes[word.value]?.place?.let { own -> if (own.offset !in comment.textRange || own.offset + word.value.length < offset) return file.findElementAt(own.offset)?.let { NodeMember(word.value, "", file, false) { project -> file.virtualFile?.let { OpenFileDescriptor(project, it, own.offset) } } } }
		return NodeMember(word.value, "", file, false) { classes.find(word.value) }
	}

	private fun inString(literal: PsiElement, file: PsiFile): List<PsiElement> {
		val text = string(literal)?.ifEmpty { null } ?: return emptyList()
		val list = literal.parent?.takeIf { it.node.elementType == LuaElementTypes.LIST_ARGS || it.node.elementType == LuaElementTypes.SINGLE_ARG } ?: return emptyList()
		val call = list.parent
		val callee = call.firstChild as? LuaIndexExprImpl ?: return emptyList()
		val of = callee.firstChild ?: return emptyList()
		val index = arguments(call).indexOf(literal)
		val values = Values.of(file)
		return when (callee.name) {
			"find", "search" -> if (index == 0) values.start(of)?.let { from -> NodePaths(file.project).find(file.virtualFile, from, text).map { it.source }.distinct() }.orEmpty() else emptyList()
			"connect", "subscribe" -> if (index == 1) listOfNotNull(NodeCalls.function(file, text)) else emptyList()
			"call" -> if (index == 0) values.of(of)?.let { shape -> NodeCalls.of(file, values, shape)[text] }.orEmpty() else emptyList()
			else -> emptyList()
		}
	}

	private companion object {
		val ANNOTATION = Regex("^[ \\t]*---[ \\t]*@")
		val WORD = Regex("[A-Za-z_][\\w.]*")
	}
}

internal object NodeCalls {
	private class Attached(val file: VirtualFile, val types: List<String>)

	fun of(file: PsiFile, values: Values, shape: Shape): Map<String, List<PsiElement>> {
		val found = LinkedHashMap<String, MutableList<PsiElement>>()
		fun add(name: String, target: PsiElement) {
			found.getOrPut(name, ::ArrayList).let { if (target !in it) it += target }
		}
		if (shape == Shape.Self) for (function in LuaScript.of(file).functions) function(file, function.name)?.let { add(function.name, it) }
		else scripts(file.project, values, shape).forEach { script ->
			val psi = PsiManager.getInstance(file.project).findFile(script.file) ?: return@forEach
			for (function in LuaScript.of(psi).functions) function(psi, function.name)?.let { add(function.name, it) }
		}
		for ((name, member) in values.members(shape).orEmpty()) if (member.isMethod && name !in NodeMembers.BUILT_IN && name !in found) add(name, NodeMember(name, member.owner, file, true, member.find))
		return found
	}

	fun function(file: PsiFile, name: String): PsiElement? = LuaScript.of(file).function(name)?.let { file.findElementAt(it.range.startOffset) }

	private fun scripts(project: Project, values: Values, shape: Shape): List<Attached> {
		if (ApplicationManager.getApplication().isDispatchThread || DumbService.isDumb(project)) return emptyList()
		return all(project).filter { script -> script.types.any { values.isA(it, shape) } }
	}

	private fun all(project: Project): List<Attached> = CachedValuesManager.getManager(project).getCachedValue(project) {
		val files = FilenameIndex.getAllFilesByExt(project, "lua", GlobalSearchScope.projectScope(project)).filter { isScript(project, it) && !isGenerated(project, it) }.sortedBy { it.path }
		CachedValueProvider.Result.create(files.mapNotNull { file ->
			val script = PsiManager.getInstance(project).findFile(file)?.let(LuaScript::of) ?: return@mapNotNull null
			Attached(file, (ScriptNode(project, file, script).nodes.map { NodeMembers.luaPath(it.typeName) } + listOfNotNull(script.type?.base?.ifEmpty { null })).distinct())
		}, PsiModificationTracker.MODIFICATION_COUNT)
	}
}
