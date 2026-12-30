package es.nullptr.toast.form

import com.intellij.openapi.util.TextRange
import es.nullptr.toast.code.closing
import es.nullptr.toast.code.split
import es.nullptr.toast.code.withoutComments

enum class SettingType(val components: Int = 1) { BOOL, INT, FLOAT, STRING, VEC2(2), VEC3(3), VEC4(4), QUAT(4), ASSET }

enum class SettingKind { NORMAL, ADVANCED, DEBUG, USER, HIDDEN }

data class Setting(
	val key: String, val type: SettingType, val isList: Boolean, val default: Any?, val name: String = "", val description: String = "", val min: Double? = null, val max: Double? = null,
	val unit: String = "", val kind: SettingKind = SettingKind.NORMAL, val options: List<String> = emptyList(), val assetType: String = "", val requiresRestart: Boolean = false,
) {
	val group: String get() = key.substringBefore('.')
	val id: String get() = key.substringAfter('.')

	fun read(value: Any?): Any? = if (isList) (value as? List<*>)?.map { readItem(it) ?: return null } else readItem(value)

	fun readItem(value: Any?): Any? = when (type) {
		SettingType.BOOL -> value as? Boolean
		SettingType.INT -> value as? Long
		SettingType.FLOAT -> (value as? Number)?.toDouble()
		SettingType.STRING, SettingType.ASSET -> value as? String
		else -> (value as? List<*>)?.takeIf { it.size == type.components }?.map { (it as? Number)?.toDouble() ?: return null }
	}

	fun emptyVector(): List<Double> = List(type.components) { if (type == SettingType.QUAT && it == 3) 1.0 else 0.0 }

	fun write(value: Any, literal: Boolean = true): String = when (value) {
		is String -> TomlText.quote(value, literal)
		is Double -> TomlText.float(value)
		is List<*> -> value.joinToString(", ", "[", "]") { write(it!!, literal) }
		else -> value.toString()
	}
}

class SettingScanner(private val constants: (String) -> String? = { null }) {
	private class Struct(val name: String, val isGroup: Boolean, val prefix: String, val body: TextRange)

	fun scan(text: String): List<Setting> {
		if (!text.contains("Group<")) return emptyList()
		val code = withoutComments(text, false)
		val structs = STRUCT.findAll(code).mapNotNull { match ->
			val less = match.range.last
			val more = closing(code, less)
			val name = literal(text, code, TextRange(less + 1, code.indexOf(',', less).takeIf { it in less until more } ?: more)) ?: return@mapNotNull null
			val open = code.indexOf('{', more).takeIf { it >= 0 } ?: return@mapNotNull null
			Struct(match.groupValues[1], match.groupValues[2] == "Group", name, TextRange(open + 1, closing(code, open)))
		}.toList()
		return structs.filter { it.isGroup }.flatMap { group -> settings(text, code, structs, group, group.prefix, 0) }.distinctBy { it.key }
	}

	private fun settings(text: String, code: CharSequence, structs: List<Struct>, struct: Struct, prefix: String, depth: Int): List<Setting> {
		val inner = structs.filter { it !== struct && struct.body.contains(it.body) }
		fun isOwn(at: Int) = inner.none { it.body.contains(at) }
		val found = ArrayList<Pair<Int, List<Setting>>>()
		for (match in PARAM.findAll(code, struct.body.startOffset)) {
			if (match.range.first >= struct.body.endOffset) break
			if (isOwn(match.range.first)) setting(text, code, match.groups[1]!!.range.first, code.indexOf('(', match.range.first), prefix)?.let { found += match.range.first to listOf(it) }
		}
		if (depth < 8) for (sub in structs.filter { !it.isGroup }) {
			for (match in Regex("\\b${sub.name}\\s+\\w+\\s*(?:\\{\\s*}\\s*)?;").findAll(code, struct.body.startOffset)) {
				if (match.range.first >= struct.body.endOffset) break
				if (isOwn(match.range.first)) found += match.range.first to settings(text, code, structs, sub, "$prefix.${sub.prefix}", depth + 1)
			}
		}
		return found.sortedBy { it.first }.flatMap { it.second }
	}

