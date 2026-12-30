package es.nullptr.toast.hierarchy

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import es.nullptr.toast.tnode.TnodeFile

data class LiveNode(val id: String, val uid: String, val parent: String?, val index: Int, val name: String, val type: String, val enabled: Boolean, val scripts: List<String>)

class Hierarchy private constructor(val nodes: Map<String, LiveNode>) {
	private val children: Map<String?, List<LiveNode>> = nodes.values.groupBy { node -> node.parent?.takeIf(nodes::containsKey) }.mapValues { (_, list) -> list.sortedBy { it.index } }

	val roots: List<LiveNode> get() = children[null].orEmpty()

	fun childrenOf(id: String): List<LiveNode> = children[id].orEmpty()

	fun after(message: JsonObject): Hierarchy {
		val next = if (message["full"]?.asBoolean == true) LinkedHashMap() else LinkedHashMap(nodes)
		for (id in message["removed"].list()) next.remove(id.asString)
		for (each in message["nodes"].list()) node(each.asJsonObject)?.let { next[it.id] = it }
		return Hierarchy(next)
	}

	fun changedIn(next: Hierarchy): Set<String>? {
		if (roots.map { it.id } != next.roots.map { it.id }) return null
		val changed = HashSet<String>()
		for ((id, node) in next.nodes) {
			val old = nodes[id]
			if (old == node) continue
			node.parent?.let(changed::add)
			if (old != null) {
				changed += id
				if (old.parent != node.parent) old.parent?.let(changed::add)
			}
			if (changed.size > MANY) return null
		}
		for ((id, node) in nodes) if (id !in next.nodes) node.parent?.let(changed::add)
		changed.retainAll(next.nodes.keys)
		return changed.takeIf { it.size <= MANY }
	}

	companion object {
		private const val MANY = 50
		val EMPTY = Hierarchy(emptyMap())

		fun of(file: TnodeFile, uriOf: (uid: String) -> String?): Hierarchy {
			val all = file.nodes
			val known = all.mapNotNull { it.uid }.toSet()
			val nodes = LinkedHashMap<String, LiveNode>()
			for ((i, node) in all.withIndex()) {
				val uid = node.uid ?: "?$i"
				val id = generateSequence(0) { it + 1 }.map { if (it == 0) uid else "$uid#$it" }.first { it !in nodes }
				nodes[id] = LiveNode(id, uid, node.parentUid?.takeIf { it in known }, i, node.name, node.typeName, node.isEnabled, node.scripts.mapNotNull(uriOf))
			}
			return Hierarchy(nodes)
		}

		private fun JsonElement?.list(): List<JsonElement> = this?.takeIf { it.isJsonArray }?.asJsonArray?.toList().orEmpty()

		private fun node(json: JsonObject): LiveNode? {
			val id = json["id"]?.asString ?: return null
			return LiveNode(id, json["uid"]?.asString ?: id, json["parent"]?.takeIf { it.isJsonPrimitive }?.asString, json["index"]?.asInt ?: 0,
				json["name"]?.asString.orEmpty(), json["type"]?.asString.orEmpty(), json["enabled"]?.asBoolean != false, json["scripts"].list().map { it.asString })
		}
	}
}
