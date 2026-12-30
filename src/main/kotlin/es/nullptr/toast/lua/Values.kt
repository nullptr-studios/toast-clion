package es.nullptr.toast.lua

import com.intellij.lua.psi.LuaElementTypes
import com.intellij.lua.psi.impl.LuaIndexExprImpl
import com.intellij.lua.psi.impl.LuaLocalFuncDefImpl
import com.intellij.lua.psi.impl.LuaNameDefImpl
import com.intellij.lua.psi.impl.LuaNameExprImpl
import com.intellij.lua.psi.impl.LuaParamNameDefImpl
import com.intellij.lua.psi.impl.LuaTableFieldImpl
import com.intellij.lua.resolve.LuaScopeWalker
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.psi.PsiComment
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiWhiteSpace
import com.intellij.psi.SyntaxTraverser
import com.intellij.psi.tree.IElementType
import com.intellij.psi.util.CachedValue
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.PsiModificationTracker
import es.nullptr.toast.assets.AssetIndex
import es.nullptr.toast.assets.Uid
import es.nullptr.toast.reflect.ReflectDatabase
import es.nullptr.toast.tnode.TnodeLanguage
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap

private val PsiElement.kind: IElementType? get() = node?.elementType

internal fun arguments(call: PsiElement): List<PsiElement> = call.children.firstOrNull { it.kind == LuaElementTypes.LIST_ARGS || it.kind == LuaElementTypes.SINGLE_ARG }?.children.orEmpty().toList()

internal fun string(literal: PsiElement?): String? {
	if (literal?.kind != LuaElementTypes.LITERAL_EXPR) return null
	val text = literal.text
	return if (text.length >= 2 && text[0] in "\"'" && text.last() == text[0]) text.substring(1, text.length - 1) else null
}

internal class ScriptFacts(file: PsiFile) {
	class Assigned(val target: PsiElement, val values: PsiElement?, val index: Int, val isTop: Boolean)

	class Cast(val offset: Int, val shape: Shape, val isAdded: Boolean)

	val text: CharSequence = file.text
	val script = LuaScript.parse(text)
	val notes = LuaNotes(text).also { it.isIn(file.originalFile.virtualFile) }

	val own = HashMap<String, MutableList<Assigned>>()
	val fields = HashMap<String, LuaTableFieldImpl>()
	val functions = HashMap<String, PsiElement>()
	val locals = HashMap<String, MutableList<Assigned>>()

	val elements = HashMap<String, MutableList<PsiElement>>()

	val calls = HashMap<String, MutableList<PsiElement>>()

	val handlers = HashMap<String, MutableList<PsiElement>>()
	val casts: Map<String, List<Cast>> = CAST.findAll(text).mapNotNull { match ->
		Shape.parse(match.groupValues[3])?.let { match.groupValues[1] to Cast(match.range.first, it, match.groupValues[2] == "+") }
	}.groupBy({ it.first }, { it.second })

	init {
		for (element in SyntaxTraverser.psiTraverser(file)) {
			ProgressManager.checkCanceled()
			when (element.kind) {
				LuaElementTypes.ASSIGN_STAT -> assignment(element)
				LuaElementTypes.CALL_EXPR -> call(element)
				LuaElementTypes.CLASS_METHOD_DEF -> element.children.firstOrNull { it.kind == LuaElementTypes.CLASS_METHOD_NAME }?.let { name ->
					if (name.firstChild?.text == script.module) functions[name.lastChild.text] = element
				}
				LuaElementTypes.LOCAL_DEF -> if (element.parent is PsiFile) {
					val names = element.children.firstOrNull { it.kind == LuaElementTypes.NAME_LIST }?.children
					val table = element.children.firstOrNull { it.kind == LuaElementTypes.EXPR_LIST }?.children?.firstOrNull()
					if (names?.firstOrNull()?.let { (it as? LuaNameDefImpl)?.name } == script.module && table?.kind == LuaElementTypes.TABLE_EXPR)
						for (field in table.children) if (field is LuaTableFieldImpl) field.name?.let { fields[it] = field }
				}
			}
		}
	}

