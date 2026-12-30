package es.nullptr.toast.lua

data class Callback(val name: String, val runs: String)

object Lifecycle {
	val CALLBACKS = listOf(
		Callback("load", "after the node's data was read from a scene"),
		Callback("init", "when the tree is built, before it goes live"),
		Callback("begin", "when the tree goes live"),
		Callback("onEnable", "after begin, and whenever the node is enabled"),
		Callback("earlyTick", "every frame, before transforms are updated"),
		Callback("tick", "every frame, after transforms are updated"),
		Callback("fixedTick", "every fixed step, so any number of times a frame"),
		Callback("lateFixedTick", "every frame, after all of its fixed steps"),
		Callback("lateTick", "every frame, after lateFixedTick"),
		Callback("onDisable", "whenever the node is disabled, and before _end"),
		Callback("_end", "when the tree leaves the live world"),
		Callback("destroy", "before the node is freed"),
		Callback("editorTick", "every frame in the editor while nothing plays"),
		Callback("save", "before the node is saved"),
	)

	fun missing(script: LuaScript): List<Callback> {
		val present = script.functions.mapTo(HashSet()) { it.name }
		return CALLBACKS.filter { it.name !in present }
	}
}
