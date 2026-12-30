package es.nullptr.toast.reflect

import com.intellij.codeInsight.completion.CompletionContributor
import com.intellij.codeInsight.completion.CompletionParameters
import com.intellij.codeInsight.completion.CompletionResultSet
import com.intellij.codeInsight.lookup.LookupElementBuilder
import es.nullptr.toast.project.ToastProject

class AttributeCompletion : CompletionContributor() {
	private class Attribute(val name: String, val args: String, val doc: String)

	override fun fillCompletionVariants(parameters: CompletionParameters, result: CompletionResultSet) {
		val file = parameters.originalFile
		if (file.virtualFile?.extension !in HEADERS || ToastProject.of(file.project).manifest == null) return
		val text = parameters.editor.document.charsSequence
		val (isType, prefix) = context(text.subSequence(maxOf(0, parameters.offset - 1000), parameters.offset)) ?: return
		val matching = result.withPrefixMatcher(prefix)
		for (each in if (isType) TYPE else FIELD) {
			val element = LookupElementBuilder.create(each.name).withTailText(if (each.args.isEmpty()) "" else "(${each.args})", true).withTypeText(each.doc)
			matching.addElement(if (each.args.isEmpty()) element else element.withInsertHandler { context, _ ->
				if (context.document.charsSequence.getOrNull(context.tailOffset) == '(') return@withInsertHandler
				val quoted = each.args.startsWith('"')
				context.document.insertString(context.tailOffset, if (quoted) "(\"\")" else "()")
				context.editor.caretModel.moveToOffset(context.tailOffset - if (quoted) 2 else 1)
			})
		}
	}

	companion object {
		private val HEADERS = setOf("hpp", "h", "hxx", "hh")

		fun context(before: CharSequence): Pair<Boolean, String>? {
			val open = before.lastIndexOf("[[")
			if (open < 0) return null
			val inside = before.subSequence(open + 2, before.length).toString()
			var depth = 0
			var quoted = false
			for ((i, c) in inside.withIndex()) when {
				c == '"' && inside.getOrNull(i - 1) != '\\' -> quoted = !quoted
				quoted -> Unit
				c == '(' -> depth++
				c == ')' -> depth--
				c == ']' && depth == 0 -> return null
			}
			if (quoted || depth != 0) return null
			val marker = inside.substringBefore(',').trim()
			val isType = marker == "ToastNode"
			if (!isType && marker != "Reflect" || !inside.contains(',')) return null
			return isType to inside.substringAfterLast(',').trim()
		}

		private val TYPE = listOf(
			Attribute("Icon", "\"name\"", "Icon in the hierarchy"),
			Attribute("Color", "\"name\"", "Tint of the icon"),
			Attribute("Hidden", "", "Can't be picked in Add Node"),
			Attribute("Game", "", "One of the game's own types"),
			Attribute("Interface", "", "Only its subclasses can be created"),
		)
		private val FIELD = listOf(
			Attribute("Name", "\"Label\"", "Label in the inspector"),
			Attribute("Group", "\"G\"", "Collapsible section"),
			Attribute("Subgroup", "\"S\"", "Section inside of a group"),
			Attribute("Unit", "\"m\"", "Unit after the value"),
			Attribute("Range", "min, max", "Limits in the inspector"),
			Attribute("Slider", "min, max", "Limits, with a slider"),
			Attribute("Color", "", "Color picker for a vec3 or vec4"),
			Attribute("Enum", "\"A\", \"B\"", "Dropdown for a number"),
			Attribute("Options", "", "Dropdown for a string"),
			Attribute("ReadOnly", "", "Can't be edited and isn't saved"),
			Attribute("InspectorNoModify", "", "Can't be edited, but is saved"),
			Attribute("NoSerialize", "", "Never saved"),
			Attribute("Hidden", "", "Not in the inspector, but saved"),
			Attribute("Layers", "\"partner\"", "Physics layers"),
			Attribute("LayersExcluded", "", "Physics layers it ignores"),
		)
	}
}
