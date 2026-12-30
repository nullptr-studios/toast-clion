package es.nullptr.toast.lua

import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiManager
import es.nullptr.toast.assets.AssetIndex
import es.nullptr.toast.scenes.Scenes
import es.nullptr.toast.tnode.TnodeFile
import es.nullptr.toast.tnode.TnodeNode

class SceneNode(val name: String, val type: String, val parent: SceneNode?, val source: TnodeNode) {
	val children = ArrayList<SceneNode>()
	val root: SceneNode get() = generateSequence(this) { it.parent }.last()

	fun below(): Sequence<SceneNode> = children.asSequence().flatMap { sequenceOf(it) + it.below() }

	fun find(name: String): SceneNode? = if (this.name == name) this else children.firstNotNullOfOrNull { it.find(name) }
}

data class NodeChoice(val path: String, val type: String, val parents: String, val count: Int)

class NodePaths(private val project: Project) {
	enum class From { NODE, PARENT, ROOT }

	private fun starts(script: VirtualFile, from: From): List<SceneNode> = Scenes(project).nodesWithScript(script).groupBy { it.containingFile as TnodeFile }.flatMap { (file, nodes) ->
		val made = HashMap<TnodeNode, SceneNode>()
		tree(file, null, null, emptySet(), made)
		nodes.mapNotNull { made[it] }.mapNotNull {
			when (from) {
				From.NODE -> it
				From.PARENT -> it.parent
				From.ROOT -> it.root
			}
		}
	}

	private fun tree(file: TnodeFile, parent: SceneNode?, instance: TnodeNode?, open: Set<VirtualFile>, made: MutableMap<TnodeNode, SceneNode>): SceneNode? {
		val nodes = file.nodes
		val root = nodes.firstOrNull() ?: return null
		val below = nodes.drop(1).groupBy { it.parentUid }
		val placed = HashSet<TnodeNode>()
		fun add(node: TnodeNode, parent: SceneNode?): SceneNode {
			val shown = if (node == root && instance != null) instance else node
			val prefab = node.prefab?.let { AssetIndex.of(project).byUid(it)?.file }?.takeIf { it !in open && it != file.virtualFile }
			val psi = prefab?.let { PsiManager.getInstance(project).findFile(it) as? TnodeFile }
			val result = (if (psi != null) tree(psi, parent, shown, open + file.virtualFile, HashMap()) else null) ?: SceneNode(shown.name, shown.typeName, parent, shown)
			if (placed.add(node)) made[node] = result
			for (child in node.uid?.let { below[it] }.orEmpty()) if (child !in placed) result.children += add(child, result)
			return result
		}
		return add(root, parent)
	}

	fun find(script: VirtualFile, from: From, path: String): List<SceneNode> {
		var segments = path.removePrefix("node://").split('/').filter { it.isNotEmpty() }
		val scope = when (segments.firstOrNull()) {
			"global" -> return emptyList()
			"root", "world" -> From.ROOT.also { segments = segments.drop(1) }
			else -> from
		}
		return starts(script, scope).mapNotNull { start -> segments.fold(start as SceneNode?) { at, name -> at?.find(name) } }
	}

	fun choices(script: VirtualFile, from: From, before: String): List<NodeChoice> {
		val found = LinkedHashMap<String, NodeChoice>()
		for (base in find(script, from, before)) {
			val nodes = base.below().filter { '/' !in it.name && it.name.isNotEmpty() }.toList()
			for (node in nodes) {
				val path = path(base, node) ?: continue
				val parents = generateSequence(node.parent) { it.parent }.takeWhile { it != base }.map { it.name }.toList().reversed().joinToString("/")
				found.putIfAbsent(path, NodeChoice(path, node.type, parents, node.parent!!.children.count { it.name == node.name }))
			}
		}
		return found.values.toList()
	}

	private fun path(base: SceneNode, node: SceneNode): String? {
		val names = ArrayList<String>()
		for (each in generateSequence(node) { it.parent }.takeWhile { it != base }) {
			names.add(0, each.name)
			val found = names.fold(base as SceneNode?) { at, name -> at?.find(name) } ?: continue
			if (found === node || found.parent === node.parent && found.name == node.name) return names.joinToString("/")
		}
		return null
	}
}
