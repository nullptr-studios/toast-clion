package es.nullptr.toast.cpp

object CppNames {
	private val NAME = Regex("[A-Za-z_]\\w*")
	private val KEYWORDS = ("alignas alignof and and_eq asm auto bitand bitor bool break case catch char char8_t char16_t char32_t class compl concept const consteval constexpr constinit const_cast continue co_await co_return co_yield decltype default delete do double dynamic_cast else enum explicit export extern false float for friend goto if inline int long mutable namespace new noexcept not not_eq nullptr operator or or_eq private protected public register reinterpret_cast requires return short signed sizeof static static_assert static_cast struct switch template this thread_local throw true try typedef typeid typename union unsigned using virtual void volatile wchar_t while xor xor_eq").split(' ').toSet()
	private val LUA_KEYWORDS = "and break do else elseif end false for function goto if in local nil not or repeat return then true until while".split(' ').toSet()

	fun isName(text: String) = NAME.matches(text) && text !in KEYWORDS
	fun isLuaName(text: String) = NAME.matches(text) && text !in LUA_KEYWORDS
	fun isNamespace(text: String) = text.split("::").all(::isName)

	fun snake(name: String): String = name.replace(Regex("(?<=[a-z0-9])(?=[A-Z][a-z])|(?<=[a-z])(?=[A-Z0-9])|(?<=[A-Z])(?=[A-Z][a-z])"), "_").lowercase()

	fun pascal(name: String): String = name.split('_', '-', ' ', '.').filter { it.isNotEmpty() }.joinToString("") { it.replaceFirstChar(Char::uppercase) }

	fun parameters(text: String): List<CppParameter>? {
		if (text.isBlank()) return emptyList()
		if (text.count { it == '<' } != text.count { it == '>' } || text.any { it in ";{}#\"" } || text.trimEnd().endsWith(',') || Regex(",\\s*,").containsMatchIn(text)) return null
		val found = CppFile.parse("struct X { void f($text); };").types.singleOrNull()?.methods?.singleOrNull()?.parameters ?: return null
		return found.takeIf { all -> all.isNotEmpty() && all.all { isName(it.name) && it.type.isNotEmpty() } && all.map { it.name }.toSet().size == all.size }
	}
}
