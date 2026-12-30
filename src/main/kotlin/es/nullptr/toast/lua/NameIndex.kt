package es.nullptr.toast.lua

import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.util.indexing.DataIndexer
import com.intellij.util.indexing.FileBasedIndex
import com.intellij.util.indexing.FileContent
import com.intellij.util.indexing.ID
import com.intellij.util.indexing.ScalarIndexExtension
import com.intellij.util.io.EnumeratorStringDescriptor
import es.nullptr.toast.code.withoutComments
import es.nullptr.toast.messages.MessageScanner

class NameIndex : ScalarIndexExtension<String>() {
	override fun getName() = NAME
	override fun getVersion() = 1
	override fun dependsOnFileContent() = true
	override fun getInputFilter() = FileBasedIndex.InputFilter { file -> file.extension?.lowercase().let { it == "lua" || it == "tnode" || it in MessageScanner.CPP_FILES } }
	override fun getKeyDescriptor() = EnumeratorStringDescriptor.INSTANCE
	override fun getIndexer() = DataIndexer<String, Void, FileContent> { content ->
		val text = content.contentAsText
		val found = HashSet<String>()
		QUOTED.findAll(text).mapTo(found) { it.groupValues[1] }
		if (content.file.extension != "tnode") USED.findAll(withoutComments(text, content.file.extension == "lua")).mapTo(found) { it.groupValues[1] }
		found.associateWith { null }
	}

	companion object {
		val NAME: ID<String, Void> = ID.create("es.nullptr.toast.lua.names")
		private val QUOTED = Regex("[\"']([A-Za-z_]\\w*)[\"']")
		private val USED = Regex("\\b([A-Za-z_]\\w*)\\s*[({;=\\[]")

		fun files(project: Project, name: String): List<VirtualFile> {
			if (DumbService.isDumb(project)) return emptyList()
			return FileBasedIndex.getInstance().getContainingFiles(NAME, name, GlobalSearchScope.projectScope(project))
				.filter { !it.name.endsWith(".d.lua") && "/.toast/" !in it.path && "/build/" !in it.path }
		}
	}
}
