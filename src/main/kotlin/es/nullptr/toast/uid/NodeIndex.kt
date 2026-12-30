package es.nullptr.toast.uid

import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.util.indexing.DataIndexer
import com.intellij.util.indexing.FileBasedIndex
import com.intellij.util.indexing.FileBasedIndexExtension
import com.intellij.util.indexing.FileContent
import com.intellij.util.indexing.ID
import com.intellij.util.io.EnumeratorStringDescriptor
import es.nullptr.toast.assets.Uid
import es.nullptr.toast.tnode.TnodeFileType
import es.nullptr.toast.tnode.TnodeLexer
import es.nullptr.toast.tnode.TnodeTokens

class UidMentions(val definitions: List<Int>, val uses: List<Int>)

class NodeIndex : FileBasedIndexExtension<String, String>() {
	override fun getName() = NAME
	override fun getVersion() = 1
	override fun dependsOnFileContent() = true
	override fun getInputFilter() = FileBasedIndex.InputFilter { it.fileType == TnodeFileType }
	override fun getKeyDescriptor() = EnumeratorStringDescriptor.INSTANCE
	override fun getValueExternalizer() = EnumeratorStringDescriptor.INSTANCE
	override fun getIndexer() = DataIndexer<String, String, FileContent> { content ->
		scan(content.contentAsText).mapValues { (_, at) -> at.definitions.joinToString(",") + ";" + at.uses.joinToString(",") }
	}

	companion object {
		val NAME: ID<String, String> = ID.create("es.nullptr.toast.nodes")

		private fun scan(text: CharSequence): Map<String, UidMentions> {
			val definitions = HashMap<String, MutableList<Int>>()
			val uses = HashMap<String, MutableList<Int>>()
			val lexer = TnodeLexer()
			lexer.start(text, 0, text.length, 0)
			var node = -1
			var field = ""
			while (lexer.tokenType != null) {
				when (lexer.tokenType) {
					TnodeTokens.NODE_NAME -> node = lexer.tokenStart
					TnodeTokens.FIELD_NAME, TnodeTokens.KEYWORD -> field = lexer.tokenText
					TnodeTokens.UID -> {
						val uid = Uid.canonical(lexer.tokenText)
						if (field == "m_uid" && node >= 0) definitions.getOrPut(uid, ::ArrayList).add(node) else uses.getOrPut(uid, ::ArrayList).add(lexer.tokenStart)
					}
				}
				lexer.advance()
			}
			return (definitions.keys + uses.keys).associateWith { UidMentions(definitions[it].orEmpty(), uses[it].orEmpty()) }
		}

		fun find(project: Project, uid: String, scope: GlobalSearchScope = GlobalSearchScope.projectScope(project)): Map<VirtualFile, UidMentions> {
			if (DumbService.isDumb(project)) return emptyMap()
			val found = LinkedHashMap<VirtualFile, UidMentions>()
			FileBasedIndex.getInstance().processValues(NAME, Uid.canonical(uid), null, { file, value ->
				val (definitions, uses) = value.split(';').map { part -> part.split(',').mapNotNull(String::toIntOrNull) }
				found[file] = UidMentions(definitions, uses)
				true
			}, scope)
			return found
		}
	}
}