	private fun assignment(statement: PsiElement) {
		val values = statement.children.firstOrNull { it.kind == LuaElementTypes.EXPR_LIST }
		val isTop = generateSequence(statement.parent) { it.parent }.takeWhile { it !is PsiFile }.none { it.kind == LuaElementTypes.FUNC_BODY }
		statement.children.firstOrNull { it.kind == LuaElementTypes.VAR_LIST }?.children?.forEachIndexed { i, target ->
			val value = values?.children?.getOrNull(i)
			when (target) {
				is LuaNameExprImpl -> locals.getOrPut(target.referenceName ?: return@forEachIndexed, ::ArrayList) += Assigned(target, values, i, isTop)
				is LuaIndexExprImpl -> {
					val of = target.firstChild ?: return@forEachIndexed
					val name = memberName(target)
					if (name == null) value?.let { elements.getOrPut(of.text, ::ArrayList) += it }
					else if (of.text == script.module || of.text == "self") {
						if (value?.kind == LuaElementTypes.CLOSURE_EXPR && isTop) functions[name] = value
						own.getOrPut(name, ::ArrayList) += Assigned(target, values, i, isTop)
					}
				}
			}
		}
	}

	private fun call(call: PsiElement) {
		val callee = call.firstChild ?: return
		val name = (callee as? LuaNameExprImpl)?.referenceName ?: (callee as? LuaIndexExprImpl)?.let(::memberName) ?: return
		calls.getOrPut(name, ::ArrayList) += call
		val arguments = arguments(call)
		if (name == "connect" || name == "subscribe") string(arguments.getOrNull(1))?.let { handlers.getOrPut(it, ::ArrayList) += call }
		if (callee.text == "table.insert") arguments.lastOrNull()?.takeIf { arguments.size > 1 }?.let { elements.getOrPut(arguments[0].text, ::ArrayList) += it }
	}

	companion object {
		private val CAST = Regex("---[ \\t]*@cast[ \\t]+(\\w+)[ \\t]+([+-]?)([^\\n]+)")

		fun memberName(index: LuaIndexExprImpl): String? = if (index.lastChild?.text == "]") null else index.name

		fun of(file: PsiFile): ScriptFacts = CachedValuesManager.getCachedValue(file) { CachedValueProvider.Result.create(ScriptFacts(file), file) }
	}
}

internal class Values private constructor(private val file: PsiFile, private val memo: MutableMap<PsiElement, Optional<Shape>>) {
	private val project = file.project
	private val original = file.originalFile
	private val facts = ScriptFacts.of(file)
	private val script = facts.script
	private val types = LuaClasses(project, facts.notes)
	private val busy = HashSet<PsiElement>()
	private val cut = HashSet<PsiElement>()
	private var steps = 0

	fun of(element: PsiElement): Shape? {
		memo[element]?.let { return it.orElse(null) }
		if (element in busy || busy.size > MOST_DEEP || ++steps > MOST_STEPS) {
			cut += element
			return null
		}
		ProgressManager.checkCanceled()
		busy += element
		val found = try {
			find(element)?.let(types::plain)
		} finally {
			busy -= element
		}
		cut -= element
		if (cut.isEmpty()) memo[element] = Optional.ofNullable(found)
		return found
	}

