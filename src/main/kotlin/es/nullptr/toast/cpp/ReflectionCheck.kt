package es.nullptr.toast.cpp

import com.intellij.codeInsight.intention.FileModifier
import com.intellij.codeInsight.intention.IntentionAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.util.text.StringUtil
import com.intellij.psi.PsiFile
import es.nullptr.toast.checks.Check
import es.nullptr.toast.checks.CheckedFile
import es.nullptr.toast.checks.Problem
import es.nullptr.toast.checks.Severity

internal class TextFix(private val name: String, private val before: CharSequence, private val edits: List<Edit>) : IntentionAction {
	override fun getText() = name
	override fun getFamilyName() = "Fix what the reflection generator doesn't like"
	override fun isAvailable(project: Project, editor: Editor?, file: PsiFile?) = editor != null && StringUtil.equals(editor.document.immutableCharSequence, before)
	override fun startInWriteAction() = true
	override fun getFileModifierForPreview(target: PsiFile): FileModifier = this
	override fun invoke(project: Project, editor: Editor?, file: PsiFile?) {
		if (editor == null || !StringUtil.equals(editor.document.immutableCharSequence, before)) return
		for (edit in edits.withIndex().sortedWith(compareBy({ it.value.range.startOffset }, { it.index })).asReversed()) editor.document.replaceString(edit.value.range.startOffset, edit.value.range.endOffset, edit.value.text)
	}
}

class ReflectionCheck : Check {
	override fun appliesTo(extension: String) = extension in NodeClasses.HEADERS || extension in NodeClasses.SOURCES

	override fun check(file: CheckedFile): List<Problem> {
		if ("ToastNode" !in file.text || !NodeClasses.isOwn(file.project, file.file)) return emptyList()
		return Rules(CppFile.parse(file.text), file.extension, NodeClasses.macro(file.project)).check()
	}

	internal class Rules(private val file: CppFile, private val extension: String, private val macro: String?) {
		private val found = ArrayList<Problem>()

		private fun report(range: TextRange, message: String, severity: Severity = Severity.WARNING, vararg fixes: TextFix?) {
			found += Problem(range, message, severity, fixes.filterNotNull())
		}

		private fun fix(name: String, vararg edits: Edit) = TextFix(name, file.text, edits.toList())

		fun check(): List<Problem> {
			for (type in file.types) {
				val marker = type.attributes.firstOrNull { it.name == "ToastNode" } ?: continue
				if (extension != "hpp") {
					report(marker.range, "The reflection generator only reads .hpp files, so ${type.name} doesn't become a node type here")
					continue
				}
				type(type)
				if (type.keyword != "class") continue
				for (field in type.fields) field(type, field)
				methods(type)
			}
			return found
		}

		private fun type(type: CppType) {
			if (type.keyword == "struct") {
				val base = type.bases.firstOrNull()?.takeIf { it.range.startOffset > 0 && !Regex("\\b(?:public|protected|private)\\s+$").containsMatchIn(file.code.subSequence(0, it.range.startOffset).takeLast(20)) }
				report(type.keywordRange, "The reflection generator ignores a struct with ToastNode. It has to be a class", Severity.WARNING, fix("Make it a class", *listOfNotNull(
					Edit(type.keywordRange, "class"), base?.let { Edit(it.range.startOffset, "public ") }, Edit(type.body.startOffset + 1, "\n${CppEdits.indentAt(file.text, type.range.startOffset)}public:").takeIf { type.members.isNotEmpty() && type.labels.none { it.second < type.members.first().range.startOffset } }).toTypedArray()))
				return
			}
			val outer = type.namespace?.parent
			if (type.namespace != null && type.namespace.name.isNotEmpty() && outer != null && outer.name.isNotEmpty()) {
				val inner = type.namespace
				val keyword = Regex("namespace\\s+$").find(file.text.subSequence(0, inner.nameRange.startOffset))?.range?.first
				val isAlone = keyword != null && outer.parent == null && file.text.subSequence(outer.body.startOffset + 1, keyword).isBlank() && file.text.subSequence(inner.body.endOffset, outer.body.endOffset - 1).isBlank()
				report(inner.nameRange, "The reflection generator only reads the innermost namespace, so ${type.name} comes out as ${inner.name}::${type.name} and the generated code can't find it. Write namespace ${inner.fullName}", Severity.WARNING,
					if (isAlone) fix("Write namespace ${inner.fullName}", Edit(TextRange(outer.nameRange.startOffset, inner.nameRange.endOffset), inner.fullName), Edit(TextRange(inner.body.endOffset, outer.body.endOffset), "")) else null)
			}
			val name = generatorName(type)
			if (name != "toast::Node") {
				if (type.bases.isEmpty()) report(type.nameRange, "A node class has to derive from toast::Node or another node type")
				else if (type.bases.all { '<' in it.name }) report(type.bases.first().range, "The reflection generator doesn't recognize a templated base, so ${type.name} ends up with no parent")
			}
			if (macro != null && type.macro != macro) {
				if (type.macro == null) report(type.nameRange, "${type.name} needs $macro between class and its name, because the generated code is in another translation unit", Severity.WARNING, fix("Add $macro", Edit(type.nameRange.startOffset, "$macro ")))
				else report(type.macroRange!!, "The export macro of this project is $macro, after the namespace in its .toast file", Severity.WARNING, fix("Change to $macro", Edit(type.macroRange, macro)))
			}
			repeated(type.attributes)
			for (attribute in type.attributes) misspelt(attribute, TYPE)
		}

