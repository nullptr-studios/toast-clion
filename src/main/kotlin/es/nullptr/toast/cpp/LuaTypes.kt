package es.nullptr.toast.cpp

import es.nullptr.toast.code.withoutComments

object LuaTypes {
	private val WRAPPED = Regex("^(?:const\\s+)?(?:std::)?(optional|vector)\\s*<(.*)>\\s*&?$")
	private val NODE = Regex("\\bBox\\s*<\\s*(?:const\\s+)?([\\w:]+)")
	private val ASSET = Regex("\\bHandle\\s*<\\s*([\\w:]+)")
	private val INTEGER = Regex("^(?:std::)?(?:u?int(?:\\d+_t)?|[iu](?:8|16|32|64)|[iu]size|size_t|long|short|char|unsigned.*)$")

	fun ofCpp(cpp: String): String {
		val type = cpp.trim()
		WRAPPED.find(type)?.let { return ofCpp(it.groupValues[2]) + if (it.groupValues[1] == "vector") "[]" else "|nil" }
		NODE.find(type)?.let { return it.groupValues[1].substringAfterLast("::") }
		ASSET.find(type)?.let { return it.groupValues[1].substringAfterLast("::") }
		val bare = type.removePrefix("const ").trimEnd('&', ' ')
		return when {
			bare == "void" -> "nil"
			bare == "bool" -> "boolean"
			bare in setOf("f32", "f64", "float", "double") -> "number"
			bare in setOf("std::string", "std::string_view", "string") -> "string"
			bare in setOf("glm::vec2", "glm::vec3", "glm::vec4", "glm::quat") -> bare.removePrefix("glm::")
			INTEGER.matches(bare) -> "integer"
			else -> "any"
		}
	}

	fun toCpp(lua: String, nodes: List<NodeBase>): String? {
		val type = lua.trim().removeSuffix("?").split('|').map { it.trim() }.filter { it != "nil" }.singleOrNull()?.ifEmpty { null } ?: return if (lua.trim() == "nil") "void" else null
		if (type.endsWith("[]")) return toCpp(type.dropLast(2), nodes)?.let { "std::vector<$it>" }
		return when (type) {
			"number" -> "f32"
			"integer" -> "i32"
			"boolean" -> "bool"
			"string" -> "std::string"
			"vec2", "vec3", "vec4", "quat" -> "glm::$type"
			"color3" -> "glm::vec3"
			"color4" -> "glm::vec4"
			else -> nodes.firstOrNull { it.shortName == type }?.let { "toast::Box<${it.name}>" }
		}
	}

	fun guess(name: String, body: String): String {
		val code = withoutComments(body, true)
		val it = "(?<![\\w.:])${Regex.escape(name)}\\b"
		fun has(pattern: String, text: CharSequence = code) = Regex(pattern).containsMatchIn(text)
		return when {
			has("$it\\s*\\.\\s*[xyz]\\b") -> "glm::vec3"
			has("$it\\s*:\\s*(?:sub|find|format|upper|lower|match|gsub|len|rep)\\s*\\(") || has("$it\\s*[=~]=\\s*[\"']") -> "std::string"
			has("$it\\s*[.:]\\s*\\w") -> "toast::Box<toast::Node>"
			has("$it\\s*[=~]=\\s*(?:true|false)\\b") || has("\\bnot\\s+$it") || has("\\b(?:if|and|or|while)\\s+$it\\s*(?:then|do|and|or)\\b") -> "bool"
			has("$it\\s*[=~<>]=?\\s*-?\\d+(?![.\\d])") && !has("$it\\s*[*/]|[*/]\\s*$it") -> "i32"
			has("$it\\s*\\.\\.|\\.\\.\\s*$it") -> "std::string"
			else -> "f32"
		}
	}

	fun guessReturn(body: String): String {
		val code = withoutComments(body, true)
		val outer = Regex("\\bfunction\\b(?s:.*?)\\bend\\b").replace(code.toString().substringAfter(')')) { " ".repeat(it.value.length) }
		val value = Regex("\\breturn\\b[ \\t]+([^\\n;]+)").findAll(outer).map { it.groupValues[1].trim() }.lastOrNull { it.isNotEmpty() && it != "end" && it != "nil" } ?: return "void"
		return when {
			Regex("^(?:true|false)\\b|^not\\b|[=~]=|[<>]").containsMatchIn(value) -> "bool"
			value.startsWith('"') || value.startsWith('\'') || ".." in value -> "std::string"
			Regex("^-?\\d+$").matches(value) -> "i32"
			else -> "f32"
		}
	}
}