	private fun find(element: PsiElement): Shape? = when (element) {
		is LuaNameExprImpl -> name(element)
		is LuaIndexExprImpl -> {
			val of = element.firstChild
			val name = ScriptFacts.memberName(element)
			if (of == null) null else if (name != null) of(of)?.let { member(it, name) } else {
				val key = string(element.children.getOrNull(1))
				val table = of(of)
				(if (key != null && table != null) member(table, key) else null) ?: element(table, of)
			}
		}
		is LuaParamNameDefImpl -> parameter(element)
		is LuaNameDefImpl -> local(element)
		is LuaLocalFuncDefImpl -> Shape.Code(element)
		else -> when (element.kind) {
			LuaElementTypes.FUNC_DEF, LuaElementTypes.TABLE_EXPR, LuaElementTypes.CLOSURE_EXPR -> Shape.Code(element)
			LuaElementTypes.CALL_EXPR -> returns(element).firstOrNull()
			LuaElementTypes.PAREN_EXPR -> element.children.firstOrNull()?.let(::of)
			LuaElementTypes.BINARY_EXPR -> binary(element)
			LuaElementTypes.UNARY_EXPR -> element.children.lastOrNull()?.let { value ->
				when (element.firstChild.text) {
					"not" -> Shape.BOOLEAN
					"#" -> Shape.INTEGER
					else -> of(value)
				}
			}
			LuaElementTypes.LITERAL_EXPR -> element.text.let {
				when {
					it == "nil" -> Shape.NIL
					it == "true" || it == "false" -> Shape.BOOLEAN
					it[0] == '"' || it[0] == '\'' || it[0] == '[' -> Shape.STRING
					it[0].isDigit() || it[0] == '.' && it != "..." -> if (it.all(Char::isDigit)) Shape.INTEGER else Shape.NUMBER
					else -> null
				}
			}
			else -> null
		}
	}

	private fun name(name: LuaNameExprImpl): Shape? {
		if (isSelf(name) || isTable(name)) return Shape.Self
		val word = name.referenceName ?: return null
		val made = LuaScopeWalker.resolve(name) ?: return types.global(word)
		val (from, to) = made.textRange.startOffset to name.textRange.startOffset
		val cast = facts.casts[word]?.lastOrNull { it.offset in from..to } ?: return of(made)
		return if (cast.isAdded) Shape.oneOf(listOfNotNull(of(made), cast.shape)) else cast.shape
	}

	private fun isSelf(name: LuaNameExprImpl): Boolean {
		if (name.referenceName == "self") return ScriptNode.isSelf(script, name.textRange.startOffset)
		if (name.referenceName != script.module || parents(name).none { it.kind == LuaElementTypes.FUNC_BODY }) return false
		return LuaScopeWalker.resolve(name).let { it is LuaNameDefImpl && it.parent?.parent?.parent is PsiFile }
	}

	fun isTable(name: LuaNameExprImpl): Boolean = name.referenceName == script.module && parents(name).none { it.kind == LuaElementTypes.FUNC_BODY }

	private fun parents(element: PsiElement) = generateSequence(element.parent) { it.parent }.takeWhile { it !is PsiFile }

	private fun local(name: LuaNameDefImpl): Shape? {
		val statement = name.parent?.parent ?: return null
		val notes = notes(name)
		notes.type?.let { return it }
		notes.className?.let { return Shape.Named(it) }
		val index = name.parent.children.filterIsInstance<LuaNameDefImpl>().indexOf(name)
		val made = value(statement.children.firstOrNull { it.kind == LuaElementTypes.EXPR_LIST }, index)
		if (made != null && made != Shape.NIL && !isEmpty(made)) return made
		return facts.locals[name.name].orEmpty().asSequence().filter { LuaScopeWalker.resolve(it.target as LuaNameExprImpl) == name }.take(MOST_USES)
			.mapNotNull { value(it.values, it.index) }.firstOrNull { it != Shape.NIL && !isEmpty(it) } ?: made
	}

	private fun value(list: PsiElement?, index: Int): Shape? {
		val values = list?.children ?: return null
		if (index < values.size - 1 || index == 0) return values.getOrNull(index)?.let(::of)
		val last = values.lastOrNull() ?: return null
		val rest = index - values.size + 1
		return if (rest == 0) of(last) else if (last.kind == LuaElementTypes.CALL_EXPR) returns(last).getOrNull(rest) else null
	}

	private fun notes(element: PsiElement): Notes = Notes.above(facts.text, element.textRange.startOffset)

	private fun notesOf(function: PsiElement): Notes = notes(generateSequence(function.firstChild) { it.nextSibling }.first { it !is PsiComment && it !is PsiWhiteSpace })

