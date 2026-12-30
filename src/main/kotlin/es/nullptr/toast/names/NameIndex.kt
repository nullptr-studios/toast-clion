package es.nullptr.toast.names

import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.impl.LoadTextUtil
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.util.indexing.DataIndexer
import com.intellij.util.indexing.FileBasedIndex
import com.intellij.util.indexing.FileBasedIndexExtension
import com.intellij.util.indexing.FileContent
import com.intellij.util.indexing.ID
import com.intellij.util.indexing.ScalarIndexExtension
import com.intellij.util.io.EnumeratorStringDescriptor
import es.nullptr.toast.messages.MessageScanner
import es.nullptr.toast.project.isGenerated
import es.nullptr.toast.tnode.TnodeLexer
import es.nullptr.toast.tnode.TnodeTokens

class WordIndex : ScalarIndexExtension<String>() {
	override fun getName() = NAME
	override fun getVersion() = 1
	override fun dependsOnFileContent() = true
	override fun getInputFilter() = FileBasedIndex.InputFilter { it.extension?.lowercase() in EXTENSIONS }
	override fun getKeyDescriptor() = EnumeratorStringDescriptor.INSTANCE
	override fun getIndexer() = DataIndexer<String, Void?, FileContent> { content ->
		val words = HashSet<String>()
		if (content.file.extension?.lowercase() == "tnode") tokens(content.contentAsText) { type, from, to ->
			if (type in WITH_WORDS) words(content.contentAsText, from, to, words)
		} else words(content.contentAsText, 0, content.contentAsText.length, words)
		words.associateWith { null }
	}

	companion object {
		val NAME: ID<String, Void> = ID.create("es.nullptr.toast.words")
		private val EXTENSIONS = MessageScanner.CPP_FILES + setOf("lua", "tnode", "toml", "toast", "meta", "json")
		private val WITH_WORDS = setOf(TnodeTokens.TYPE_NAME, TnodeTokens.FIELD_NAME, TnodeTokens.LUA_PATH, TnodeTokens.STRING, TnodeTokens.TEXT)

		private fun words(text: CharSequence, from: Int, to: Int, words: MutableSet<String>) {
			var at = from
			while (at < to) {
				if (!isPart(text[at])) {
					at++
					continue
				}
				val start = at
				while (at < to && isPart(text[at])) at++
				if (!text[start].isDigit()) words += text.subSequence(start, at).toString()
			}
		}

		fun isPart(c: Char) = c.isLetterOrDigit() || c == '_'

		fun files(project: Project, words: Collection<String>): List<VirtualFile> {
			if (DumbService.isDumb(project)) return emptyList()
			val files = LinkedHashSet<VirtualFile>()
			for (word in words) FileBasedIndex.getInstance().getFilesWithKey(NAME, setOf(word), { files.add(it) }, GlobalSearchScope.projectScope(project))
			return files.filter { !isGenerated(project, it) }.sortedBy { it.path }
		}
	}
}

internal inline fun tokens(text: CharSequence, use: (com.intellij.psi.tree.IElementType, Int, Int) -> Unit) {
	val lexer = TnodeLexer()
	lexer.start(text, 0, text.length, 0)
	while (true) {
		use(lexer.tokenType ?: break, lexer.tokenStart, lexer.tokenEnd)
		lexer.advance()
	}
}

class OutlineIndex : FileBasedIndexExtension<String, String>() {
	override fun getName() = NAME
	override fun getVersion() = 1
	override fun dependsOnFileContent() = true
	override fun getInputFilter() = FileBasedIndex.InputFilter { file -> file.extension?.lowercase().let { it == "tnode" || it in MessageScanner.CPP_FILES } }
	override fun getKeyDescriptor() = EnumeratorStringDescriptor.INSTANCE
	override fun getValueExternalizer() = EnumeratorStringDescriptor.INSTANCE
	override fun getIndexer() = DataIndexer<String, String, FileContent> { content ->
		val text = content.contentAsText
		val lines = if (content.file.extension?.lowercase() == "tnode") nodes(text) else classes(text)
		if (lines.isEmpty()) emptyMap() else mapOf((if (content.file.extension?.lowercase() == "tnode") NODES else TYPES) to lines.joinToString("\n"))
	}

	private fun classes(text: CharSequence): List<String> = CppCode.parse(text).classes.flatMap { type ->
		listOf("C\t${type.full}\t${type.range.startOffset}\t${type.isNode}\t${type.isEvent}\t${type.bases.joinToString(";", transform = ::flat)}") +
			type.members.map { "M\t${it.name}\t${it.range.startOffset}\t${it.kind}\t${it.isReflected}\t${flat(it.type)}" }
	}

	private fun flat(text: String) = text.replace(SPACES, " ")

	private fun nodes(text: CharSequence): List<String> {
		val lines = ArrayList<String>()
		var name = ""
		var at = 0
		tokens(text) { type, from, to ->
			if (type == TnodeTokens.NODE_NAME) {
				name = text.subSequence(from, to).toString()
				at = from
			} else if (type == TnodeTokens.TYPE_NAME) lines += "$name\t${text.subSequence(from, to)}\t$at"
		}
		return lines
	}

	companion object {
		val NAME: ID<String, String> = ID.create("es.nullptr.toast.outline")
		const val TYPES = "types"
		const val NODES = "nodes"
		private val SPACES = Regex("\\s+")

		fun process(project: Project, key: String, use: (VirtualFile, List<String>) -> Boolean) {
			if (DumbService.isDumb(project)) return
			FileBasedIndex.getInstance().processValues(NAME, key, null, { file, value ->
				ProgressManager.checkCanceled()
				isGenerated(project, file) || value.lineSequence().all { use(file, it.split('\t')) }
			}, GlobalSearchScope.projectScope(project))
		}
	}
}

internal fun textOf(file: VirtualFile): CharSequence = FileDocumentManager.getInstance().getCachedDocument(file)?.immutableCharSequence ?: LoadTextUtil.loadText(file)