		private fun generatorName(type: CppType) = listOfNotNull(type.namespace?.name?.ifEmpty { null }, type.name).joinToString("::")

		private fun repeated(attributes: List<CppAttribute>) {
			for (same in attributes.groupBy { it.name }.values) if (same.size > 1) report(same.last().range, "${same.first().name} is there twice. The reflection generator reads the first one in some places and the last one in others")
		}

		private fun misspelt(attribute: CppAttribute, known: Set<String>) {
			val right = if (attribute.name == "Units") "Unit" else known.firstOrNull { it.equals(attribute.name, true) && it != attribute.name } ?: return
			report(TextRange.from(attribute.range.startOffset, attribute.name.length), "Nothing reads ${attribute.name}. The attribute is $right", Severity.WARNING, fix("Change to $right", Edit(TextRange.from(attribute.range.startOffset, attribute.name.length), right)))
		}

		private fun remove(member: CppMember, attribute: CppAttribute): TextFix {
			val list = member.lists.first { it.contains(attribute.range) }
			val all = member.attributes.filter { list.contains(it.range) }
			val at = all.indexOf(attribute)
			val range = when {
				all.size == 1 -> list
				at > 0 -> TextRange(all[at - 1].range.endOffset, attribute.range.endOffset)
				else -> TextRange(attribute.range.startOffset, all[1].range.startOffset)
			}
			return fix("Remove ${attribute.name}", Edit(range, ""))
		}

		private fun field(type: CppType, field: CppField) {
			if ("Signal<" in field.type) return
			if (!field.has("Reflect")) {
				val first = field.attributes.firstOrNull { it.name in FIELD } ?: return
				report(first.range, "${first.name} does nothing without Reflect", Severity.WARNING, fix("Add Reflect", Edit(field.lists.first { it.contains(first.range) }.startOffset + 2, "Reflect, ")))
				return
			}
			val name = generatorName(type)
			if (name != "toast::Node" && field.name in RESERVED) report(field.nameRange, "$name: reflected field '${field.name}' uses a reserved engine member name (only toast::Node may)", Severity.ERROR)
			if (field.indirection.isNotEmpty()) {
				val what = when (field.indirection.last()) {
					'*' -> "a pointer" + if (field.indirection == "*") ". Use toast::Box<T> to refer to a node" else ""
					'&' -> "a reference"
					else -> "a C array. Use std::vector<T>"
				}
				return report(field.nameRange, "The reflection generator skips ${field.name}, because it's $what")
			}
			if (field.isStatic) return report(field.nameRange, "A static member can't be reflected: the generated code needs one that belongs to a node")
			if (field.isConst) return report(field.nameRange, "A const member can't be reflected: the generated code has to set it. Use ReadOnly to keep it from being edited")
			if (FieldKind.isUnsupported(field.type, file.aliases)) {
				return report(field.typeRange, "The reflection generator doesn't know ${field.type} and takes it for an integer. Its widget in the inspector will be wrong")
			}
			attributes(field)
		}

