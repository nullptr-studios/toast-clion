package es.nullptr.toast.tnode

import com.intellij.extapi.psi.ASTWrapperPsiElement
import com.intellij.extapi.psi.PsiFileBase
import com.intellij.lang.ASTNode
import com.intellij.lang.Language
import com.intellij.lang.ParserDefinition
import com.intellij.lang.PsiBuilder
import com.intellij.lang.PsiParser
import com.intellij.navigation.ItemPresentation
import com.intellij.openapi.fileTypes.LanguageFileType
import com.intellij.openapi.project.Project
import com.intellij.psi.FileViewProvider
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiNameIdentifierOwner
import com.intellij.psi.PsiReference
import com.intellij.psi.TokenType
import com.intellij.psi.tree.IElementType
import com.intellij.psi.tree.IFileElementType
import com.intellij.psi.tree.TokenSet
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.PsiTreeUtil
import es.nullptr.toast.ToastIcons
import es.nullptr.toast.uid.UidReference
import es.nullptr.toast.view.NodeIcons

object TnodeLanguage : Language("Tnode")

object TnodeFileType : LanguageFileType(TnodeLanguage) {
	override fun getName() = "Tnode"
	override fun getDescription() = "Toast Engine nodes"
	override fun getDefaultExtension() = "tnode"
	override fun getIcon() = ToastIcons.Tnode
}

class TnodeToken(name: String) : IElementType(name, TnodeLanguage)

object TnodeTokens {
	val NEWLINE = TnodeToken("NEWLINE")

	val CONTINUATION = TnodeToken("CONTINUATION")
	val OPEN = TnodeToken("[")
	val CLOSE = TnodeToken("]")
	val EQUALS = TnodeToken("=")
	val NODE_NAME = TnodeToken("NODE_NAME")
	val TYPE_KEY = TnodeToken("TYPE_KEY")
	val TYPE_NAME = TnodeToken("TYPE_NAME")
	val KEYWORD = TnodeToken("KEYWORD")
	val FIELD_NAME = TnodeToken("FIELD_NAME")
	val FIELD_TYPE = TnodeToken("FIELD_TYPE")
	val GROUP_NAME = TnodeToken("GROUP_NAME")
	val LUA_PATH = TnodeToken("LUA_PATH")
	val UID = TnodeToken("UID")
	val OCCURRENCE = TnodeToken("OCCURRENCE")
	val NUMBER = TnodeToken("NUMBER")
	val BOOLEAN = TnodeToken("BOOLEAN")
	val STRING = TnodeToken("STRING")
	val TEXT = TnodeToken("TEXT")
}

object TnodeElements {
	val FILE = IFileElementType(TnodeLanguage)
	val NODE = TnodeToken("NODE")
	val HEADER = TnodeToken("HEADER")
	val FIELD = TnodeToken("FIELD")
	val SIGNAL = TnodeToken("SIGNAL")
	val LUA_VAR = TnodeToken("LUA_VAR")
	val OVERRIDE = TnodeToken("OVERRIDE")
	val GROUP = TnodeToken("GROUP")
	val SUBGROUP = TnodeToken("SUBGROUP")
	val UID_REF = TnodeToken("UID_REF")
}

class TnodeParserDefinition : ParserDefinition {
	override fun createLexer(project: Project?) = TnodeLexer()
	override fun createParser(project: Project?): PsiParser = TnodeParser()
	override fun getFileNodeType() = TnodeElements.FILE
	override fun getCommentTokens(): TokenSet = TokenSet.EMPTY
	override fun getStringLiteralElements(): TokenSet = TokenSet.create(TnodeTokens.STRING)
	override fun getWhitespaceTokens(): TokenSet = TokenSet.create(TokenType.WHITE_SPACE, TnodeTokens.CONTINUATION)
	override fun createFile(provider: FileViewProvider) = TnodeFile(provider)
	override fun createElement(node: ASTNode): PsiElement = when (node.elementType) {
		TnodeElements.NODE -> TnodeNode(node)
		TnodeElements.FIELD -> TnodeField(node)
		TnodeElements.GROUP, TnodeElements.SUBGROUP -> TnodeGroup(node)
		TnodeElements.LUA_VAR -> TnodeLuaVar(node)
		TnodeElements.UID_REF -> TnodeUid(node)
		else -> ASTWrapperPsiElement(node)
	}
}

