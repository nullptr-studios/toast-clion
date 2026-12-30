package es.nullptr.toast.lua

import com.intellij.psi.PsiElement

internal sealed interface Shape {
	data class Named(val name: String, val of: List<Shape> = emptyList()) : Shape {
		override fun toString() = name.removeSuffix("{}") + if (of.isEmpty()) "" else of.joinToString(", ", "<", ">")
	}

	data class ListOf(val of: Shape) : Shape {
		override fun toString() = if (of is OneOf) "($of)[]" else "$of[]"
	}

	data class Function(val parameters: List<Pair<String, Shape>>, val returns: List<Shape>, val generics: Map<String, Shape?> = emptyMap()) : Shape {
		override fun toString() = "fun${parameters.joinToString(", ", "(", ")") { "${it.first}: ${it.second}" }}" + if (returns.isEmpty()) "" else returns.joinToString(", ", ": ")
	}

	data class Fields(val fields: Map<String, Shape>) : Shape {
		override fun toString() = fields.entries.joinToString(", ", "{ ", " }") { "${it.key}: ${it.value}" }
	}

	data class OneOf(val of: List<Shape>) : Shape {
		override fun toString() = of.joinToString("|")
	}

	data class Code(val element: PsiElement) : Shape {
		override fun toString() = "table"
	}

	data class Global(val path: String) : Shape {
		override fun toString() = path
	}

	data object Self : Shape {
		override fun toString() = "self"
	}

	fun with(names: Map<String, Shape>): Shape = if (names.isEmpty()) this else when (this) {
		is Named -> if (of.isEmpty()) names[name] ?: this else Named(name, of.map { it.with(names) })
		is ListOf -> ListOf(of.with(names))
		is Function -> Function(parameters.map { it.first to it.second.with(names) }, returns.map { it.with(names) }, generics)
		is Fields -> Fields(fields.mapValues { it.value.with(names) })
		is OneOf -> oneOf(of.map { it.with(names) }) ?: this
		else -> this
	}

	val isKnown: Boolean get() = !(this is Named && name in VAGUE)

	companion object {
		private val VAGUE = setOf("any", "unknown", "nil", "table", "function", "void", "userdata")
		val NUMBER = Named("number")
		val INTEGER = Named("integer")
		val STRING = Named("string")
		val BOOLEAN = Named("boolean")
		val NIL = Named("nil")

		fun oneOf(shapes: List<Shape>): Shape? {
			val all = shapes.flatMap { if (it is OneOf) it.of else listOf(it) }.distinct()
			val some = all.filter { it != NIL }
			return if (some.size > 1) OneOf(some) else some.firstOrNull() ?: all.firstOrNull()
		}

		fun parse(text: String): Shape? = ShapeReader(text, 0).read()
	}
}

internal class ShapeReader(private val text: String, var at: Int) {
	fun read(): Shape? {
		val found = ArrayList<Shape>()
		while (true) {
			found += one() ?: return Shape.oneOf(found)
			val end = at
			spaces()
			if (text.getOrNull(at) != '|') {
				at = end
				return Shape.oneOf(found)
			}
			at++
			spaces()
		}
	}

	private fun one(): Shape? {
		var shape: Shape = when (val c = text.getOrNull(at)) {
			null -> return null
			'(' -> {
				at++
				spaces()
				val inside = read() ?: return null
				spaces()
				if (!take(')')) return null
				inside
			}
			'{' -> fields() ?: return null
			'"', '\'' -> {
				val end = text.indexOf(c, at + 1).takeIf { it >= 0 } ?: return null
				at = end + 1
				Shape.STRING
			}
			'`' -> {
				at++
				val inside = one() ?: return null
				take('`')
				inside
			}
			else -> {
				val name = NAME.matchAt(text, at)?.value ?: return null
				at += name.length
				when {
					name == "fun" && text.getOrNull(at) == '(' -> function() ?: return null
					name[0].isDigit() || name[0] == '-' -> Shape.INTEGER
					name == "true" || name == "false" -> Shape.BOOLEAN
					text.getOrNull(at) == '<' -> Shape.Named(name, list('>') { read() } ?: return null)
					else -> Shape.Named(name)
				}
			}
		}
		while (true) {
			if (text.startsWith("[]", at)) {
				shape = Shape.ListOf(shape)
				at += 2
			} else if (!take('?')) return shape
		}
	}

	private fun function(): Shape? {
		val parameters = list(')') {
			val name = PARAMETER.matchAt(text, at) ?: return@list null
			at = name.range.last + 1
			spaces()
			val type = if (take(':')) {
				spaces()
				read() ?: return@list null
			} else Shape.Named("any")
			name.groupValues[1] to type
		} ?: return null
		val end = at
		spaces()
		val returns = ArrayList<Shape>()
		if (take(':')) {
			do {
				spaces()
				returns += read() ?: break
			} while (take(','))
		} else at = end
		return Shape.Function(if (parameters.firstOrNull()?.first == "self") parameters.drop(1) else parameters, returns)
	}

	private fun fields(): Shape? {
		var element: Shape? = null
		val fields = list('}') {
			if (take('[')) {
				read() ?: return@list null
				if (!take(']')) return@list null
				spaces()
				if (!take(':')) return@list null
				spaces()
				return@list ("" to (read() ?: return@list null)).also { element = it.second }
			}
			val name = PARAMETER.matchAt(text, at) ?: return@list null
			at = name.range.last + 1
			spaces()
			if (!take(':')) return@list null
			spaces()
			name.groupValues[1] to (read() ?: return@list null)
		} ?: return null
		return element?.let { Shape.Named("table", listOf(Shape.Named("any"), it)) } ?: Shape.Fields(fields.toMap())
	}

	private fun <T : Any> list(end: Char, item: () -> T?): List<T>? {
		at++
		val found = ArrayList<T>()
		while (true) {
			spaces()
			if (take(end)) return found
			found += item() ?: return null
			spaces()
			if (!take(',') && text.getOrNull(at) != end) return null
		}
	}

	private fun take(c: Char): Boolean = (text.getOrNull(at) == c).also { if (it) at++ }

	private fun spaces() {
		while (text.getOrNull(at).let { it == ' ' || it == '\t' }) at++
	}

	private companion object {
		val NAME = Regex("-?\\w+(?:\\.\\w+)*")
		val PARAMETER = Regex("(\\w+|\\.\\.\\.)\\??")
	}
}
