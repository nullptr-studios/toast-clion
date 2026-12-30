package es.nullptr.toast.names

import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import es.nullptr.toast.assets.AssetIndex
import es.nullptr.toast.assets.Uid
import es.nullptr.toast.cpp.TickScanner
import es.nullptr.toast.lua.LuaScript
import es.nullptr.toast.scenes.Scenes
import es.nullptr.toast.tnode.TnodeNode
import es.nullptr.toast.uid.UidNavigation

internal class ScriptMember(val kind: ScriptKind, val value: String, val offset: Int)

internal class ScriptFile(val file: VirtualFile, val script: LuaScript, val base: String?, val nodes: Set<String>, val siblings: List<VirtualFile>, private val types: Types) {
	val self: Set<String> = nodes + setOfNotNull(base)

	val members: Map<String, ScriptMember> = LinkedHashMap<String, ScriptMember>().also { found ->
		for (match in Regex("^[ \\t]*${Regex.escape(script.module)}[ \\t]*\\.[ \\t]*(\\w+)[ \\t]*=(?!=)[ \\t]*([^\\n]*)", RegexOption.MULTILINE).findAll(script.code)) {
			val name = match.groups[1]!!
			if (script.functionAt(name.range.first) != null || match.groupValues[2].startsWith("function")) continue
			found.putIfAbsent(name.value, ScriptMember(if (SIGNAL.containsMatchIn(match.groupValues[2])) ScriptKind.SIGNAL else ScriptKind.VARIABLE, match.groupValues[2].trim(), name.range.first))
		}
		for (function in script.functions) if (function.name !in TickScanner.LIFECYCLE) found[function.name] = ScriptMember(ScriptKind.FUNCTION, "", function.range.startOffset)
		for (match in ASSIGNED.findAll(script.code)) {
			val name = match.groupValues[1]
			if (name !in found && script.functionAt(match.range.first) != null && (name.startsWith("_") || self.isNotEmpty()) && self.none { types.luaMember(it, name) != null }) found[name] = ScriptMember(ScriptKind.VARIABLE, "", match.groups[1]!!.range.first)
		}
	}

	fun name(name: String): ScriptName? = members[name]?.let { ScriptName(file, name, it.kind) }

	private companion object {
		val SIGNAL = Regex("^Signal\\s*\\.\\s*create\\b")
		val ASSIGNED = Regex("(?<![\\w.:])self[ \\t]*\\.[ \\t]*(\\w+)[ \\t]*=(?!=)")
	}
}

internal class NodeFacts(val type: String, val scripts: List<VirtualFile?>)

internal class NameContext(val project: Project) {
	val types = Types.of(project)
	private val assets = AssetIndex.of(project)
	private val scenes = Scenes(project)
	private val scripts = HashMap<VirtualFile, ScriptFile>()
	private val prefabs = HashMap<String, List<String>>()

	fun script(file: VirtualFile, text: CharSequence? = null): ScriptFile = scripts.getOrPut(file) {
		val script = LuaScript.parse(text ?: textOf(file))
		val nodes = scenes.nodesWithScript(file)
		val siblings = nodes.flatMap { it.scripts }.distinct().mapNotNull { assets.byUid(it)?.file }.filter { it != file && it.extension == "lua" }
		ScriptFile(file, script, script.type?.base?.let { types.luaType(it) }?.full, nodes.map { it.typeName }.toSet(), siblings, types)
	}

	fun scriptFiles(uids: List<String>, prefab: String?): List<VirtualFile?> = uids.ifEmpty { if (prefab == null) uids else ofPrefab(prefab, 0) }.map { uid -> assets.byUid(uid)?.file?.takeIf { it.extension == "lua" } }

	private fun ofPrefab(uid: String, depth: Int): List<String> = prefabs.getOrPut(uid) {
		val root = root(uid) ?: return@getOrPut emptyList()
		root.scripts.ifEmpty { root.prefab?.takeIf { depth < 8 }?.let { ofPrefab(it, depth + 1) }.orEmpty() }
	}

	private fun root(prefab: String): TnodeNode? = UidNavigation.targets(project, prefab).firstOrNull().let { (it as? es.nullptr.toast.tnode.TnodeFile)?.nodes?.firstOrNull() }

	fun node(uid: String): NodeFacts? = UidNavigation.targets(project, Uid.canonical(uid)).firstNotNullOfOrNull { it as? TnodeNode }?.let { NodeFacts(it.typeName, scriptFiles(it.scripts, it.prefab)) }
}
