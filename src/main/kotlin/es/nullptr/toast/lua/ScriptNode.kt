package es.nullptr.toast.lua

import com.intellij.openapi.fileEditor.impl.LoadTextUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiManager
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.util.indexing.FileBasedIndex
import es.nullptr.toast.assets.AssetIndex
import es.nullptr.toast.assets.Uid
import es.nullptr.toast.code.closing
import es.nullptr.toast.messages.MessageScanner
import es.nullptr.toast.reflect.NodeType
import es.nullptr.toast.reflect.ReflectDatabase
import es.nullptr.toast.scenes.SceneIndex
import es.nullptr.toast.scenes.Scenes
import es.nullptr.toast.tnode.TnodeElements
import es.nullptr.toast.tnode.TnodeField
import es.nullptr.toast.tnode.TnodeFile
import es.nullptr.toast.tnode.TnodeNode

class ScriptNode(private val project: Project, private val file: VirtualFile, val script: LuaScript) {
	private val reflected = ReflectDatabase.of(project)

	val nodes: List<TnodeNode> by lazy { Scenes(project).nodesWithScript(file) }

	val types: List<String>? by lazy { if (isOverridden) null else nodes.map { it.typeName }.distinct().takeIf { types -> types.all(::isComplete) } }

	val names: Set<String>? by lazy { names(script) }

	private val otherFunctions: Set<String>? by lazy {
		if (isOverridden) return@lazy null
		val own = AssetIndex.of(project).byFile(file)?.uid?.let(Uid::canonical)
		nodes.flatMap { it.scripts }.distinct().filter { it != own }.flatMap { uid ->
			val asset = AssetIndex.of(project).byUid(uid) ?: return@lazy null
			names(LuaScript.parse(LoadTextUtil.loadText(asset.file))) ?: return@lazy null
		}.toSet()
	}

	private val isOverridden: Boolean by lazy {
		val uid = AssetIndex.of(project).byFile(file)?.uid?.let(Uid::canonical) ?: return@lazy false
		val scenes = FileBasedIndex.getInstance().getContainingFiles(SceneIndex.NAME, "script $uid", GlobalSearchScope.projectScope(project))
		scenes.any { scene ->
			val psi = PsiManager.getInstance(project).findFile(scene) as? TnodeFile
			PsiTreeUtil.findChildrenOfType(psi, TnodeField::class.java).any { it.name == "m_scripts" && it.node.treeParent.elementType == TnodeElements.OVERRIDE && it.uids.any { each -> each.uid == uid } }
		}
	}

	private fun isComplete(type: String) = reflected.chain(type).lastOrNull()?.let { it.parent == null } == true

	private val possible: List<NodeType>?
		get() {
			if (nodes.isEmpty() && !isOverridden) {
				if ("toast::Node" !in reflected.types) return null
				val bases = script.type?.base?.let { base -> reflected.types.values.filter { luaName(it.name) == base } }.orEmpty()
				if (bases.isEmpty()) return reflected.types.values.toList()
				return reflected.types.values.filter { type -> bases.any { reflected.isA(type.name, it.name) } } + bases.flatMap { reflected.chain(it.name) }
			}
			return types?.flatMap { reflected.chain(it) }
		}

	fun lacksFunction(name: String, isEvent: Boolean): Boolean {
		if (name in (names ?: return false) || name in (otherFunctions ?: return false)) return false
		return isEvent || lacks(name) { type -> type.methods.any { it.name == name } }
	}

	fun lacksMember(name: String): Boolean {
		if (name in NodeMembers.BUILT_IN || name in (names ?: return false) || name in (otherFunctions ?: return false)) return false
		val hooks = NameIndex.files(project, "nodeProperty")
		if (NameIndex.files(project, "nodeFallback").isNotEmpty() || NameIndex.files(project, name).any { it in hooks }) return false
		return lacks(name) { type -> name in type.signals || type.methods.any { it.name == name } || type.fields.any { it.name.removePrefix("m_") == name.removePrefix("m_") } }
	}

	fun signals(): List<String> {
		val declared = Regex("\\b(?:${Regex.escape(script.module)}|self)\\.(\\w+)\\s*=\\s*Signal\\b").findAll(script.code).map { it.groupValues[1] }
		return (declared + types.orEmpty().flatMap { type -> reflected.chain(type).flatMap { it.signals } }).distinct().toList()
	}

	private fun lacks(name: String, has: (NodeType) -> Boolean): Boolean {
		val possible = possible ?: return false
		if (possible.any(has)) return false
		val headers = (NameIndex.files(project, name) + NameIndex.files(project, "m_$name")).filter { it.extension?.lowercase() in MessageScanner.CPP_FILES }.map { it.name }
		if (nodes.isEmpty()) return headers.isEmpty()
		val sources = possible.map { it.sourceFile.substringAfterLast('/') }.toSet()
		return headers.none { it in sources }
	}

	fun isSelf(offset: Int): Boolean = isSelf(script, offset)

	companion object {
		private val SELF = Regex("\\s*self\\b")
		private val OTHER_SELF = Regex("\\bfunction\\b[^()\\n]*\\(\\s*self\\b|\\bfunction\\s+[\\w.]*:|\\bself\\s*=(?!=)")
		private val KEY = Regex("(?<![\\w.])(\\w+)\\s*=(?!=)")

		fun luaName(type: String) = type.substringAfterLast("::")

		fun isSelf(script: LuaScript, offset: Int): Boolean {
			val function = script.functionAt(offset) ?: return false
			val code = script.code
			val open = code.indexOf('(', function.range.endOffset)
			if (open < 0 || offset < open) return false
			val header = code.subSequence(function.start, open + 1).toString()
			val isMethod = header.substringBeforeLast('(').trimEnd().let { it.startsWith("function") && ':' in it }
			if (!isMethod && SELF.matchAt(code, open + 1) == null) return false
			return OTHER_SELF.find(code.subSequence(open + 1, offset)) == null
		}

		private fun names(script: LuaScript): Set<String>? {
			val (code, module) = script.code to Regex.escape(script.module)
			val table = Regex("^(?:local[ \\t]+)?$module[ \\t]*=[ \\t]*\\{", RegexOption.MULTILINE).find(code) ?: return null
			if (Regex("\\b(?:$module|self)\\s*\\[[^\\]\\n]*]\\s*=(?!=)|\\brawset\\s*\\(\\s*(?:$module|self)\\b|[(,{=]\\s*$module\\s*(?:[,)};]|$)", RegexOption.MULTILINE).containsMatchIn(code)) return null
			val found = script.functions.mapTo(HashSet()) { it.name }
			for (member in script.members) {
				if (member.path.size == 1 && (member.path[0] == script.module || member.path[0] == "self") && ASSIGNED.matchAt(code, member.range.endOffset) != null) found += member.name
			}
			val open = table.range.last
			KEY.findAll(code.subSequence(open, closing(code, open))).mapTo(found) { it.groupValues[1] }
			return found
		}

		private val ASSIGNED = Regex("[ \\t]*(?:=(?!=)|,)")
	}
}
