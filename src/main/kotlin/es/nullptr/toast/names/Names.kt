package es.nullptr.toast.names

import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VirtualFile

sealed interface Name {
	val name: String

	val lua: String get() = name
}

data class TypeName(val full: String, val isEvent: Boolean) : Name {
	override val name: String get() = full.substringAfterLast("::")
}

data class MemberName(val owner: String, override val name: String, val kind: MemberKind, override val lua: String) : Name

enum class ScriptKind { VARIABLE, FUNCTION, SIGNAL }

data class ScriptName(val script: VirtualFile, override val name: String, val kind: ScriptKind) : Name

enum class UseKind(val title: String) {
	CPP_DECLARATION("C++ declaration"), CPP_DEFINITION("C++ definition"), CPP_USE("C++ use"), CPP_HANDLER("Handler named in C++"), CPP_STRING("C++ string"),
	LUA_DECLARATION("Lua declaration"), LUA_USE("Lua use"), LUA_CALL("Lua call"), LUA_HANDLER("Handler named in Lua"), LUA_ANNOTATION("Lua annotation"), LUA_STRING("Lua string"),
	SCENE_NODE("Node in a scene"), SCENE_FIELD("Field in a scene"), SCENE_VARIABLE("Script variable in a scene"), SCENE_SIGNAL("Signal in a scene"), SCENE_HANDLER("Handler in a scene");

	val isLua: Boolean get() = name.startsWith("LUA")
	val isScene: Boolean get() = name.startsWith("SCENE")
	val isDeclaration: Boolean get() = this == CPP_DECLARATION || this == LUA_DECLARATION
}

class Meaning(val names: Set<Name>, val within: Set<String>? = null) {
	companion object {
		val UNKNOWN = Meaning(emptySet(), emptySet())
		fun of(vararg names: Name?) = names.filterNotNull().toSet().let { if (it.isEmpty()) null else Meaning(it) }
	}
}

class Occurrence(val range: TextRange, val kind: UseKind, val meaning: Meaning)

data class Use(val file: VirtualFile, val range: TextRange, val kind: UseKind, val isCertain: Boolean, val others: Set<Name> = emptySet())