	private fun parameter(name: LuaParamNameDefImpl): Shape? {
		val parent = name.parent ?: return null
		val names = parent.children.filterIsInstance<LuaParamNameDefImpl>()
		val index = names.indexOf(name)
		if (parent.kind == LuaElementTypes.FOR_A_STAT) return Shape.INTEGER
		if (parent.kind == LuaElementTypes.FOR_B_STAT) return parent.children.firstOrNull { it.kind == LuaElementTypes.EXPR_LIST }?.children?.firstOrNull()?.let { iterated(it, index) }
		val function = parent.parent ?: return null
		val notes = notesOf(function)
		notes.parameters[name.name]?.let { return it }
		(notes.type as? Shape.Function)?.parameters?.getOrNull(index)?.let { return it.second }
		if (function.kind == LuaElementTypes.CLOSURE_EXPR) (expected(function)?.let(::function))?.parameters?.getOrNull(index)?.second?.takeIf { it.isKnown }?.let { return it }
		val own = facts.functions.entries.firstOrNull { it.value == function }?.key
		val place = if (names.firstOrNull()?.name == "self") index - 1 else index
		if (own != null) {
			facts.handlers[own].orEmpty().firstNotNullOfOrNull { sent(it, place) }?.let { return it }
			types.handler(names.map { it.name.orEmpty() }.filter { it != "self" })?.getOrNull(place)?.let { return it }
		}
		val called = own ?: (function as? LuaLocalFuncDefImpl)?.name ?: return null
		val given = facts.calls[called].orEmpty().asSequence().filter { call -> call.firstChild.let { if (own == null) it is LuaNameExprImpl else it is LuaIndexExprImpl && of(it.firstChild) == Shape.Self } }
			.take(MOST_USES).mapNotNull { call -> arguments(call).getOrNull(if (own == null) index else place)?.let(::of) }.filter { it.isKnown && it != Shape.NIL }.distinct().toList()
		return types.shared(given, self) ?: Shape.Self.takeIf { given.isEmpty() && name.name == "self" && function is LuaLocalFuncDefImpl }
	}

	private fun sent(call: PsiElement, index: Int): Shape? {
		val callee = call.firstChild as? LuaIndexExprImpl ?: return null
		val source = if (callee.name == "subscribe") arguments(call).firstOrNull() else callee.firstChild
		return (source?.let(::of) as? Shape.Named)?.takeIf { it.name.startsWith("Signal") || it.name == "EventDescriptor" }?.of?.getOrNull(index)
	}

	private fun iterated(list: PsiElement, index: Int): Shape? {
		if (list.kind != LuaElementTypes.CALL_EXPR) return null
		val function = (list.firstChild as? LuaNameExprImpl)?.referenceName
		if (function != "ipairs" && function != "pairs") return null
		val table = arguments(list).firstOrNull() ?: return null
		if (index == 1) return element(of(table), table)
		return if (function == "ipairs") Shape.INTEGER else (of(table) as? Shape.Named)?.takeIf { it.name == "table" }?.of?.firstOrNull()
	}

	private fun element(shape: Shape?, table: PsiElement?): Shape? = when (val plain = shape?.let(types::plain)) {
		is Shape.ListOf -> plain.of
		is Shape.Named -> if (plain.name == "table") plain.of.getOrNull(1) else null
		is Shape.OneOf -> plain.of.firstNotNullOfOrNull { element(it, null) }
		is Shape.Code -> Shape.oneOf(plain.element.children.asSequence().filterIsInstance<LuaTableFieldImpl>().take(MOST_USES).mapNotNull { field -> field.children.lastOrNull()?.let(::of) }.toList())
		else -> null
	} ?: table?.let { facts.elements[it.text] }.orEmpty().asSequence().take(MOST_USES).mapNotNull(::of).firstOrNull { it != Shape.NIL }

	private fun binary(element: PsiElement): Shape? {
		val sides = element.children.filter { it.kind != LuaElementTypes.BINARY_OP }
		if (sides.size < 2) return null
		val operator = element.children.firstOrNull { it.kind == LuaElementTypes.BINARY_OP }?.text
		if (operator == "and") return of(sides[1])
		if (operator == "or") return Shape.oneOf(sides.take(2).mapNotNull(::of))
		if (operator == "..") return Shape.STRING
		val name = OPERATORS[operator] ?: return if (operator in COMPARISONS) Shape.BOOLEAN else null
		val (left, right) = of(sides[0]) to of(sides[1])
		return types.operator(left, name, right) ?: types.operator(right, name, left) ?: Shape.NUMBER.takeIf { left == null || right == null || left.isNumber && right.isNumber }?.takeIf { left != null || right != null }
	}

