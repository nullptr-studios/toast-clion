package es.nullptr.toast.lua

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiElement
import es.nullptr.toast.cpp.LuaTypes
import es.nullptr.toast.hierarchy.FunctionCall
import es.nullptr.toast.hierarchy.NodeFunctions
import es.nullptr.toast.messages.MessageKind
import es.nullptr.toast.messages.MessageRole
import es.nullptr.toast.messages.Messages
import es.nullptr.toast.reflect.NodeType
import es.nullptr.toast.reflect.ReflectDatabase
import java.util.concurrent.ConcurrentHashMap

internal class LuaMemberInfo(val name: String, val owner: String, val shape: Shape, val isMethod: Boolean, val element: PsiElement? = null, val find: (Project) -> OpenFileDescriptor?)

internal class LuaClasses(private val project: Project, private val own: LuaNotes) {
	private val declared = Declarations.of(project).get()
	private val database = ReflectDatabase.of(project)
	private val reflected = database.snapshot()
	private val assets = database.knownAssets()
	private val cache = project.service<Cache>().of(declared, reflected, assets)

	@Service(Service.Level.PROJECT)
	class Cache {
		class State(val declared: Declarations.State, val reflected: Map<String, NodeType>, val assets: Map<String, String>) {
			val members = ConcurrentHashMap<String, Map<String, LuaMemberInfo>>()
			val byName: Map<String, NodeType> = reflected.values.sortedBy { it.name.count { c -> c == ':' } }.reversed().associateBy { ScriptNode.luaName(it.name) }

			val markers: Map<String, String> = assets.keys.associateBy { it.removePrefix("assets::").replace("::", ".") }
			val assetsByName: Map<String, String> = assets.keys.associateBy(ScriptNode::luaName)
			val spaces: Set<String> = markers.keys.mapNotNullTo(HashSet()) { it.substringBeforeLast('.', "").ifEmpty { null } } + reflected.keys.mapNotNullTo(HashSet()) { NodeMembers.luaPath(it).substringBeforeLast('.', "").ifEmpty { null } }
		}

		@Volatile private var state: State? = null

		fun of(declared: Declarations.State, reflected: Map<String, NodeType>, assets: Map<String, String>): State =
			state?.takeIf { it.declared === declared && it.reflected === reflected && it.assets === assets } ?: State(declared, reflected, assets).also { state = it }
	}

	private fun node(name: String): NodeType? {
		val path = name.replace(".", "::")
		return reflected[path] ?: reflected["toast::$path"] ?: if ('.' in name) null else cache.byName[name]
	}

	private fun classes(name: String): List<DeclaredClass> = listOfNotNull(own.classes[name], declared.classes[name] ?: node(name)?.let { declared.classes[ScriptNode.luaName(it.name)] })

	fun isClass(name: String) = node(name) != null || name in declared.classes || name in cache.assetsByName

	fun isNode(name: String): Boolean = chain(name.replace("::", ".")).any { it == "Node" }

	private fun chain(name: String): List<String> {
		val found = LinkedHashSet<String>()
		val left = ArrayDeque(listOf(name))
		while (left.isNotEmpty() && found.size < 64) {
			val next = left.removeFirst()
			val type = node(next)
			if (!found.add(type?.let { NodeMembers.luaPath(it.name) } ?: next)) continue
			type?.parent?.let { left += NodeMembers.luaPath(it) }
			classes(next).flatMapTo(left) { it.bases }
			if (type == null && next in cache.assetsByName && next !in declared.classes) left += "Asset"
		}
		return found.toList()
	}

	fun isA(type: String, shape: Shape): Boolean = when (shape) {
		is Shape.OneOf -> shape.of.any { isA(type, it) }
		is Shape.Named -> chain(shape.name).first() in chain(type)
		else -> false
	}

	fun isType(name: String) = name in own.classes || name in own.aliases || name in declared.aliases || isClass(name) || name in database.knownEvents()

	fun plain(shape: Shape): Shape {
		var plain = shape
		repeat(4) { plain = (plain as? Shape.Named)?.let { own.aliases[it.name] ?: declared.aliases[it.name] } ?: return plain }
		return plain
	}

	fun shared(shapes: List<Shape>, self: Shape.Named): Shape? {
		if (shapes.size < 2) return shapes.firstOrNull()
		val chains = shapes.map { if (it == Shape.Self) chain(self.name) else if (it is Shape.Named) chain(it.name) else return null }
		return chains.reduce { all, each -> all.filter { it in each } }.firstOrNull()?.let { Shape.Named(it) }
	}

