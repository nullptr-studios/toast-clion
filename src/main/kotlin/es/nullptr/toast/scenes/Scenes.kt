package es.nullptr.toast.scenes

import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiManager
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.util.indexing.DataIndexer
import com.intellij.util.indexing.FileBasedIndex
import com.intellij.util.indexing.FileBasedIndexExtension
import com.intellij.util.indexing.FileContent
import com.intellij.util.indexing.ID
import com.intellij.util.io.EnumeratorStringDescriptor
import com.intellij.util.io.KeyDescriptor
import es.nullptr.toast.assets.AssetIndex
import es.nullptr.toast.assets.Uid
import es.nullptr.toast.reflect.ReflectDatabase
import es.nullptr.toast.tnode.TnodeFile
import es.nullptr.toast.tnode.TnodeFileType
import es.nullptr.toast.tnode.TnodeLexer
import es.nullptr.toast.tnode.TnodeNode
import es.nullptr.toast.tnode.TnodeTokens

class SceneIndex : FileBasedIndexExtension<String, String>() {
	override fun getName() = NAME
	override fun getVersion() = 1
	override fun dependsOnFileContent() = true
	override fun getInputFilter() = FileBasedIndex.InputFilter { it.fileType == TnodeFileType }
	override fun getKeyDescriptor(): KeyDescriptor<String> = EnumeratorStringDescriptor.INSTANCE
	override fun getValueExternalizer() = EnumeratorStringDescriptor.INSTANCE
	override fun getIndexer() = DataIndexer<String, String, FileContent> { content ->
		val found = HashSet<String>()
		val lexer = TnodeLexer()
		lexer.start(content.contentAsText, 0, content.contentAsText.length, 0)
		var field = ""
		while (lexer.tokenType != null) {
			when (lexer.tokenType) {
				TnodeTokens.TYPE_NAME -> found += "type ${lexer.tokenText}"
				TnodeTokens.FIELD_NAME, TnodeTokens.KEYWORD -> {
					field = lexer.tokenText
					found += "field $field"
				}
				TnodeTokens.UID -> if (field == "m_scripts") found += "script ${Uid.canonical(lexer.tokenText)}"
			}
			lexer.advance()
		}
		found.associateWith { "" }
	}

	companion object {
		val NAME: ID<String, String> = ID.create("es.nullptr.toast.scenes")
	}
}

class Scenes(private val project: Project) {
	private fun files(key: String): List<TnodeFile> {
		if (DumbService.isDumb(project)) return emptyList()
		val files = ArrayList<VirtualFile>()
		FileBasedIndex.getInstance().getFilesWithKey(SceneIndex.NAME, setOf(key), { files.add(it) }, GlobalSearchScope.projectScope(project))
		return files.sortedBy { it.path }.mapNotNull { PsiManager.getInstance(project).findFile(it) as? TnodeFile }
	}

	fun nodesWithScript(script: VirtualFile): List<TnodeNode> {
		val uid = AssetIndex.of(project).byFile(script)?.uid?.let(Uid::canonical) ?: return emptyList()
		return files("script $uid").flatMap { file -> file.nodes.filter { uid in it.scripts } }
	}

	fun nodesOfType(type: String, withDerived: Boolean = false): List<TnodeNode> {
		val reflected = ReflectDatabase.of(project)
		val types = if (withDerived) reflected.types.keys.filter { reflected.isA(it, type) }.toSet() + type else setOf(type)
		return types.flatMap { files("type $it") }.distinct().flatMap { file -> file.nodes.filter { it.typeName in types } }
	}

	fun nodesWithField(type: String, field: String): List<TnodeNode> {
		val reflected = ReflectDatabase.of(project)
		return files("field $field").flatMap { file -> file.nodes.filter { node -> (node.typeName == type || reflected.isA(node.typeName, type)) && node.allFields.any { it.name == field } } }
	}
}