	private fun setting(text: String, code: CharSequence, at: Int, open: Int, prefix: String): Setting? {
		val start = maxOf(code.lastIndexOf(';', at), code.lastIndexOf('{', at), code.lastIndexOf('}', at)) + 1
		val field = FIELD.find(code.subSequence(start, at)) ?: return null
		val declared = field.groupValues[1].substringAfterLast(" public:").removePrefix("public:").trim()
		val list = Regex("(?:std\\s*::\\s*)?vector\\s*<(.+)>", RegexOption.DOT_MATCHES_ALL).matchEntire(declared)
		val type = type(list?.groupValues?.get(1) ?: declared) ?: return null
		val args = split(code, open + 1, closing(code, open))
		if (args.size < 3) return null
		val id = literal(text, code, args[1]) ?: return null
		val meta = args.getOrNull(3)?.let { arg -> code.indexOf('{', arg.startOffset).takeIf { it in arg.startOffset until arg.endOffset } }?.let { brace ->
			split(code, brace + 1, closing(code, brace)).mapNotNull { part -> META.find(part.subSequence(code))?.let { it.groupValues[1] to TextRange(part.startOffset + it.range.last + 1, part.endOffset) } }.toMap()
		}.orEmpty()
		fun string(name: String) = meta[name]?.let { literal(text, code, it) }.orEmpty()
		fun limit(name: String) = meta[name]?.takeIf { type == SettingType.INT || type == SettingType.FLOAT }?.let { value(it.substring(text), type) as? Number }?.toDouble()
		val unsigned = type == SettingType.INT && UNSIGNED.matches(list?.groupValues?.get(1)?.trim() ?: declared)
		return Setting(
			"$prefix.$id", type, list != null, args[2].substring(text).let { if (list != null) items(it, type) else value(it, type) }, string("name"), string("description"),
			limit("min") ?: if (unsigned) 0.0 else null, limit("max"), string("unit"),
			SettingKind.entries.find { it.name.equals(meta["kind"]?.substring(text)?.trim()?.substringAfterLast(':'), ignoreCase = true) } ?: SettingKind.NORMAL,
			meta["options"]?.let { options(it.substring(text)) }.orEmpty(), string("asset_type"), meta["requires_restart"]?.substring(text)?.trim() == "true",
		)
	}

	private fun type(name: String): SettingType? = when (name.trim().removePrefix("::").removePrefix("std::").removePrefix("toast::").removePrefix("params::").trim()) {
		"bool" -> SettingType.BOOL
		"float", "double", "f32", "f64" -> SettingType.FLOAT
		"string" -> SettingType.STRING
		"AssetRef" -> SettingType.ASSET
		"glm::vec2" -> SettingType.VEC2
		"glm::vec3" -> SettingType.VEC3
		"glm::vec4" -> SettingType.VEC4
		"glm::quat" -> SettingType.QUAT
		else -> if (INTEGER.matches(name.trim())) SettingType.INT else null
	}

	private fun literal(text: String, code: CharSequence, range: TextRange): String? {
		val result = StringBuilder()
		var at = range.startOffset
		while (at < range.endOffset) {
			if (code[at].isWhitespace()) at++
			else if (code[at] == '"') {
				val end = code.indexOf('"', at + 1).takeIf { it in 0 until range.endOffset } ?: return null
				result.append(unescape(text.substring(at + 1, end)))
				at = end + 1
			} else return null
		}
		return result.toString()
	}

	private fun strings(text: String): String? = literal(text, withoutComments(text, false), TextRange(0, text.length))

	private fun unescape(text: String) = if ('\\' !in text) text else Regex("\\\\(u[0-9a-fA-F]{4}|.)").replace(text) { match ->
		when (val c = match.groupValues[1]) {
			"n" -> "\n"
			"t" -> "\t"
			else -> if (c.length == 5) c.drop(1).toInt(16).toChar().toString() else c
		}
	}

	private fun options(text: String): List<String> {
		val list = braces(text) ?: braces(constants(text.trim().substringAfterLast(':')) ?: return emptyList()) ?: return emptyList()
		return list.map { strings(it) ?: return emptyList() }
	}

	private fun braces(text: String): List<String>? {
		val code = withoutComments(text, false)
		val open = CONSTRUCTOR.find(code)?.range?.last ?: return null
		if (closing(code, open) != code.trimEnd().length - 1) return null
		return split(code, open + 1, closing(code, open)).map { it.substring(text) }
	}

	private fun items(text: String, type: SettingType): Any? = braces(text)?.map { value(it, type) ?: return null }

	private fun value(text: String, type: SettingType): Any? = when (type) {
		SettingType.BOOL -> when (val name = text.trim()) {
			"true" -> true
			"false" -> false
			else -> constants(name.substringAfterLast(':'))?.trim()?.toBooleanStrictOrNull()
		}
		SettingType.INT -> number(text)?.takeIf { it == Math.rint(it) }?.toLong()
		SettingType.FLOAT -> number(text)?.let(::tidy)
		SettingType.STRING, SettingType.ASSET -> strings(text) ?: braces(text)?.let { if (it.isEmpty()) "" else if (it.size == 1) strings(it[0]) else null }
		else -> vector(text, type)
	}

