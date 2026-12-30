package es.nullptr.toast.logs

import com.intellij.codeInsight.AutoPopupController
import com.intellij.codeInsight.completion.CompletionContributor
import com.intellij.codeInsight.completion.CompletionParameters
import com.intellij.codeInsight.completion.CompletionResultSet
import com.intellij.codeInsight.completion.InsertHandler
import com.intellij.codeInsight.completion.PrioritizedLookupElement
import com.intellij.codeInsight.editorActions.TypedHandlerDelegate
import com.intellij.codeInsight.lookup.LookupElement
import com.intellij.codeInsight.lookup.LookupElementBuilder
import com.intellij.extapi.psi.ASTWrapperPsiElement
import com.intellij.extapi.psi.PsiFileBase
import com.intellij.lang.ASTNode
import com.intellij.lang.Language
import com.intellij.lang.ParserDefinition
import com.intellij.lang.PsiParser
import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.lang.annotation.Annotator
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.lexer.Lexer
import com.intellij.lexer.LexerBase
import com.intellij.openapi.editor.DefaultLanguageHighlighterColors
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.fileTypes.LanguageFileType
import com.intellij.openapi.fileTypes.SyntaxHighlighterBase
import com.intellij.openapi.fileTypes.SyntaxHighlighterFactory
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.FileViewProvider
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.TokenType
import com.intellij.psi.tree.IElementType
import com.intellij.psi.tree.IFileElementType
import com.intellij.psi.tree.TokenSet
import es.nullptr.toast.ToastIcons

object QueryLanguage : Language("KenzoQuery")

object QueryFileType : LanguageFileType(QueryLanguage) {
	override fun getName() = "Kenzo filter"
	override fun getDescription() = "Filter of the Kenzo log window"
	override fun getDefaultExtension() = ""
	override fun getIcon() = ToastIcons.Kenzo
}

private class QueryToken(name: String) : IElementType(name, QueryLanguage)

private val NOT: IElementType = QueryToken("NOT")
private val KEY: IElementType = QueryToken("KEY")
private val WORD: IElementType = QueryToken("WORD")
private val STRING: IElementType = QueryToken("STRING")
private val FILE = IFileElementType(QueryLanguage)

private class QueryLexer : LexerBase() {
	private class Piece(val type: IElementType, val end: Int)

	private var buffer: CharSequence = ""
	private var limit = 0
	private var pieces = emptyList<Piece>()
	private var first = 0
	private var at = 0

	override fun start(buffer: CharSequence, startOffset: Int, endOffset: Int, initialState: Int) {
		this.buffer = buffer
		first = startOffset
		limit = endOffset
		at = 0
		val found = ArrayList<Piece>()
		var end = 0
		fun add(type: IElementType, to: Int) {
			if (to > end) found += Piece(type, startOffset + to)
			end = maxOf(end, to)
		}
		for (term in LogQuery.parse(buffer.subSequence(startOffset, endOffset).toString()).terms) {
			add(TokenType.WHITE_SPACE, term.start)
			add(NOT, term.keyStart)
			add(KEY, term.valueStart)
			add(if (buffer.getOrNull(startOffset + term.valueStart) == '"') STRING else WORD, term.end)
		}
		add(TokenType.WHITE_SPACE, endOffset - startOffset)
		pieces = found
	}

	override fun getState() = 0
	override fun getTokenType() = pieces.getOrNull(at)?.type
	override fun getTokenStart() = pieces.getOrNull(at - 1)?.end ?: first
	override fun getTokenEnd() = pieces.getOrNull(at)?.end ?: limit
	override fun getBufferSequence() = buffer
	override fun getBufferEnd() = limit
	override fun advance() {
		at++
	}
}

class QueryParserDefinition : ParserDefinition {
	override fun createLexer(project: Project?): Lexer = QueryLexer()
	override fun createParser(project: Project?) = PsiParser { root, builder ->
		val file = builder.mark()
		while (!builder.eof()) builder.advanceLexer()
		file.done(root)
		builder.treeBuilt
	}

	override fun getFileNodeType() = FILE
	override fun getCommentTokens(): TokenSet = TokenSet.EMPTY
	override fun getStringLiteralElements(): TokenSet = TokenSet.create(STRING)
	override fun createElement(node: ASTNode): PsiElement = ASTWrapperPsiElement(node)
	override fun createFile(provider: FileViewProvider): PsiFile = QueryFile(provider)
}

class QueryFile(provider: FileViewProvider) : PsiFileBase(provider, QueryLanguage) {
	override fun getFileType() = QueryFileType
}