	private val Shape.isNumber get() = this == Shape.NUMBER || this == Shape.INTEGER

	private fun returns(call: PsiElement): List<Shape?> {
		val callee = call.firstChild ?: return emptyList()
		val arguments = arguments(call)
		fun first() = listOf(arguments.firstOrNull()?.let(::of))
		if (callee is LuaNameExprImpl) when (callee.referenceName) {
			"pcall" -> return listOf(Shape.BOOLEAN) + arguments.firstOrNull()?.let(::of)?.let { returned(it, emptyList()) }.orEmpty()
			"assert", "setmetatable" -> return first()
			"tostring" -> return listOf(Shape.STRING)
		}
		if (callee is LuaIndexExprImpl) {
			val of = callee.firstChild.text
			when (callee.name) {
				"create" -> if (of == "Signal") return listOf(types.signal(arguments.map { string(it).orEmpty() }))
				"remove" -> if (of == "table") return listOf(arguments.firstOrNull()?.let { element(of(it), it) })
				"format" -> if (of == "string") return listOf(Shape.STRING)
				"find" -> string(arguments.firstOrNull())?.let { path -> start(callee.firstChild)?.let { inScenes(it, path) } }?.let { return listOf(it) }
			}
		}
		return of(callee)?.let { returned(it, arguments) }.orEmpty()
	}

	private fun returned(function: Shape, arguments: List<PsiElement>): List<Shape?> = when (function) {
		is Shape.Function -> {
			val names = bound(function, arguments)
			function.returns.map { types.plain(it.with(names)) }
		}
		is Shape.Code -> inCode(function.element)
		is Shape.OneOf -> function.of.firstNotNullOfOrNull { each -> returned(each, arguments).ifEmpty { null } }.orEmpty()
		else -> emptyList()
	}

	private fun inCode(function: PsiElement): List<Shape?> {
		val body = function.children.firstOrNull { it.kind == LuaElementTypes.FUNC_BODY } ?: return emptyList()
		notesOf(function).returns.let { if (it.isNotEmpty()) return it.map(types::plain) }
		val lists = SyntaxTraverser.psiTraverser(body).expand { it == body || it.kind != LuaElementTypes.FUNC_BODY }.filter { it.kind == LuaElementTypes.RETURN_STAT }
			.mapNotNull { each -> each.children.firstOrNull { it.kind == LuaElementTypes.EXPR_LIST } }.take(MOST_USES).toList()
		return (0 until (lists.maxOfOrNull { it.children.size } ?: 0)).map { i -> Shape.oneOf(lists.mapNotNull { value(it, i) }) }
	}

	private fun function(shape: Shape): Shape.Function? = when (shape) {
		is Shape.Function -> shape
		is Shape.OneOf -> shape.of.firstNotNullOfOrNull(::function)
		else -> null
	}

	private fun bound(function: Shape.Function, arguments: List<PsiElement>): Map<String, Shape> {
		if (function.generics.isEmpty()) return emptyMap()
		val found = HashMap<String, Shape>()
		function.parameters.forEachIndexed { i, (_, wanted) -> arguments.getOrNull(i)?.let { bind(wanted, it, function.generics.keys, found) } }
		for ((name, base) in function.generics) if (name !in found) found[name] = base ?: Shape.Named("any")
		return found
	}

	private fun bind(wanted: Shape, argument: PsiElement, names: Set<String>, found: MutableMap<String, Shape>) {
		if (wanted is Shape.OneOf) return wanted.of.forEach { bind(it, argument, names, found) }
		val text = string(argument)
		if (text != null && wanted is Shape.Named && wanted.name == "TypeMarker") (wanted.of.singleOrNull() as? Shape.Named)?.let { if (types.isNode(text)) found.putIfAbsent(it.name, Shape.Named(text.replace("::", "."))) }
		else if (wanted.toString().split(WORDS).any { it in names }) of(argument)?.let { bind(wanted, it, names, found) }
	}