	fun handler(names: List<String>): List<Shape>? {
		if (names.size < 2) return null
		return declared.aliases.values.firstNotNullOfOrNull { alias -> (alias as? Shape.Function)?.parameters?.takeIf { all -> all.map { it.first } == names }?.map { it.second } }
	}

	fun signal(sent: List<String>): Shape {
		val name = "Signal${sent.size}"
		return Shape.Named(if (name in declared.classes) name else "Signal", sent.map { SENT[it] ?: Shape.parse(it) ?: Shape.Named("any") })
	}

	fun operator(left: Shape?, name: String, right: Shape?): Shape? {
		val operators = classes((left as? Shape.Named)?.name ?: return null).flatMap { it.operators }.filter { it.name == name }
		fun fits(wanted: Shape?): Boolean = when (wanted) {
			is Shape.OneOf -> wanted.of.any(::fits)
			else -> wanted == right || wanted == Shape.NUMBER && right == Shape.INTEGER
		}
		return (operators.firstOrNull { fits(it.with) } ?: operators.firstOrNull().takeIf { right == null })?.result
	}

	fun global(name: String): Shape? = declared.globals[name]?.shape ?: when {
		name in declared.spaces || name in cache.spaces || name == EVENTS -> Shape.Global(name)
		else -> marker(name)
	}

	private fun marker(path: String): Shape? = (reflected["toast::$path"] ?: reflected[path.replace(".", "::")])?.let { marker(it) } ?: cache.markers[path]?.let { asset(it) }

	private fun marker(type: NodeType) = Shape.Named("TypeMarker", listOf(Shape.Named(NodeMembers.luaPath(type.name))))

	private fun asset(type: String) = Shape.Named("TypeMarker", listOf(Shape.Named(ScriptNode.luaName(type))))

	fun isHidden(path: String): Boolean = path !in declared.globals || path in cache.spaces || path in declared.moved || declared.tables[path]?.let { declared.classes[it] }?.members?.values.orEmpty().any { !it.isStatic && it.shape !is Shape.Function }

	fun members(of: Shape): Map<String, LuaMemberInfo> = when (of) {
		is Shape.Global -> cache.members.getOrPut("table ${of.path}") { table(of.path) }
		is Shape.Named -> {
			val all = if (own.classes.isEmpty() || chain(of.name).none { it in own.classes }) cache.members.getOrPut(of.name) { members(of.name) } else members(of.name)
			val parameters = if (of.of.isEmpty()) emptyList() else classes(of.name).firstNotNullOfOrNull { type -> type.parameters.ifEmpty { null } }.orEmpty()
			if (parameters.isEmpty()) all else parameters.zip(of.of).toMap().let { names -> all.mapValues { (_, it) -> LuaMemberInfo(it.name, it.owner, it.shape.with(names), it.isMethod, it.element, it.find) } }
		}
		else -> emptyMap()
	}

	private fun table(path: String): Map<String, LuaMemberInfo> {
		val found = LinkedHashMap<String, LuaMemberInfo>()
		fun add(name: String, shape: Shape, find: (Project) -> OpenFileDescriptor?) {
			found.putIfAbsent(name, LuaMemberInfo(name, path, shape, shape is Shape.Function, null, find))
		}
		val type = declared.tables[path]?.let { declared.classes[it] }
		for (member in type?.members?.values.orEmpty()) {
			val name = member.name
			add(name, member.shape) { if (path == EVENTS) event(it, name) ?: member.find(it) else member.find(it) }
		}
		val prefix = "$path."
		for (node in reflected.values) if (NodeMembers.luaPath(node.name).substringBeforeLast('.', "") == path) add(ScriptNode.luaName(node.name), marker(node)) { place(it, node.name, node.sourceFile) }
		for ((marker, asset) in cache.markers) if (marker.substringBeforeLast('.', "") == path) add(marker.substringAfterLast('.'), asset(asset)) { place(it, asset, assets[asset].orEmpty()) }
		for ((global, member) in declared.globals) if (global.startsWith(prefix) && '.' !in global.removePrefix(prefix)) add(member.name, member.shape, member::find)
		for (space in declared.spaces) if (space.startsWith(prefix) && '.' !in space.removePrefix(prefix)) add(space.removePrefix(prefix), Shape.Global(space)) { null }
		if (path == EVENTS) for (name in database.knownEvents().keys) add(name, Shape.Named("EventDescriptor", listOf(Shape.Named(name)))) { event(it, name) }
		return found
	}