	private fun vector(text: String, type: SettingType): List<Double>? {
		val parts = braces(text)?.map { tidy(number(it) ?: return null) } ?: return null
		return when {
			parts.isEmpty() -> List(type.components) { if (type == SettingType.QUAT && it == 3) 1.0 else 0.0 }
			type == SettingType.QUAT -> if (parts.size == 4) parts.drop(1) + parts[0] else null
			parts.size == 1 -> List(type.components) { parts[0] }
			else -> parts.takeIf { it.size == type.components }
		}
	}

	private fun tidy(value: Double): Double = if (value.toString().length > 12) value.toFloat().toString().toDouble() else value

	private fun number(text: String): Double? = try {
		Calculator(text, 0).all()
	} catch (_: NumberFormatException) {
		null
	}

	private inner class Calculator(text: String, private val depth: Int) {
		private val tokens = TOKEN.findAll(CAST.replace(withoutComments(text, false), "")).map { it.value }.toList()
		private var at = 0

		fun all(): Double = sum().also { if (at != tokens.size) throw NumberFormatException() }

		private fun take(vararg any: String): String? = tokens.getOrNull(at)?.takeIf { it in any }?.also { at++ }

		private fun sum(): Double {
			var result = product()
			while (true) result = if (take("+", "-")?.let { it == "+" } ?: return result) result + product() else result - product()
		}

		private fun product(): Double {
			var result = one()
			while (true) result = if (take("*", "/")?.let { it == "*" } ?: return result) result * one() else result / one()
		}

		private fun one(): Double {
			if (take("-") != null) return -one()
			if (take("(") != null) return sum().also { if (take(")") == null) throw NumberFormatException() }
			val token = tokens.getOrNull(at++) ?: throw NumberFormatException()
			if (token[0].isDigit() || token[0] == '.') {
				val plain = token.replace("'", "")
				if (plain.startsWith("0x")) return plain.drop(2).trimEnd('u', 'U', 'l', 'L').toLong(16).toDouble()
				return plain.trimEnd('f', 'F', 'u', 'U', 'l', 'L').toDouble()
			}
			if (depth > 8 || !token[0].isLetter() && token[0] != '_') throw NumberFormatException()
			val value = constants(token.substringAfterLast(':')) ?: throw NumberFormatException()
			return Calculator(value.trim().removeSurrounding("{", "}"), depth + 1).all()
		}
	}

	companion object {
		private val STRUCT = Regex("\\b(?:struct|class)\\s+(?:\\w+_API\\s+)?(\\w+)(?:\\s+final)?\\s*:\\s*(?:public\\s+)?(?:\\w+\\s*::\\s*)*(Group|Sub)\\s*<")
		private val PARAM = Regex("[^\\w.>]((?:(?:\\w+\\s*::\\s*)*declare|param)\\s*\\(\\s*&)")
		private val FIELD = Regex("([\\w:<>,\\s]+?)\\s+\\w+\\s*[={]?\\s*$")
		private val META = Regex("^\\s*\\.(\\w+)\\s*=")
		private val INTEGER = Regex("(?:std::)?(?:u?int(?:8|16|32|64)?_t|[iu](?:8|16|32|64)|usize|isize|size_t|(?:unsigned |signed )?(?:int|long|short|char|long long)|unsigned)")
		private val UNSIGNED = Regex("(?:std::)?(?:u.*|size_t)")
		private val CONSTRUCTOR = Regex("^\\s*(?:(?:[\\w:]+(?:\\s*<[^;{(]*>)?)?\\s*\\{|(?:\\w+::)*(?:vec[234]|quat|string|vector|AssetRef)(?:\\s*<[^;{(]*>)?\\s*\\()")
		private val CAST = Regex("\\bstatic_cast\\s*<[^>]*>|\\b(?:f32|f64|float|double|int|[iu](?:8|16|32|64)|u?int\\d+_t)\\s*(?=[({])")
		private val TOKEN = Regex("(?:\\d|\\.\\d)(?:[\\w.']|(?<=[eE])[-+])*|[A-Za-z_][\\w:]*|\\S")
		private val CONSTANT = Regex("\\bconstexpr\\s+(?:static\\s+|inline\\s+)?[\\w:]+(?:\\s*<[^;=]*?>)?\\s+(\\w+)\\s*(?:=\\s*([^;]+)|(\\{[^;]*}))\\s*;")

		fun constants(text: String): Map<String, String> {
			val found = LinkedHashMap<String, String>()
			for (match in CONSTANT.findAll(withoutComments(text, false))) {
				val value = match.groups[2] ?: match.groups[3] ?: continue
				found.putIfAbsent(match.groupValues[1], text.substring(value.range))
			}
			return found
		}
	}
}