	private fun bind(wanted: Shape, given: Shape, names: Set<String>, found: MutableMap<String, Shape>) {
		when (wanted) {
			is Shape.Named -> if (wanted.name in names) found.putIfAbsent(wanted.name, given) else if (given is Shape.Named && given.name == wanted.name) wanted.of.zip(given.of).forEach { (a, b) -> bind(a, b, names, found) }
			is Shape.ListOf -> if (given is Shape.ListOf) bind(wanted.of, given.of, names, found)
			is Shape.OneOf -> wanted.of.forEach { bind(it, given, names, found) }
			else -> Unit
		}
	}

	fun expected(element: PsiElement): Shape? {
		val parent = element.parent ?: return null
		val index = parent.children.indexOf(element)
		val shape = when (parent.kind) {
			LuaElementTypes.LIST_ARGS, LuaElementTypes.SINGLE_ARG -> {
				val call = parent.parent
				val function = call.firstChild?.let(::of)?.let(::function) ?: return null
				val others = arguments(call).toMutableList()
				function.parameters.getOrNull(index)?.second?.with(bound(function, others.take(index)))
			}
			LuaElementTypes.EXPR_LIST -> {
				val statement = parent.parent
				when (statement.kind) {
					LuaElementTypes.LOCAL_DEF, LuaElementTypes.ASSIGN_STAT -> statement.children.firstOrNull { it.kind == LuaElementTypes.NAME_LIST || it.kind == LuaElementTypes.VAR_LIST }?.children?.firstOrNull()?.let { notes(it).type }
					LuaElementTypes.RETURN_STAT -> parents(statement).firstOrNull { it.kind == LuaElementTypes.FUNC_BODY }?.parent?.let { notesOf(it).returns.getOrNull(index) }
					else -> null
				}
			}
			LuaElementTypes.TABLE_FIELD -> {
				val outer = parent.parent?.let(::expected)
				val key = (parent as LuaTableFieldImpl).takeIf { it.children.size == 1 && it.firstChild != element }?.name
				if (key != null) outer?.let { member(it, key) } else element(outer, null)
			}
			else -> null
		}
		return shape?.let(types::plain)
	}

	fun member(of: Shape, name: String): Shape? = when (of) {
		Shape.Self -> own(name)
		is Shape.Fields -> of.fields[name]
		is Shape.OneOf -> of.of.firstNotNullOfOrNull { member(it, name) }
		is Shape.Code -> field(of.element, name)
		else -> types.members(of)[name]?.shape
	}?.let(types::plain)

	private fun field(table: PsiElement, name: String): Shape? {
		val field = table.children.firstOrNull { it is LuaTableFieldImpl && it.name == name } ?: return null
		return notes(field).type ?: field.children.lastOrNull()?.let(::of)
	}

	private fun own(name: String): Shape? {
		script.type?.let { facts.notes.classes[it.name] }?.members?.get(name)?.takeIf { name !in facts.functions }?.shape?.let { return filled(it) }
		val assigned = facts.own[name].orEmpty()
		assigned.firstNotNullOfOrNull { notes(it.target).type }?.let { return filled(it) }
		val field = facts.fields[name]
		val values = { isTop: Boolean -> assigned.asSequence().filter { it.isTop == isTop }.take(MOST_USES).mapNotNull { value(it.values, it.index) }.map(::filled).filter { it != Shape.NIL } }
		val top = field?.let { notes(it).type ?: it.children.lastOrNull()?.let(::of) }?.let(::filled)?.takeIf { it != Shape.NIL } ?: values(true).firstOrNull()
		if (top != null && !isEmpty(top)) return top
		facts.functions[name]?.let { return Shape.Code(it) }
		if (field == null && assigned.none { it.isTop }) types.members(self)[name]?.let { return it.shape }
		return values(false).firstOrNull { !isEmpty(it) } ?: top ?: siblings[name]?.let { Shape.Function(emptyList(), emptyList()) }
	}