	private fun place(project: Project, type: String, header: String): OpenFileDescriptor? =
		NodeMembers.place(project, type, header) ?: declared.classes[ScriptNode.luaName(type)]?.place?.find(project)

	private fun event(project: Project, name: String): OpenFileDescriptor? {
		val messages = Messages(project)
		return messages.places(MessageKind.EVENT, name).firstOrNull { it.mention.role == MessageRole.DECLARES }?.let { OpenFileDescriptor(project, it.file, it.mention.offset) } ?: messages.declaration(MessageKind.EVENT, name)
	}

	private fun members(name: String): Map<String, LuaMemberInfo> {
		val found = LinkedHashMap<String, LuaMemberInfo>()
		if (name == BINDS) for ((each, type) in declared.classes) if (each.startsWith("$BINDS.")) for (member in type.members.values) found.putIfAbsent(member.name, LuaMemberInfo(member.name, each, member.shape, false, null, member::find))
		val chain = chain(name)
		if ("Node" in chain) {
			val node = declared.classes["Node"]
			for ((each, member) in NodeMembers.BUILT_IN) {
				val shape = node?.members?.get(each)?.shape ?: member.shape
				found[each] = LuaMemberInfo(each, "Node", shape, member.parameters != null) { NodeMembers.builtIn(it, each) ?: node?.members?.get(each)?.find(it) }
			}
		}
		for (level in chain) {
			val classes = classes(level)
			fun noted(member: String) = classes.firstNotNullOfOrNull { it.members[member] }
			fun add(member: String, type: () -> Shape, isMethod: Boolean, find: (Project) -> OpenFileDescriptor?) {
				if (member in found) return
				val note = noted(member)
				found[member] = LuaMemberInfo(member, level, note?.shape?.takeIf { it.isKnown } ?: type(), isMethod) { find(it) ?: note?.find(it) }
			}
			node(level)?.let { type ->
				for (method in type.methods) add(method.name, { method(method.parameters, method.returnType) }, true) { NodeFunctions.find(it, FunctionCall(type.name, method.name)) }
				for (field in type.fields) add(field.name.removePrefix("m_"), { cpp(field.cppType, field.isArray) }, false) { NodeMembers.declaration(it, type, field.name) }
				for (signal in type.signals) add(signal, { type.signalTypes[signal].orEmpty().let { sent -> Shape.Named("Signal${sent.size}", sent.map { cpp(it, false) }) } }, false) { NodeMembers.declaration(it, type, signal) }
			}
			for (type in classes) for (member in type.members.values) if (!member.isStatic) found.putIfAbsent(member.name, LuaMemberInfo(member.name, level, member.shape, member.isMethod, null, member::find))
			if (classes.isEmpty()) for (field in database.knownEvents()[level].orEmpty()) found.putIfAbsent(field, LuaMemberInfo(field, level, Shape.Named("any"), false) { event(it, level) })
		}
		found["ui_binds"]?.takeIf { !it.shape.isKnown }?.let { found["ui_binds"] = LuaMemberInfo(it.name, it.owner, Shape.Named(BINDS), false, null, it.find) }
		return found
	}

	private fun method(parameters: List<String>, returned: String) = Shape.Function(parameters.map { type -> LuaTypes.ofCpp(type).let { it to cpp(type, false) } }, if (returned == "void") emptyList() else listOf(cpp(returned, false)))

	private fun cpp(type: String, isArray: Boolean): Shape = (Shape.parse(LuaTypes.ofCpp(type)) ?: Shape.Named("any")).let { if (isArray && it !is Shape.ListOf) Shape.ListOf(it) else it }

	fun find(name: String): OpenFileDescriptor? {
		node(name)?.let { type -> return place(project, type.name, type.sourceFile) }
		cache.assetsByName[name]?.let { type -> return place(project, type, assets[type].orEmpty()) }
		if (name in database.knownEvents()) event(project, name)?.let { return it }
		return declared.classes[name]?.place?.find(project)
	}

	private companion object {
		const val EVENTS = "Events"

		const val BINDS = "UIBinds"
		val SENT = mapOf("int" to Shape.INTEGER, "i32" to Shape.INTEGER, "float" to Shape.NUMBER, "f32" to Shape.NUMBER, "double" to Shape.NUMBER, "bool" to Shape.BOOLEAN)
	}
}
