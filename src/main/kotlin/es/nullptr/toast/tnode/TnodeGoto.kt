package es.nullptr.toast.tnode

import com.intellij.codeInsight.navigation.actions.GotoDeclarationHandler
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiManager
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.psi.util.elementType
import es.nullptr.toast.hierarchy.FunctionCall
import es.nullptr.toast.hierarchy.NodeFunctions
import es.nullptr.toast.lua.NodeMember
import es.nullptr.toast.lua.NodeMembers
import es.nullptr.toast.names.NameContext
import es.nullptr.toast.names.ScriptKind
import es.nullptr.toast.project.ToastProject
import es.nullptr.toast.reflect.NodeType
import es.nullptr.toast.reflect.ReflectDatabase
import es.nullptr.toast.uid.UidNavigation

class TnodeGoto : GotoDeclarationHandler {
	override fun getGotoDeclarationTargets(element: PsiElement?, offset: Int, editor: Editor): Array<PsiElement>? {
		val file = element?.containingFile as? TnodeFile ?: return null
		if (ToastProject.of(file.project).manifest == null) return null
		val node = PsiTreeUtil.getParentOfType(element, TnodeNode::class.java) ?: return null
		return when (element.elementType) {
			TnodeTokens.TYPE_NAME -> listOfNotNull(type(file, node.typeName))
			TnodeTokens.FIELD_NAME -> listOfNotNull(field(file, described(element) ?: node, element.text))
			TnodeTokens.LUA_PATH -> listOfNotNull(variable(node, element.text))
			TnodeTokens.STRING -> handler(file, element)
			else -> emptyList()
		}.toTypedArray().ifEmpty { null }
	}

	private fun chain(node: TnodeNode) = ReflectDatabase.of(node.project).chain(node.typeName)

	private fun type(file: TnodeFile, name: String): PsiElement? {
		val type = ReflectDatabase.of(file.project).type(name) ?: return null
		return NodeMember(type.name.substringAfterLast("::"), type.name, file, false) { NodeMembers.place(it, type.name, type.sourceFile) }
	}

	private fun field(file: TnodeFile, node: TnodeNode, name: String): PsiElement? {
		val types = chain(node)
		if (types.isEmpty()) return null
		fun has(type: NodeType) = name in type.signals || type.fields.any { it.name == name } || type.rootFields.any { it.name == name }
		types.firstOrNull(::has)?.let { type -> return NodeMember(name, type.name, file, false) { NodeMembers.declaration(it, type, name) } }
		signal(node, name)?.let { return it }
		return NodeMember(name, types.last().name, file, false) { project -> types.firstNotNullOfOrNull { NodeMembers.declaration(project, it, name) } }
	}

	private fun described(field: PsiElement): TnodeNode? {
		val line = generateSequence(field) { it.parent }.take(4).firstOrNull { it.elementType == TnodeElements.OVERRIDE } ?: return null
		return node(PsiTreeUtil.findChildOfType(line, TnodeUid::class.java) ?: return null)
	}

	private fun node(uid: TnodeUid): TnodeNode? = UidNavigation.targets(uid.project, uid.uid, uid.containingFile.originalFile).firstNotNullOfOrNull { it as? TnodeNode }

	private fun scripts(context: NameContext, node: TnodeNode): List<VirtualFile?> = context.scriptFiles(node.scripts, node.prefab)

	private fun member(context: NameContext, script: VirtualFile, name: String, vararg kinds: ScriptKind): PsiElement? {
		val member = context.script(script).members[name]?.takeIf { it.kind in kinds } ?: return null
		return PsiManager.getInstance(context.project).findFile(script)?.findElementAt(member.offset)
	}

	private fun signal(node: TnodeNode, name: String): PsiElement? {
		val context = NameContext(node.project)
		return scripts(context, node).firstNotNullOfOrNull { script -> script?.let { member(context, it, name, ScriptKind.SIGNAL) } }
	}

	private fun variable(node: TnodeNode, path: String): PsiElement? {
		val context = NameContext(node.project)
		val script = scripts(context, node).getOrNull(path.substringBefore(':').toIntOrNull() ?: return null) ?: return null
		return member(context, script, path.substringAfter(':').substringBefore('/'), ScriptKind.VARIABLE, ScriptKind.SIGNAL) ?: PsiManager.getInstance(node.project).findFile(script)
	}

	private fun handler(file: TnodeFile, text: PsiElement): List<PsiElement> {
		if (text.parent.elementType != TnodeElements.SIGNAL) return emptyList()
		val uid = generateSequence(text.prevSibling) { it.prevSibling }.firstOrNull { it is TnodeUid || it.elementType == TnodeTokens.STRING } as? TnodeUid ?: return emptyList()
		val node = node(uid) ?: return emptyList()
		val name = text.text.trim('"')
		val context = NameContext(file.project)
		val inScripts = scripts(context, node).mapNotNull { script -> script?.let { member(context, it, name, ScriptKind.FUNCTION) } }
		val inCpp = chain(node).firstOrNull { type -> type.methods.any { it.name == name } }?.let { type -> NodeMember(name, type.name, file, true) { NodeFunctions.find(it, FunctionCall(type.name, name)) } }
		return inScripts + listOfNotNull(inCpp)
	}
}