	private fun isEmpty(shape: Shape) = shape is Shape.Code && shape.element.kind == LuaElementTypes.TABLE_EXPR && shape.element.children.isEmpty()

	private fun filled(shape: Shape): Shape {
		if (shape is Shape.Named && shape.name == "TypeMarker") return shape.of.firstOrNull() ?: shape
		if (shape is Shape.Code && shape.element.kind == LuaElementTypes.TABLE_EXPR) {
			val first = shape.element.children.firstOrNull() as? LuaTableFieldImpl
			if (first != null && first.name == null) (first.children.lastOrNull()?.let(::of) as? Shape.Named)?.takeIf { it.name == "TypeMarker" }?.let { return Shape.ListOf(filled(it)) }
		}
		return shape
	}

	val self: Shape.Named by lazy { Shape.Named(selfType()) }

	private fun selfType(): String {
		val declared = script.type?.base?.takeIf(types::isClass)
		if (isLimited) return declared ?: NODE
		return attached(original) ?: declared ?: NODE
	}

	private val isLimited get() = ApplicationManager.getApplication().isDispatchThread || DumbService.isDumb(project)

	val siblings: Map<String, SiblingFunction> by lazy { if (isLimited) emptyMap() else siblings(original) }

	fun start(of: PsiElement): NodePaths.From? {
		if (of is LuaNameExprImpl) return if (isSelf(of)) NodePaths.From.NODE else null
		val callee = of.takeIf { it.kind == LuaElementTypes.CALL_EXPR }?.firstChild as? LuaIndexExprImpl ?: return null
		if ((callee.firstChild as? LuaNameExprImpl)?.let(::isSelf) != true) return null
		return when (callee.name) {
			"root" -> NodePaths.From.ROOT
			"parent" -> NodePaths.From.PARENT
			else -> null
		}
	}

	private fun inScenes(from: NodePaths.From, path: String): Shape? {
		val file = original.virtualFile
		if (isLimited || file == null || path.isEmpty()) return null
		val type = paths(original).getOrPut(from to path) { Optional.ofNullable(shared(project, NodePaths(project).find(file, from, path).map { it.type }.distinct())) }
		return type.orElse(null)?.let { Shape.Named(it) }
	}

	fun members(of: Shape): Map<String, LuaMemberInfo>? = when (of) {
		is Shape.OneOf -> of.of.mapNotNull(::members).ifEmpty { null }?.let { all -> LinkedHashMap<String, LuaMemberInfo>().also { found -> all.forEach { each -> each.forEach { (name, member) -> found.putIfAbsent(name, member) } } } }
		is Shape.Fields -> of.fields.mapValues { (name, shape) -> LuaMemberInfo(name, "", shape, false) { null } }
		is Shape.Code -> of.element.takeIf { it.kind == LuaElementTypes.TABLE_EXPR }?.children?.filterIsInstance<LuaTableFieldImpl>()?.mapNotNull { field -> field.name?.let { LuaMemberInfo(it, "", field.children.lastOrNull()?.let(::of) ?: Shape.Named("any"), false, field) { null } } }?.associateBy { it.name }
		Shape.Self -> LinkedHashMap(ownFields).also { found ->
			for ((name, member) in types.members(self)) found.putIfAbsent(name, member)
			for ((name, all) in facts.own) if (name !in found && name !in facts.functions) found[name] = LuaMemberInfo(name, script.module, own(name) ?: Shape.Named("any"), false, all.first().target) { null }
			for ((name, function) in siblings) found.putIfAbsent(name, LuaMemberInfo(name, function.file.name, Shape.Function(function.function.parameters.map { it to Shape.Named("any") }, emptyList()), true) { function.file.virtualFile?.let { file -> OpenFileDescriptor(project, file, function.function.range.startOffset) } })
		}
		is Shape.Named, is Shape.Global -> types.members(of).ifEmpty { null }
		else -> null
	}

	fun isA(type: String, shape: Shape) = types.isA(type, shape)

	fun isHidden(global: Shape.Global) = types.isHidden(global.path)