		private fun attributes(field: CppField) {
			repeated(field.attributes)
			val kind = FieldKind.of(field.type)
			val isArray = FieldKind.isArray(field.type)
			fun useless(attribute: CppAttribute, why: String) = report(attribute.range, why, Severity.WARNING, remove(field, attribute))
			for (attribute in field.attributes) {
				misspelt(attribute, FIELD)
				val arguments = attribute.arguments
				when (attribute.name) {
					"Group", "Subgroup" -> {
						val group = arguments.firstOrNull()
						if (group == null) useless(attribute, "${attribute.name} needs a name")
						else if (attribute.name == "Group" && group.startsWith('~')) report(attribute.range, "${generatorName(file.types.first { field in it.members })}: group name '$group' may not start with '~' (reserved)", Severity.ERROR)
						else if (attribute.name == "Subgroup" && !field.has("Group")) useless(attribute, "Subgroup is ignored without a Group")
						else if (group.isNotEmpty() && (group.any { !(it.isLetterOrDigit() || it == ' ' || it == '_') } || attribute.name == "Group" && group[0].isDigit()))
							report(attribute.range, "The name becomes part of the generated C++, so '$group' breaks the build. Use letters, digits and spaces" + if (group[0].isDigit()) ", and start with a letter" else "", Severity.ERROR)
					}
					"Color" -> if (kind != FieldKind.VEC3 && kind != FieldKind.VEC4) useless(attribute, "Color needs a vec3 or a vec4, and ${field.name} is ${kind.word}")
					"Range", "Slider" -> when {
						!kind.isNumber && (attribute.name == "Slider" || kind in setOf(FieldKind.BOOL, FieldKind.STRING, FieldKind.UID)) -> useless(attribute, "${attribute.name} needs a number, and ${field.name} is ${kind.word}")
						attribute.name == "Range" && (field.attribute("Slider")?.arguments?.size ?: 0) >= 2 -> useless(attribute, "Range isn't read next to Slider, which has limits of its own")
						arguments.size < 2 -> report(attribute.range, "${attribute.name} needs a minimum and a maximum")
						else -> arguments.take(2).firstOrNull { !NUMBER.matches(it) }?.let { report(attribute.range, "The editor can't use '$it'. Nothing evaluates the arguments, so they have to be plain numbers") }
					}
					"Enum" -> when {
						kind != FieldKind.INT -> useless(attribute, "Enum needs an integer or an enum, and ${field.name} is ${kind.word}")
						isArray -> useless(attribute, "Enum does nothing on a std::vector: the list shows plain numbers")
						else -> enumProblem(arguments)?.let { report(attribute.range, "$it, so there's no dropdown") }
					}
					"Options" -> if (kind != FieldKind.STRING || isArray) useless(attribute, "Options needs a std::string" + if (isArray) ", not a list" else ", and ${field.name} is ${kind.word}")
					"Layers", "LayersExcluded" -> if (kind != FieldKind.INT || isArray) useless(attribute, "${attribute.name} needs an integer" + if (isArray) ", not a list" else ", and ${field.name} is ${kind.word}")
					"InspectorNoModify" -> if (field.has("ReadOnly")) useless(attribute, "ReadOnly already keeps ${field.name} from being edited. InspectorNoModify alone would still save it")
					"NoSerialize" -> if (field.has("ReadOnly")) useless(attribute, "ReadOnly already keeps ${field.name} from being saved")
					"Button", "EditorAction" -> useless(attribute, "${attribute.name} only works on a method")
				}
			}
		}

		private fun methods(type: CppType) {
			val reflected = HashSet<String>()
			for (method in type.methods) {
				if (method.name in TickScanner.LIFECYCLE) {
					if (method.parameters.any { it.default == null } && type.methods.none { it.name == method.name && it.parameters.isEmpty() })
						report(method.nameRange, "The engine calls ${method.name}() with no arguments, so the generated code won't compile." + if ("ick" in method.name) " Read Time::delta() for the time since the last frame" else "", Severity.ERROR)
				}
				if (!method.has("Reflect")) {
					val first = method.attributes.firstOrNull { it.name == "Button" || it.name == "EditorAction" } ?: continue
					report(first.range, "${first.name} does nothing without Reflect", Severity.WARNING, fix("Add Reflect", Edit(method.lists.first { it.contains(first.range) }.startOffset + 2, "Reflect, ")))
					continue
				}
				repeated(method.attributes)
				if (!reflected.add(method.name)) report(method.nameRange, "The reflection generator only reads the first ${method.name}(). Give reflected methods different names")
				if (method.isStatic) report(method.nameRange, "A static method can't be reflected: the generated code needs one that belongs to a node")
				for (attribute in method.attributes) misspelt(attribute, METHOD)
				val button = method.attribute("Button")
				if (button != null && (method.returnType != "void" || method.parameters.isNotEmpty())) report(button.range, "The editor only makes a button for a void method without parameters", Severity.WARNING, remove(method, button))
				if (button == null) method.attribute("EditorAction")?.let { report(it.range, "EditorAction does nothing without a Button") }
			}
		}
	}

	companion object {
		internal fun enumProblem(entries: List<String>): String? {
			if (entries.isEmpty()) return "Enum has no entries"
			val written = entries.count { '=' in it }
			if (written != 0 && written != entries.size) return "Enum has entries with a value and without one"
			val labels = entries.map { it.substringBeforeLast('=').trim() }
			val values = if (written == 0) entries.indices.toList() else entries.map { it.substringAfterLast('=').trim().toIntOrNull() ?: return "'$it' has no whole number after the =" }
			return when {
				labels.any { it.isEmpty() } -> "An entry has no name"
				labels.toSet().size != labels.size -> "Two entries have the same name"
				values.toSet().size != values.size -> "Two entries have the same value"
				else -> null
			}
		}

		internal val RESERVED = setOf("m_uid", "m_name", "m_local_enabled", "m_parent", "m_source_prefab")
		private val TYPE = setOf("ToastNode", "Icon", "Color", "Hidden", "Game", "Interface")
		private val FIELD = setOf("Reflect", "Name", "Group", "Subgroup", "Unit", "Range", "Slider", "Color", "Enum", "Options", "ReadOnly", "InspectorNoModify", "NoSerialize", "Hidden", "Layers", "LayersExcluded")
		private val METHOD = setOf("Reflect", "Button", "EditorAction")

		private val NUMBER = Regex("[+-]?(?:\\d+\\.?\\d*|\\.\\d+)(?:[eE][+-]?\\d+)?")
	}
}