class QueryHighlighterFactory : SyntaxHighlighterFactory() {
	override fun getSyntaxHighlighter(project: Project?, file: VirtualFile?) = object : SyntaxHighlighterBase() {
		override fun getHighlightingLexer(): Lexer = QueryLexer()
		override fun getTokenHighlights(type: IElementType): Array<TextAttributesKey> = when (type) {
			NOT -> pack(DefaultLanguageHighlighterColors.OPERATION_SIGN)
			KEY -> pack(DefaultLanguageHighlighterColors.KEYWORD)
			STRING -> pack(DefaultLanguageHighlighterColors.STRING)
			else -> TextAttributesKey.EMPTY_ARRAY
		}
	}
}

class QueryAnnotator : Annotator, DumbAware {
	override fun annotate(element: PsiElement, holder: AnnotationHolder) {
		if (element !is QueryFile) return
		for (term in LogQuery.parse(element.text).terms) {
			val severity = if (term.value.isEmpty() && !term.isUnclosed) HighlightSeverity.WEAK_WARNING else HighlightSeverity.ERROR
			holder.newAnnotation(severity, term.problem ?: continue).range(TextRange(if (term.value.isEmpty()) term.keyStart else term.valueStart, term.end)).create()
		}
	}
}

interface QueryWords {
	val sinks: Collection<String>
	val files: Collection<String>

	companion object {
		val KEY = Key.create<QueryWords>("es.nullptr.toast.kenzo.words")
	}
}

class QueryCompletion : CompletionContributor(), DumbAware {
	override fun fillCompletionVariants(parameters: CompletionParameters, result: CompletionResultSet) {
		val document = parameters.editor.document
		if (parameters.originalFile !is QueryFile) return
		val before = document.immutableCharSequence.subSequence(0, parameters.offset).toString()
		val term = LogQuery.parse(before).terms.lastOrNull()?.takeIf { it.end == before.length }
		val field = term?.field ?: LogQuery.Field.ANY
		val isQuoted = term != null && before.getOrNull(term.valueStart) == '"'
		if (term != null && isQuoted && !term.isUnclosed) return
		val matched = result.withPrefixMatcher(term?.value.orEmpty()).caseInsensitive()
		val words = document.getUserData(QueryWords.KEY)
		fun values(names: Iterable<String>, type: String) = names.filter { it.isNotEmpty() && '"' !in it }.forEach { matched.addElement(LookupElementBuilder.create(it).withTypeText(type).withInsertHandler(Value(term?.valueStart ?: before.length))) }
		when (field) {
			LogQuery.Field.ANY -> if (!isQuoted) for (each in LogQuery.Field.entries) {
				if (each == LogQuery.Field.ANY) continue
				matched.addElement(PrioritizedLookupElement.withPriority(LookupElementBuilder.create(each.key).bold().withTypeText(each.description).withInsertHandler(OpenValues), 10.0 - each.ordinal))
			}
			LogQuery.Field.SINK -> values(words?.sinks.orEmpty(), "Sink")
			LogQuery.Field.FILE -> values(words?.files.orEmpty(), "File")
			LogQuery.Field.SEVERITY -> Severity.entries.forEach { matched.addElement(PrioritizedLookupElement.withPriority(LookupElementBuilder.create(it.name.lowercase()).withIcon(it.icon).withInsertHandler(Value(term!!.valueStart)), -it.ordinal.toDouble())) }
			else -> return
		}
		result.stopHere()
	}

	private class Value(private val start: Int) : InsertHandler<LookupElement> {
		override fun handleInsert(context: com.intellij.codeInsight.completion.InsertionContext, item: LookupElement) {
			val document = context.document
			val hasQuote = document.immutableCharSequence.getOrNull(start) == '"'
			var end = context.tailOffset
			if (hasQuote || item.lookupString.any { it.isWhitespace() }) {
				if (!hasQuote) {
					document.insertString(start, "\"")
					end++
				}
				if (document.immutableCharSequence.getOrNull(end) != '"') document.insertString(end, "\"")
				end++
			}
			if (document.immutableCharSequence.getOrNull(end) != ' ') document.insertString(end, " ")
			context.editor.caretModel.moveToOffset(end + 1)
		}
	}

	private object OpenValues : InsertHandler<LookupElement> {
		override fun handleInsert(context: com.intellij.codeInsight.completion.InsertionContext, item: LookupElement) = AutoPopupController.getInstance(context.project).scheduleAutoPopup(context.editor)
	}
}

class QueryTyped : TypedHandlerDelegate() {
	override fun checkAutoPopup(charTyped: Char, project: Project, editor: Editor, file: PsiFile): Result {
		if (file !is QueryFile || charTyped != ':' && charTyped != '"') return Result.CONTINUE
		AutoPopupController.getInstance(project).scheduleAutoPopup(editor)
		return Result.STOP
	}
}