class TnodeParser : PsiParser {
	override fun parse(root: IElementType, builder: PsiBuilder): ASTNode {
		val file = builder.mark()
		while (!builder.eof()) {
			if (builder.tokenType == TnodeTokens.OPEN) node(builder) else line(builder)
		}
		file.done(root)
		return builder.treeBuilt
	}

	private fun atText(builder: PsiBuilder, start: String) = builder.tokenType == TnodeTokens.GROUP_NAME && builder.tokenText!!.startsWith(start)

	private fun node(builder: PsiBuilder) {
		val node = builder.mark()
		val header = builder.mark()
		builder.advanceLexer()
		expect(builder, TnodeTokens.NODE_NAME, "Name expected")
		expect(builder, TnodeTokens.TYPE_KEY, "type= expected") && expect(builder, TnodeTokens.EQUALS, "= expected") && expect(builder, TnodeTokens.TYPE_NAME, "Type expected")
		expect(builder, TnodeTokens.CLOSE, "] expected")
		header.done(TnodeElements.HEADER)
		endLine(builder)
		while (!builder.eof() && builder.tokenType != TnodeTokens.OPEN) {
			if (atText(builder, ".") && !atText(builder, "..")) group(builder) else line(builder)
		}
		node.done(TnodeElements.NODE)
	}

	private fun group(builder: PsiBuilder) {
		val group = builder.mark()
		builder.advanceLexer()
		endLine(builder)
		while (!builder.eof() && builder.tokenType != TnodeTokens.OPEN && (!atText(builder, ".") || atText(builder, ".."))) {
			if (!atText(builder, "..")) {
				line(builder)
				continue
			}
			val subgroup = builder.mark()
			builder.advanceLexer()
			endLine(builder)
			while (!builder.eof() && builder.tokenType != TnodeTokens.OPEN && !atText(builder, ".")) line(builder)
			subgroup.done(TnodeElements.SUBGROUP)
		}
		group.done(TnodeElements.GROUP)
	}

	private fun line(builder: PsiBuilder) {
		if (builder.tokenType == TnodeTokens.NEWLINE) {
			builder.advanceLexer()
			return
		}
		val line = builder.mark()
		if (builder.tokenType == TnodeTokens.KEYWORD && builder.tokenText == "~lua") {
			builder.advanceLexer()
			expect(builder, TnodeTokens.LUA_PATH, "script:variable expected") && expect(builder, TnodeTokens.EQUALS, "= expected") && value(builder)
			line.done(TnodeElements.LUA_VAR)
		} else if (builder.tokenType == TnodeTokens.KEYWORD && builder.tokenText == "~override") {
			builder.advanceLexer()
			if (uid(builder)) {
				if (builder.tokenType == TnodeTokens.OCCURRENCE) builder.advanceLexer()
				field(builder, builder.mark())
			} else builder.error("Uid expected")
			line.done(TnodeElements.OVERRIDE)
		} else field(builder, line)
		endLine(builder)
	}

	private fun field(builder: PsiBuilder, field: PsiBuilder.Marker) {
		var signal = false
		if (builder.tokenType == TnodeTokens.FIELD_NAME || builder.tokenType == TnodeTokens.KEYWORD) {
			builder.advanceLexer()
			signal = builder.tokenText == "@signal"
			expect(builder, TnodeTokens.FIELD_TYPE, "@type expected") && expect(builder, TnodeTokens.EQUALS, "= expected") && value(builder)
		} else builder.error("Field expected")
		field.done(if (signal) TnodeElements.SIGNAL else TnodeElements.FIELD)
	}

	private fun value(builder: PsiBuilder): Boolean {
		while (!builder.eof() && builder.tokenType != TnodeTokens.NEWLINE) if (!uid(builder)) builder.advanceLexer()
		return true
	}

	private fun uid(builder: PsiBuilder): Boolean {
		if (builder.tokenType != TnodeTokens.UID) return false
		val uid = builder.mark()
		builder.advanceLexer()
		uid.done(TnodeElements.UID_REF)
		return true
	}

	private fun expect(builder: PsiBuilder, type: IElementType, message: String): Boolean {
		if (builder.tokenType == type) {
			builder.advanceLexer()
			return true
		}
		builder.error(message)
		return false
	}