	fun isFar(expression: PsiElement): Boolean = when (expression) {
		is LuaNameExprImpl -> LuaScopeWalker.resolve(expression) is LuaParamNameDefImpl
		is LuaIndexExprImpl -> ScriptFacts.memberName(expression) == null
		else -> expression.kind == LuaElementTypes.CALL_EXPR
	}

	fun isOwn(name: String): Boolean = name in facts.fields || name in facts.functions || facts.own[name].orEmpty().any { it.isTop }

	val ownFields: Map<String, LuaMemberInfo> by lazy {
		val type = script.type?.name?.let { facts.notes.classes[it] } ?: return@lazy emptyMap()
		type.members.values.filter { it.name !in facts.functions }.associate { it.name to LuaMemberInfo(it.name, type.name, it.shape, it.isMethod, null, it::find) }
	}

	companion object {
		private const val NODE = "Node"
		private const val MOST_DEEP = 40
		private const val MOST_STEPS = 4000
		private const val MOST_USES = 12
		private val WORDS = Regex("\\W+")
		private val OPERATORS = mapOf("+" to "add", "-" to "sub", "*" to "mul", "/" to "div", "%" to "mod", "^" to "pow", "//" to "idiv")
		private val COMPARISONS = setOf("==", "~=", "<", ">", "<=", ">=")
		private val KNOWN = Key.create<CachedValue<MutableMap<PsiElement, Optional<Shape>>>>("es.nullptr.toast.lua.values")
		private val LIMITED = Key.create<CachedValue<MutableMap<PsiElement, Optional<Shape>>>>("es.nullptr.toast.lua.values.limited")
		
		private fun attached(file: PsiFile): String? = CachedValuesManager.getCachedValue(file) {
			val types = file.virtualFile?.let { ScriptNode(file.project, it, LuaScript.of(file)).types }.orEmpty()
			CachedValueProvider.Result.create(Optional.ofNullable(shared(file.project, types)), PsiModificationTracker.MODIFICATION_COUNT)
		}.orElse(null)

		private fun shared(project: Project, nodes: List<String>): String? =
			nodes.map { type -> ReflectDatabase.of(project).chain(type).map { it.name } }.reduceOrNull { all, each -> all.filter { it in each } }?.firstOrNull()?.let(NodeMembers::luaPath)

		private fun siblings(file: PsiFile): Map<String, SiblingFunction> = CachedValuesManager.getCachedValue(file) {
			val assets = AssetIndex.of(file.project)
			val own = file.virtualFile?.let { assets.byFile(it)?.uid?.let(Uid::canonical) }
			val found = LinkedHashMap<String, SiblingFunction>()
			for (uid in file.virtualFile?.let { ScriptNode(file.project, it, LuaScript.of(file)).nodes }.orEmpty().flatMap { it.scripts }.distinct()) {
				if (uid == own) continue
				val psi = assets.byUid(uid)?.file?.let(PsiManager.getInstance(file.project)::findFile) ?: continue
				for (function in LuaScript.of(psi).functions) found.putIfAbsent(function.name, SiblingFunction(psi, function))
			}
			CachedValueProvider.Result.create(found, PsiModificationTracker.MODIFICATION_COUNT)
		}

		private fun paths(file: PsiFile): MutableMap<Pair<NodePaths.From, String>, Optional<String>> = CachedValuesManager.getCachedValue(file) {
			CachedValueProvider.Result.create(ConcurrentHashMap(), PsiModificationTracker.getInstance(file.project).forLanguage(TnodeLanguage), VirtualFileManager.VFS_STRUCTURE_MODIFICATIONS)
		}

		fun of(file: PsiFile): Values {
			val key = if (ApplicationManager.getApplication().isDispatchThread) LIMITED else KNOWN
			return Values(file, CachedValuesManager.getManager(file.project).getCachedValue(file, key, {
				CachedValueProvider.Result.create<MutableMap<PsiElement, Optional<Shape>>>(ConcurrentHashMap(), PsiModificationTracker.MODIFICATION_COUNT, VirtualFileManager.getInstance(), DumbService.getInstance(file.project).modificationTracker)
			}, false))
		}
	}
}

internal class SiblingFunction(val file: PsiFile, val function: LuaFunction)
