package es.nullptr.toast.names

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.util.indexing.FileBasedIndex
import es.nullptr.toast.project.ToastProject
import es.nullptr.toast.reflect.NodeType
import es.nullptr.toast.reflect.ReflectDatabase

data class TypeMember(val name: String, val type: String, val kind: MemberKind, val isReflected: Boolean)

class TypeInfo(val full: String, val bases: List<String>, val members: Map<String, TypeMember>, val isNode: Boolean, val isEvent: Boolean, val file: VirtualFile?, val offset: Int) {
	val name: String get() = full.substringAfterLast("::")
	val space: String get() = full.substringBeforeLast("::", "")

	val marker: String get() = if (full.substringBefore("::", "") in BARE) name else full.replace("::", ".")

	private companion object {
		val BARE = setOf("toast", "assets", "scripting")
	}
}

class Types(all: Collection<TypeInfo>) {
	private val byFull = all.associateBy { it.full }
	private val byName = all.groupBy { it.name }
	private val chains = HashMap<String, List<TypeInfo>>()

	val all: Collection<TypeInfo> get() = byFull.values

	fun type(full: String): TypeInfo? = byFull[full]

	fun named(name: String): List<TypeInfo> = byName[name].orEmpty()

	fun resolve(written: String, spaces: List<String>): TypeInfo? {
		val name = written.substringBefore('<').filterNot(Char::isWhitespace).removePrefix("::")
		val found = named(name.substringAfterLast("::"))
		if ("::" in name) return found.firstOrNull { it.full == name } ?: found.firstOrNull { it.full.endsWith("::$name") || name.endsWith("::${it.full}") }
		return found.firstOrNull { it.space.isEmpty() || spaces.any { space -> space == it.space || space.startsWith(it.space + "::") || space.endsWith("::" + it.space) } }
	}

	fun chain(full: String): List<TypeInfo> = synchronized(chains) {
		chains.getOrPut(full) {
			val found = LinkedHashMap<String, TypeInfo>()
			val left = ArrayDeque(listOfNotNull(type(full)))
			while (left.isNotEmpty()) {
				val next = left.removeFirst()
				if (found.put(next.full, next) != null) continue
				next.bases.mapNotNullTo(left) { resolve(it, listOf(next.space)) }
			}
			found.values.toList()
		}
	}

	fun isA(full: String, base: String): Boolean = full == base || chain(full).any { it.full == base }

	fun derived(full: String): List<TypeInfo> = all.filter { it.full != full && isA(it.full, full) }

	fun member(full: String, name: String): MemberName? {
		val owner = chain(full).lastOrNull { type -> type.members[name]?.let { it.isReflected || it.kind == MemberKind.SIGNAL && type.isNode } == true } ?: return null
		val kind = owner.members.getValue(name).kind
		val short = name.removePrefix("m_")
		return MemberName(owner.full, name, kind, if (kind == MemberKind.FIELD && short != name && chain(owner.full).none { short in it.members }) short else name)
	}

	fun luaMember(full: String, name: String): MemberName? = member(full, name) ?: if (name.startsWith("m_")) null else member(full, "m_$name")?.takeIf { it.kind == MemberKind.FIELD }

	fun declaration(full: String, name: String): TypeMember? = chain(full).firstNotNullOfOrNull { it.members[name] }

	fun luaType(name: String): TypeInfo? = named(name.substringAfterLast('.')).let { found ->
		found.firstOrNull { it.marker == name } ?: if ('.' in name) null else found.filter { it.isNode || it.isEvent }.singleOrNull()
	}

	fun event(name: String): TypeInfo? = named(name).firstOrNull { it.isEvent }

	fun nameOf(type: TypeInfo): TypeName? = if (type.isNode || type.isEvent) TypeName(type.full, type.isEvent) else null

	@Service(Service.Level.PROJECT)
	class Cache(private val project: Project) {
		private class State(val stamp: Long, val reflected: Map<String, NodeType>, val types: Types)

		@Volatile private var state: State? = null

		fun get(): Types {
			val reflected = ReflectDatabase.of(project)
			val nodes = reflected.types
			val stamp = FileBasedIndex.getInstance().getIndexModificationStamp(OutlineIndex.NAME, project)
			state?.takeIf { it.stamp == stamp && it.reflected === nodes }?.let { return it.types }
			val all = LinkedHashMap<String, TypeInfo>()
			val lib = ToastProject.of(project).lib?.path?.let { "$it/" }
			fun isGone(source: String) = lib != null && source.replace('\\', '/').startsWith(lib, ignoreCase = true)
			for ((name, source) in reflected.events) if (!isGone(source)) all[name] = TypeInfo(name, emptyList(), emptyMap(), isNode = false, isEvent = true, file = null, offset = 0)
			for (each in nodes.values) {
				if (isGone(each.sourceFile)) continue
				val members = each.fields.map { TypeMember(it.name, it.cppType, MemberKind.FIELD, true) } + each.methods.map { TypeMember(it.name, it.returnType, MemberKind.METHOD, true) } +
					each.signals.map { TypeMember(it, "", MemberKind.SIGNAL, true) }
				all[each.name] = TypeInfo(each.name, listOfNotNull(each.parent), members.associateBy { it.name }, isNode = true, isEvent = false, file = null, offset = 0)
			}
			for (type in own()) {
				if (type.isEvent) all.remove(type.name)
				all[type.full] = type
			}
			return Types(all.values).also { state = State(stamp, nodes, it) }
		}

		private fun own(): List<TypeInfo> {
			val found = ArrayList<TypeInfo>()
			var members = LinkedHashMap<String, TypeMember>()
			OutlineIndex.process(project, OutlineIndex.TYPES) { file, line ->
				if (line[0] == "C") {
					members = LinkedHashMap()
					found += TypeInfo(line[1], line[5].split(';').filter { it.isNotEmpty() }, members, line[3].toBoolean(), line[4].toBoolean(), file, line[2].toInt())
				} else {
					val member = TypeMember(line[1], line[5], MemberKind.valueOf(line[3]), line[4].toBoolean())
					if (members[member.name]?.isReflected != true) members[member.name] = member
				}
				true
			}
			return found
		}
	}

	companion object {
		fun of(project: Project): Types = project.service<Cache>().get()
	}
}
