package es.nullptr.toast.tnode

import com.intellij.ide.structureView.StructureViewModel
import com.intellij.ide.structureView.StructureViewModelBase
import com.intellij.ide.structureView.StructureViewTreeElement
import com.intellij.ide.structureView.TreeBasedStructureViewBuilder
import com.intellij.ide.util.treeView.smartTree.TreeElement
import com.intellij.lang.PsiStructureViewFactory
import com.intellij.lang.cacheBuilder.WordsScanner
import com.intellij.lang.findUsages.FindUsagesProvider
import com.intellij.navigation.ItemPresentation
import com.intellij.openapi.editor.DefaultLanguageHighlighterColors
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.fileTypes.SyntaxHighlighter
import com.intellij.openapi.fileTypes.SyntaxHighlighterBase
import com.intellij.openapi.fileTypes.SyntaxHighlighterFactory
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.TokenType
import com.intellij.psi.tree.IElementType

class TnodeHighlighterFactory : SyntaxHighlighterFactory() {
	override fun getSyntaxHighlighter(project: Project?, file: VirtualFile?): SyntaxHighlighter = object : SyntaxHighlighterBase() {
		override fun getHighlightingLexer() = TnodeLexer()
		override fun getTokenHighlights(type: IElementType): Array<TextAttributesKey> = pack(COLORS[type])
	}

	private companion object {
		val COLORS = mapOf(
			TnodeTokens.NODE_NAME to DefaultLanguageHighlighterColors.CLASS_NAME,
			TnodeTokens.TYPE_KEY to DefaultLanguageHighlighterColors.KEYWORD,
			TnodeTokens.TYPE_NAME to DefaultLanguageHighlighterColors.CLASS_REFERENCE,
			TnodeTokens.KEYWORD to DefaultLanguageHighlighterColors.KEYWORD,
			TnodeTokens.FIELD_NAME to DefaultLanguageHighlighterColors.INSTANCE_FIELD,
			TnodeTokens.FIELD_TYPE to DefaultLanguageHighlighterColors.METADATA,
			TnodeTokens.GROUP_NAME to DefaultLanguageHighlighterColors.LABEL,
			TnodeTokens.LUA_PATH to DefaultLanguageHighlighterColors.INSTANCE_FIELD,
			TnodeTokens.UID to DefaultLanguageHighlighterColors.CONSTANT,
			TnodeTokens.OCCURRENCE to DefaultLanguageHighlighterColors.NUMBER,
			TnodeTokens.NUMBER to DefaultLanguageHighlighterColors.NUMBER,
			TnodeTokens.BOOLEAN to DefaultLanguageHighlighterColors.KEYWORD,
			TnodeTokens.STRING to DefaultLanguageHighlighterColors.STRING,
			TnodeTokens.TEXT to DefaultLanguageHighlighterColors.STRING,
			TokenType.BAD_CHARACTER to com.intellij.openapi.editor.HighlighterColors.BAD_CHARACTER,
		)
	}
}

class TnodeStructure : PsiStructureViewFactory {
	override fun getStructureViewBuilder(file: PsiFile) = object : TreeBasedStructureViewBuilder() {
		override fun createStructureViewModel(editor: Editor?): StructureViewModel = StructureViewModelBase(file, editor, Root(file as TnodeFile)).withSuitableClasses(TnodeNode::class.java)
	}

	private class Root(private val file: TnodeFile) : StructureViewTreeElement, ItemPresentation {
		override fun getValue() = file
		override fun getPresentation() = this
		override fun getPresentableText() = file.name
		override fun getIcon(unused: Boolean) = file.fileType.icon
		override fun getChildren(): Array<TreeElement> {
			val nodes = file.nodes
			val known = nodes.mapNotNull { it.uid }.toSet()
			val children = nodes.groupBy { it.parentUid }
			return nodes.filter { it.parentUid !in known }.map { Item(it, children, emptySet()) }.toTypedArray()
		}
	}

	private class Item(private val element: TnodeNode, private val nodes: Map<String?, List<TnodeNode>>, private val above: Set<String>) : StructureViewTreeElement {
		override fun getValue() = element
		override fun getPresentation() = element.presentation
		override fun navigate(focus: Boolean) = element.navigate(focus)
		override fun canNavigate() = element.canNavigate()
		override fun canNavigateToSource() = element.canNavigateToSource()

		override fun getChildren(): Array<TreeElement> {
			val uid = element.uid?.takeIf { it !in above } ?: return emptyArray()
			return nodes[uid].orEmpty().map { Item(it, nodes, above + uid) }.toTypedArray()
		}
	}
}

class TnodeFindUsages : FindUsagesProvider {
	override fun getWordsScanner(): WordsScanner? = null
	override fun canFindUsagesFor(element: PsiElement) = element is TnodeNode && element.uid != null
	override fun getHelpId(element: PsiElement): String? = null
	override fun getType(element: PsiElement) = "node"
	override fun getDescriptiveName(element: PsiElement) = (element as? TnodeNode)?.name.orEmpty()
	override fun getNodeText(element: PsiElement, full: Boolean) = getDescriptiveName(element)
}