	private fun endLine(builder: PsiBuilder) {
		if (!builder.eof() && builder.tokenType != TnodeTokens.NEWLINE) {
			val rest = builder.mark()
			while (!builder.eof() && builder.tokenType != TnodeTokens.NEWLINE) builder.advanceLexer()
			rest.error("Nothing else expected in this line")
		}
		if (!builder.eof()) builder.advanceLexer()
	}
}

class TnodeFile(provider: FileViewProvider) : PsiFileBase(provider, TnodeLanguage) {
	override fun getFileType() = TnodeFileType

	val nodes: List<TnodeNode> get() = PsiTreeUtil.getChildrenOfTypeAsList(this, TnodeNode::class.java)

	fun nodesWith(uid: String): List<TnodeNode> = byUid[es.nullptr.toast.assets.Uid.canonical(uid)].orEmpty()

	private val byUid: Map<String?, List<TnodeNode>>
		get() = CachedValuesManager.getCachedValue(this) { CachedValueProvider.Result.create(nodes.groupBy { it.uid }, this) }
}

private fun PsiElement.token(type: IElementType): PsiElement? = node.findChildByType(type)?.psi

class TnodeNode(node: ASTNode) : ASTWrapperPsiElement(node), PsiNameIdentifierOwner {
	private val header get() = node.findChildByType(TnodeElements.HEADER)!!.psi

	override fun getName(): String = nameIdentifier?.text.orEmpty().replace('_', ' ')
	override fun getNameIdentifier(): PsiElement? = header.token(TnodeTokens.NODE_NAME)
	override fun setName(name: String): PsiElement {
		val made = TnodeLexer.fileOf(project, "[${name.trim().replace(Regex("\\s"), "_").replace("]", "")} type=x]").nodes.first().nameIdentifier!!
		return nameIdentifier!!.replace(made)
	}

	override fun getTextOffset() = nameIdentifier?.textOffset ?: super.getTextOffset()

	val typeElement: PsiElement? get() = header.token(TnodeTokens.TYPE_NAME)
	val typeName: String get() = typeElement?.text.orEmpty()

	val fields: List<TnodeField> get() = PsiTreeUtil.getChildrenOfTypeAsList(this, TnodeField::class.java)

	val allFields: Collection<TnodeField> get() = PsiTreeUtil.findChildrenOfType(this, TnodeField::class.java).filter { it.node.treeParent.elementType != TnodeElements.OVERRIDE }

	private fun uids(field: String) = fields.firstOrNull { it.name == field }?.uids.orEmpty().map { it.uid }

	val uid: String? get() = uids("m_uid").firstOrNull()
	val parentUid: String? get() = uids("m_parent").firstOrNull()
	val prefab: String? get() = uids("m_source_prefab").firstOrNull()
	val scripts: List<String> get() = uids("m_scripts")

	val isEnabled: Boolean get() = fields.firstOrNull { it.name == "m_local_enabled" }?.value != "false"

	override fun getPresentation() = object : ItemPresentation {
		override fun getPresentableText() = name
		override fun getLocationString() = typeName.substringAfterLast("::")
		override fun getIcon(unused: Boolean) = NodeIcons.of(project, typeName).let { if (isEnabled) it else NodeIcons.disabled(it) }
	}
}

class TnodeField(node: ASTNode) : ASTWrapperPsiElement(node) {
	override fun getName(): String = node.firstChildNode?.text.orEmpty()

	val type: String get() = token(TnodeTokens.FIELD_TYPE)?.text.orEmpty()
	val uids: List<TnodeUid> get() = PsiTreeUtil.getChildrenOfTypeAsList(this, TnodeUid::class.java)
	val value: String get() = text.substringAfter('=', "").trim()
}

class TnodeGroup(node: ASTNode) : ASTWrapperPsiElement(node) {
	override fun getName(): String = node.firstChildNode.text.trimStart('.')
	val fields: List<TnodeField> get() = PsiTreeUtil.getChildrenOfTypeAsList(this, TnodeField::class.java)
}

class TnodeLuaVar(node: ASTNode) : ASTWrapperPsiElement(node) {
	val path: String get() = token(TnodeTokens.LUA_PATH)?.text.orEmpty()
}

class TnodeUid(node: ASTNode) : ASTWrapperPsiElement(node) {
	val uid: String get() = es.nullptr.toast.assets.Uid.canonical(text)

	val isDefinition: Boolean get() = (parent as? TnodeField)?.name == "m_uid"

	override fun getReference(): PsiReference? = if (isDefinition) null else UidReference(this)
}
