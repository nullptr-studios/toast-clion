package es.nullptr.toast.assets

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.util.ModificationTracker
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.util.indexing.DataIndexer
import com.intellij.util.indexing.FileBasedIndex
import com.intellij.util.indexing.FileBasedIndexExtension
import com.intellij.util.indexing.FileContent
import com.intellij.util.indexing.ID
import com.intellij.util.io.EnumeratorStringDescriptor
import es.nullptr.toast.project.ManifestTracker
import es.nullptr.toast.project.ToastProject

data class Asset(val uid: String, val type: String, val uri: String, val file: VirtualFile, val meta: VirtualFile) {
	val name: String get() = uri.substringAfterLast('/')
}

class MetaIndex : FileBasedIndexExtension<String, String>() {
	override fun getName() = NAME
	override fun getVersion() = 1
	override fun dependsOnFileContent() = true
	override fun getInputFilter() = FileBasedIndex.InputFilter { it.extension == MetaFile.EXTENSION }
	override fun getKeyDescriptor() = EnumeratorStringDescriptor.INSTANCE
	override fun getValueExternalizer() = EnumeratorStringDescriptor.INSTANCE
	override fun getIndexer() = DataIndexer<String, String, FileContent> { content ->
		MetaFile.parse(content.contentAsText.toString())?.let { mapOf(Uid.canonical(it.uid) to it.type) } ?: emptyMap()
	}

	companion object {
		val NAME: ID<String, String> = ID.create("es.nullptr.toast.meta")
	}
}

@Service(Service.Level.PROJECT)
class AssetIndex(private val project: Project) {
	private class State(val uids: Map<String, List<Asset>>, val files: Map<VirtualFile, Asset>, val all: List<Asset>)

	private val state: State
		get() {
			if (DumbService.isDumb(project)) return EMPTY
			return CachedValuesManager.getManager(project).getCachedValue(project) {
				val index = FileBasedIndex.getInstance()
				CachedValueProvider.Result.create(read(), ModificationTracker { index.getIndexModificationStamp(MetaIndex.NAME, project) },
					VirtualFileManager.VFS_STRUCTURE_MODIFICATIONS, ManifestTracker.of(project), ProjectRootManager.getInstance(project))
			}
		}

	val all: List<Asset> get() = state.all

	fun byUid(uid: String): Asset? = allWith(uid).firstOrNull()

	fun allWith(uid: String): List<Asset> = state.uids[Uid.canonical(uid)].orEmpty()

	fun byUri(uri: String): Asset? = ToastProject.of(project).fileOf(uri)?.let(::byFile)

	fun byFile(file: VirtualFile): Asset? = state.files[file]

	fun ofType(type: String): List<Asset> = all.filter { it.type == type }

	fun search(text: String): List<Asset> = all.filter { it.uri.contains(text, ignoreCase = true) }

	private fun read(): State {
		val toast = ToastProject.of(project)
		if (toast.manifest == null) return EMPTY
		val index = FileBasedIndex.getInstance()
		val metas = ArrayList<Triple<String, String, VirtualFile>>()
		val scope = GlobalSearchScope.projectScope(project)
		for (uid in index.getAllKeys(MetaIndex.NAME, project)) {
			index.processValues(MetaIndex.NAME, uid, null, { file, type -> metas.add(Triple(uid, type, file)) }, scope)
		}
		val all = metas.mapNotNull { (uid, type, meta) ->
			val file = meta.parent?.findChild(meta.nameWithoutExtension) ?: return@mapNotNull null
			Asset(uid, type, toast.uriOf(file) ?: return@mapNotNull null, file, meta)
		}.sortedBy { it.uri }
		return State(all.groupBy { it.uid }, all.associateBy { it.file }, all)
	}

	companion object {
		private val EMPTY = State(emptyMap(), emptyMap(), emptyList())
		fun of(project: Project): AssetIndex = project.service()
	}
}
