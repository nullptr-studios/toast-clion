package es.nullptr.toast.messages

import com.intellij.openapi.fileEditor.OpenFileDescriptor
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
import es.nullptr.toast.hierarchy.NodeFunctions
import es.nullptr.toast.project.isGenerated
import es.nullptr.toast.reflect.ReflectDatabase

class MessageIndex : FileBasedIndexExtension<String, String>() {
	override fun getName() = NAME
	override fun getVersion() = 3
	override fun dependsOnFileContent() = true
	override fun getInputFilter() = FileBasedIndex.InputFilter { file -> file.extension?.lowercase().let { it == "lua" || it == "tnode" || it in MessageScanner.CPP_FILES } }
	override fun getKeyDescriptor() = EnumeratorStringDescriptor.INSTANCE
	override fun getValueExternalizer() = EnumeratorStringDescriptor.INSTANCE
	override fun getIndexer() = DataIndexer<String, String, FileContent> { content ->
		MessageScanner.scan(content.file.extension, content.contentAsText).groupBy { key(it.kind, it.name) }
			.mapValues { (_, list) -> list.joinToString(";") { "${it.role},${it.offset},${it.handler}" } }
	}

	companion object {
		val NAME: ID<String, String> = ID.create("es.nullptr.toast.messages")
		fun key(kind: MessageKind, name: String) = "$kind $name"
	}
}

data class Place(val file: VirtualFile, val mention: Mention)

class Messages(private val project: Project) {
	private val index = FileBasedIndex.getInstance()
	private val scope = GlobalSearchScope.projectScope(project)

	fun places(kind: MessageKind, name: String): List<Place> {
		if (DumbService.isDumb(project)) return emptyList()
		val found = ArrayList<Place>()
		index.processValues(MessageIndex.NAME, MessageIndex.key(kind, name), null, { file, value ->
			if (!isGenerated(project, file)) for (each in value.split(';')) {
				val (role, offset, handler) = each.split(',')
				found += Place(file, Mention(kind, name, MessageRole.valueOf(role), offset.toInt(), handler))
			}
			true
		}, scope)
		return found.sortedWith(compareBy({ it.mention.role }, { it.file.path }, { it.mention.offset }))
	}

	fun isKnown(kind: MessageKind, name: String): Boolean {
		val reflected = ReflectDatabase.of(project)
		val inBuild = if (kind == MessageKind.EVENT) name in reflected.events else reflected.types.values.any { name in it.signals }
		return inBuild || places(kind, name).any { it.mention.role == MessageRole.DECLARES }
	}

	fun events(): Set<String> {
		val names = ReflectDatabase.of(project).events.keys.toSortedSet()
		if (DumbService.isDumb(project)) return names
		val prefix = MessageIndex.key(MessageKind.EVENT, "")
		for (key in index.getAllKeys(MessageIndex.NAME, project)) {
			val name = key.removePrefix(prefix)
			if (name != key && name !in names && isKnown(MessageKind.EVENT, name)) names += name
		}
		return names
	}

	fun declaration(kind: MessageKind, name: String): OpenFileDescriptor? {
		val reflected = ReflectDatabase.of(project)
		if (kind == MessageKind.EVENT) return reflected.events[name]?.let { NodeFunctions.declaration(project, it, Regex("\\b(?:struct|class)\\b[^;{]*\\b($name)\\s*(?:final\\s*)?:")) }
		return reflected.types.values.filter { name in it.signals }.firstNotNullOfOrNull { NodeFunctions.declaration(project, it.sourceFile, Regex("\\bSignal\\s*<[^;(){}]*>\\s+($name)\\b")) }
	}
}
