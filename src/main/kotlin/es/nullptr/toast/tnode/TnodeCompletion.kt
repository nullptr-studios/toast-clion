package es.nullptr.toast.tnode

import com.intellij.codeInsight.completion.CompletionContributor
import com.intellij.codeInsight.completion.CompletionParameters
import com.intellij.codeInsight.completion.CompletionResultSet
import com.intellij.codeInsight.completion.InsertHandler
import com.intellij.codeInsight.lookup.LookupElement
import com.intellij.codeInsight.lookup.LookupElementBuilder
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.psi.PsiElement
import com.intellij.psi.util.PsiTreeUtil
import es.nullptr.toast.assets.Asset
import es.nullptr.toast.assets.AssetIndex
import es.nullptr.toast.reflect.ReflectDatabase
import es.nullptr.toast.reflect.ReflectedField

class TnodeCompletion : CompletionContributor() {
	override fun fillCompletionVariants(parameters: CompletionParameters, result: CompletionResultSet) {
		val file = parameters.originalFile as? TnodeFile ?: return
		val before = parameters.editor.document.charsSequence.subSequence(0, parameters.offset).toString().substringAfterLast('\n').trimStart()
		val line = Line(file, file.findElementAt(maxOf(parameters.offset - 1, 0)), parameters.offset)

		TYPE.matchEntire(before)?.let { return types(file, result.withPrefixMatcher(it.groupValues[1])) }
		LUA.matchEntire(before)?.let { return variables(line, result.withPrefixMatcher(it.groupValues[1])) }
		VALUE.matchEntire(before)?.let { return values(line, it.groupValues[1], it.groupValues[2], result.withPrefixMatcher(it.groupValues[3].substringAfterLast(' '))) }
		NAME.matchEntire(before)?.let { return fields(line, result.withPrefixMatcher(it.groupValues[1])) }
	}

	private class Line(val file: TnodeFile, at: PsiElement?, offset: Int) {
		val node: TnodeNode? = PsiTreeUtil.getParentOfType(at, TnodeNode::class.java, false) ?: file.nodes.lastOrNull { it.textRange.startOffset < offset }
		private val group = PsiTreeUtil.getParentOfType(at, TnodeGroup::class.java, false)
		val reflect = ReflectDatabase.of(file.project)
		val chain get() = node?.let { reflect.chain(it.typeName) }.orEmpty()

		fun fields(): List<ReflectedField> {
			val outer = PsiTreeUtil.getParentOfType(group, TnodeGroup::class.java)
			return chain.flatMap { type ->
				when {
					group == null -> type.rootFields
					outer == null -> type.groups.filter { it.name == group.name }.flatMap { it.fields }
					else -> type.groups.filter { it.name == outer.name }.flatMap { it.subgroups }.filter { it.name == group.name }.flatMap { it.fields }
				}
			}
		}
	}

	private fun types(file: TnodeFile, result: CompletionResultSet) {
		for (type in ReflectDatabase.of(file.project).types.values) {
			if (!type.isInterface) result.addElement(LookupElementBuilder.create(type.name).withTypeText(type.parent).withLookupString(type.name.substringAfterLast("::")))
		}
	}

	private fun fields(line: Line, result: CompletionResultSet) {
		val present = line.node?.allFields.orEmpty().map { it.name }.toSet()
		for (field in line.fields().distinctBy { it.name }) {
			if (field.name in present || NOT_SAVED.any { it in field.attributes }) continue
			result.addElement(LookupElementBuilder.create(field.name).withTailText(" @${field.fileType}", true).withTypeText(field.default).withInsertHandler(append(" @${field.fileType} = ")))
		}
	}

	private fun values(line: Line, name: String, type: String, result: CompletionResultSet) {
		if (type.removePrefix("array_") == "bool") {
			for (each in listOf("true", "false")) result.addElement(LookupElementBuilder.create(each))
			return
		}
		if (type.removePrefix("array_") != "uid" || name == "m_uid") return
		if (name == "m_parent") return nodes(line, null, result)
		val field = line.chain.firstNotNullOfOrNull { each -> each.fields.firstOrNull { it.name == name } }
		val assets = AssetIndex.of(line.file.project)
		val nodeType = field?.nodeType
		val assetType = field?.assetType?.let(line.reflect::assetType) ?: KNOWN[name]
		when {
			nodeType != null -> nodes(line, nodeType, result)
			assetType != null -> assets.ofType(assetType).forEach { result.addElement(asset(it)) }
			else -> {
				assets.all.forEach { result.addElement(asset(it)) }
				nodes(line, null, result)
			}
		}
	}

	private fun asset(asset: Asset): LookupElement =
		LookupElementBuilder.create(asset, asset.uri).withLookupString(asset.name).withTypeText(asset.uid).withInsertHandler(replace(asset.uid))

	private fun nodes(line: Line, type: String?, result: CompletionResultSet) {
		for (node in line.file.nodes) {
			val uid = node.uid ?: continue
			if (node == line.node || type != null && !line.reflect.isA(node.typeName, type)) continue
			val written = node.fields.first { it.name == "m_uid" }.uids.first().text
			result.addElement(LookupElementBuilder.create(uid, node.name).withTailText(" ${node.typeName}", true).withTypeText(written).withIcon(node.getIcon(0)).withInsertHandler(replace(written)))
		}
	}

	private fun variables(line: Line, result: CompletionResultSet) {
		val node = line.node ?: return
		val present = PsiTreeUtil.getChildrenOfTypeAsList(node, TnodeLuaVar::class.java).map { it.path }.toSet()
		val assets = AssetIndex.of(line.file.project)
		node.scripts.forEachIndexed { i, uid ->
			val script = assets.byUid(uid) ?: return@forEachIndexed
			for (name in variablesOf(VfsUtilCore.loadText(script.file))) {
				if ("$i:$name" !in present) result.addElement(LookupElementBuilder.create("$i:$name").withLookupString(name).withTypeText(script.name).withInsertHandler(append(" = ")))
			}
		}
	}

	private fun append(text: String) = InsertHandler<LookupElement> { context, _ ->
		context.document.insertString(context.tailOffset, text)
		context.editor.caretModel.moveToOffset(context.tailOffset)
	}

	private fun replace(text: String) = InsertHandler<LookupElement> { context, _ -> context.document.replaceString(context.startOffset, context.tailOffset, text) }

	companion object {
		private val TYPE = Regex("\\[\\S*\\s+type\\s*=\\s*([^\\s\\]]*)")
		private val LUA = Regex("~lua\\s+(\\S*)")
		private val VALUE = Regex("(?:~override\\s+\\S+\\s+)?(\\w+)\\s+@(\\w+)\\s*=\\s*(.*)")
		private val NAME = Regex("(?:~override\\s+\\S+\\s+)?(\\w*)")
		private val KNOWN = mapOf("m_scripts" to "script", "m_source_prefab" to "node")
		private val NOT_SAVED = listOf("NoSerialize", "ReadOnly")
		private val VARIABLE = Regex("^(\\w+)\\.(\\w+)\\s*=(?!=)(?!\\s*function\\b)", RegexOption.MULTILINE)
		private val MODULE = Regex("^return\\s+(\\w+)", RegexOption.MULTILINE)

		fun variablesOf(script: String): List<String> {
			val module = MODULE.findAll(script).lastOrNull()?.groupValues?.get(1) ?: return emptyList()
			return VARIABLE.findAll(script).filter { it.groupValues[1] == module && !it.groupValues[2].startsWith("_") }.map { it.groupValues[2] }.distinct().toList()
		}
	}
}
