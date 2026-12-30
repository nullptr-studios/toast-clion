package es.nullptr.toast.view

import com.google.gson.JsonParser
import com.intellij.ide.projectView.ProjectView
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import es.nullptr.toast.ToastIcons
import es.nullptr.toast.debug.DebugSetup
import es.nullptr.toast.project.FlatToml
import es.nullptr.toast.sdk.ToastSdk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.Icon
import kotlin.io.path.extension
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText

@Service(Service.Level.PROJECT)
class EngineHeaders(private val project: Project, private val scope: CoroutineScope) {
	data class Headers(val name: String, val dir: VirtualFile, val icon: Icon)

	internal data class Found(val name: String, val dir: Path, val icon: String?, val color: String)

	@Volatile
	var folders: List<Headers> = emptyList()
		private set

	private val isLooking = AtomicBoolean()

	@Volatile
	private var checked = 0L

	fun update() {
		val now = System.nanoTime()
		if (checked != 0L && now - checked < RECHECK || !isLooking.compareAndSet(false, true)) return
		scope.launch(Dispatchers.IO) {
			try {
				look()
			} finally {
				checked = System.nanoTime()
				isLooking.set(false)
			}
		}
	}

	internal suspend fun look() {
		val include = ToastSdk.folder(project)?.resolve("include")?.takeIf { it.isDirectory() }
		val found = listOfNotNull(include?.let { Found("toast", it, null, "") }) + game()?.let(::extensions).orEmpty()
		val now = found.mapNotNull { each ->
			val dir = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(each.dir) ?: return@mapNotNull null
			Headers(each.name, dir, if (each.dir == include) ToastIcons.Toast else Lucide.extension(each.icon, each.color))
		}
		if (now == folders) return
		folders = now
		withContext(Dispatchers.EDT) { ProjectView.getInstance(project).refresh() }
	}

	private fun game(): Path? = try {
		DebugSetup.game(project)?.let(Path::of)
	} catch (_: InvalidPathException) {
		null
	}

	companion object {
		private const val RECHECK = 3_000_000_000L
		private const val CACHE = ".toast/cache/extensions"
		private const val EDITOR = "com.nullptr.toast.editor"
		private val HEADER = Regex("^\\[Metadata]", RegexOption.MULTILINE)

		fun of(project: Project): EngineHeaders = project.service()

		internal fun extensions(game: Path): List<Found> {
			val cache = game.resolve(CACHE)
			return (used(game) + EDITOR).distinct().mapNotNull { extension ->
				val out = cache.resolve("$extension/out")
				val include = out.resolve("include").takeIf { it.isDirectory() } ?: return@mapNotNull null
				val text = manifest(out)
				val metadata = text?.let { HEADER.find(it) }?.let { FlatToml.parse(text.substring(it.range.last + 1)) }
				Found(text?.let(FlatToml::parse)?.string("name") ?: extension, include, metadata?.string("icon"), metadata?.string("color").orEmpty())
			}.sortedBy { it.name.lowercase() }
		}

		fun built(game: Path): List<Path> = used(game).map { game.resolve("$CACHE/$it/out") }.filter { it.isDirectory() }

		private fun used(game: Path): List<String> = try {
			val id = DebugSetup.manifest(game)?.string("id")
			if (id == null) emptyList() else JsonParser.parseString(game.resolve("$CACHE/$id/out/dependencies.json").readText()).asJsonObject.getAsJsonArray("ids").map { it.asString }
		} catch (_: IOException) {
			emptyList()
		} catch (_: RuntimeException) {
			emptyList()
		}

		private fun manifest(out: Path): String? = try {
			out.listDirectoryEntries().firstOrNull { it.extension == "toast" && it.isRegularFile() }?.readText()
		} catch (_: IOException) {
			null
		}
	}
}
