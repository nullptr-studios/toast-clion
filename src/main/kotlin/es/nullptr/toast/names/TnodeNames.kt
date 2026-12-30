package es.nullptr.toast.names

import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VirtualFile
import es.nullptr.toast.assets.Uid
import es.nullptr.toast.tnode.TnodeTokens

internal class TnodeNames(private val context: NameContext, private val text: CharSequence) {
	private class Node(val type: String) {
		var uid: String? = null
		var prefab: String? = null
		val scripts = ArrayList<String>()
	}

	private val types = context.types
	private val nodes: Map<String, Node>

	private class Line(val range: TextRange, val kind: UseKind, val node: Node?, val uid: String? = null, val script: Int = 0)

	private val lines = ArrayList<Line>()

	init {
		val all = ArrayList<Node>()
		var node: Node? = null
		var field = ""
		var uid = ""
		var isOverride = false
		var isSignal = false
		tokens(text) { type, from, to ->
			fun word() = text.subSequence(from, to).toString()
			when (type) {
				TnodeTokens.NEWLINE -> {
					field = ""
					uid = ""
					isOverride = false
					isSignal = false
				}
				TnodeTokens.TYPE_NAME -> {
					node = Node(word()).also(all::add)
					val name = word().lastIndexOf("::").let { if (it < 0) from else from + it + 2 }
					lines += Line(TextRange(name, to), UseKind.SCENE_NODE, node)
				}
				TnodeTokens.KEYWORD -> isOverride = word() == "~override"
				TnodeTokens.FIELD_NAME -> {
					field = word()
					lines += Line(TextRange(from, to), UseKind.SCENE_FIELD, node, if (isOverride) uid else null)
				}
				TnodeTokens.FIELD_TYPE -> if (word() == "@signal" && field.isNotEmpty()) {
					isSignal = true
					lines += lines.removeLast().let { Line(it.range, UseKind.SCENE_SIGNAL, it.node, it.uid) }
				}
				TnodeTokens.LUA_PATH -> {
					val colon = word().indexOf(':')
					val end = word().indexOf('/').let { if (it < 0) to else from + it }
					if (colon > 0) lines += Line(TextRange(from + colon + 1, maxOf(end, from + colon + 1)), UseKind.SCENE_VARIABLE, node, script = word().substring(0, colon).toIntOrNull() ?: -1)
				}
				TnodeTokens.UID -> {
					uid = Uid.canonical(word())
					when (field) {
						"m_uid" -> node?.uid = uid
						"m_source_prefab" -> node?.prefab = uid
						"m_scripts" -> node?.scripts?.add(uid)
					}
				}
				TnodeTokens.STRING -> if (isSignal && uid.isNotEmpty()) {
					if (to - from > 2) lines += Line(TextRange(from + 1, to - 1), UseKind.SCENE_HANDLER, node, uid)
					uid = ""
				}
			}
		}
		nodes = all.filter { it.uid != null }.associateBy { it.uid!! }
	}

	private fun facts(line: Line): NodeFacts? {
		val node = if (line.uid == null) line.node else nodes[line.uid] ?: return context.node(line.uid)
		return node?.let { NodeFacts(it.type, context.scriptFiles(it.scripts, it.prefab)) }
	}

	fun occurrences(words: Collection<String>): List<Occurrence> = lines.mapNotNull { line ->
		val word = line.range.subSequence(text).toString()
		if (word in words) meaning(word, line)?.let { Occurrence(line.range, line.kind, it) } else null
	}

	private fun meaning(word: String, line: Line): Meaning? {
		if (line.kind == UseKind.SCENE_NODE) return line.node!!.type.let { type -> Meaning.of(types.type(type)?.let(types::nameOf) ?: TypeName(type, false)) }
		val facts = facts(line) ?: return Meaning.UNKNOWN
		fun inScripts(vararg kinds: ScriptKind) = facts.scripts.filterNotNull().mapNotNull { file: VirtualFile -> context.script(file).name(word)?.takeIf { it.kind in kinds } }
		if (line.kind == UseKind.SCENE_VARIABLE) {
			if (facts.scripts.isEmpty()) return Meaning.UNKNOWN
			return Meaning.of(facts.scripts.getOrNull(line.script)?.let { context.script(it).name(word) }?.takeIf { it.kind == ScriptKind.VARIABLE })
		}
		if (types.type(facts.type) == null) return Meaning.UNKNOWN
		val member = types.member(facts.type, word)
		return when (line.kind) {
			UseKind.SCENE_FIELD -> Meaning.of(member)
			UseKind.SCENE_SIGNAL -> Meaning.of(member, *inScripts(ScriptKind.SIGNAL).toTypedArray())
			else -> Meaning(setOfNotNull(member) + inScripts(ScriptKind.FUNCTION), setOf(facts.type))
		}
	}
}
