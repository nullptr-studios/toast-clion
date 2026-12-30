package es.nullptr.toast.project

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import java.io.IOException

data class AssetRoot(val prefix: String, val dir: VirtualFile) {
	val scheme: String get() = prefix.substringBefore("://")
}

data class ToastInfo(val id: String, val name: String, val namespace: String, val dependencies: List<String>)

@Service(Service.Level.PROJECT)
class ToastProject(val project: Project) : Disposable {
	private class State(val manifest: VirtualFile?, val info: ToastInfo?, val roots: List<AssetRoot>)

	private val state: State
		get() = CachedValuesManager.getManager(project).getCachedValue(project) {
			CachedValueProvider.Result.create(read(), VirtualFileManager.VFS_STRUCTURE_MODIFICATIONS, ManifestTracker.of(project), ProjectRootManager.getInstance(project))
		}

	val manifest: VirtualFile? get() = state.manifest

	val info: ToastInfo? get() = state.info

	val dir: VirtualFile? get() = manifest?.parent

	val isGame: Boolean get() = dir?.let { it.findChild("xmake.lua") == null && it.findChild("src") == null } ?: false

	val roots: List<AssetRoot> get() = state.roots

	val lib: VirtualFile? get() = dir?.findChild(if (isGame) "lib" else "src")?.takeIf { it.isDirectory }

	fun uriOf(file: VirtualFile): String? {
		for (root in roots) return root.prefix + (VfsUtilCore.getRelativePath(file, root.dir, '/')?.takeIf { it.isNotEmpty() } ?: continue)
		return null
	}

	fun fileOf(uri: String): VirtualFile? {
		for (root in roots) {
			if (!uri.startsWith(root.prefix)) continue
			val file = root.dir.findFileByRelativePath(uri.removePrefix(root.prefix)) ?: continue
			if (VfsUtilCore.isAncestor(root.dir, file, true)) return file
		}
		return null
	}

	private fun read(): State {
		val candidates = ProjectRootManager.getInstance(project).contentRoots.toList() + listOfNotNull(project.guessProjectDir())
		for (dir in candidates.distinct()) {
			if (!dir.isValid) continue
			for (file in dir.children.filter { it.extension == "toast" && !it.isDirectory }.sortedBy { it.name }) {
				val toml = toml(file) ?: continue
				val id = toml.string("id") ?: continue
				val info = ToastInfo(id, toml.string("name").orEmpty(), toml.string("namespace").orEmpty(), toml.strings("dependencies").orEmpty())
				return State(file, info, roots(dir, toml, info))
			}
		}
		return State(null, null, emptyList())
	}

	private fun toml(file: VirtualFile): FlatToml? = try {
		FlatToml.parse(VfsUtilCore.loadText(file))
	} catch (_: IOException) {
		null
	}

	private fun roots(dir: VirtualFile, manifest: FlatToml, info: ToastInfo): List<AssetRoot> {
		if (dir.findChild("xmake.lua") != null || dir.findChild("src") != null) {
			return listOfNotNull(dir.findChild("assets")?.let { AssetRoot("core://${info.name}/", it) })
		}
		val settings = dir.findFileByRelativePath("config/project.toml")
		val toml = if (settings != null) toml(settings) else manifest
		val names = toml?.strings("databases")?.filter { it.isNotEmpty() }.orEmpty().ifEmpty { listOf("assets") }
		return names.mapNotNull { name -> dir.findFileByRelativePath(name)?.takeIf { it.isDirectory }?.let { AssetRoot("$name://", it) } }
	}

	override fun dispose() = Unit

	companion object {
		fun of(project: Project): ToastProject = project.service()
	}
}
