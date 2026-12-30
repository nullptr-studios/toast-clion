package es.nullptr.toast.cpp

enum class FieldKind(val word: String) {
	BOOL("a bool"), INT("an integer"), FLOAT("a number"), DOUBLE("a number"), STRING("a string"), UID("a node or an asset"), VEC2("a vec2"), VEC3("a vec3"), VEC4("a vec4"), QUATERNION("a quaternion");

	val isNumber: Boolean get() = this == INT || this == FLOAT || this == DOUBLE

	companion object {
		private val VECTOR = Regex("vector\\s*<(.*)>\\s*$", RegexOption.DOT_MATCHES_ALL)
		private val INTEGERS = setOf("int", "int8_t", "int16_t", "int32_t", "int64_t", "uint8_t", "uint16_t", "uint32_t", "uint64_t", "i8", "i16", "i32", "i64", "u8", "u16", "u32", "u64", "isize", "usize")
		private val STD_INTEGERS = INTEGERS + setOf("size_t", "ptrdiff_t", "byte", "intptr_t", "uintptr_t", "intmax_t", "uintmax_t")
		private val MATH = Regex("(?:vec[234]|quat|quaternion)")

		fun isArray(type: String) = "vector<" in type

		fun element(type: String): String = if (isArray(type)) VECTOR.find(type)?.groupValues?.get(1)?.trim().orEmpty() else type.trim()

		private fun bare(element: String): String {
			var name = element
			for (prefix in listOf("toast::", "std::", "glm::")) while (name.startsWith(prefix)) name = name.removePrefix(prefix)
			return name
		}

		fun of(type: String): FieldKind {
			val element = element(type)
			val bare = bare(element)
			return when {
				"Handle<" in element || bare.startsWith("Box<") -> UID
				bare == "bool" -> BOOL
				bare == "float" || bare == "f32" -> FLOAT
				bare == "double" || bare == "f64" -> DOUBLE
				bare == "string" -> STRING
				bare == "UID" -> UID
				bare == "vec2" -> VEC2
				bare == "vec3" -> VEC3
				bare == "vec4" -> VEC4
				bare == "quat" || bare == "quaternion" -> QUATERNION
				else -> INT
			}
		}

		fun isUnsupported(type: String, aliases: Map<String, String> = emptyMap()): Boolean {
			val element = element(type)
			if (of(type) != INT || bare(element) in INTEGERS) return false
			aliases[element]?.let { return it != element && (of(it) != INT || isUnsupported(it, aliases - element)) }
			return '<' in element || MATH.matches(element.substringAfterLast("::")) && "::" in element || element.startsWith("glm::") || element.startsWith("std::") && element.removePrefix("std::") !in STD_INTEGERS
		}
	}
}
