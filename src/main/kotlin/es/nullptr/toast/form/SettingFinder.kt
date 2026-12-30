package es.nullptr.toast.form

import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.extension
import kotlin.io.path.isDirectory
import kotlin.io.path.name
import kotlin.io.path.readText

object SettingFinder {
	private val ENGINE = listOf("project", "gameplay", "assets", "scripting", "events", "world", "time")
	private val SKIPPED = setOf("build", "obj", "bin", "node_modules", "tests")
	private const val MAX_FILES = 20_000

	private data class Source(val file: Path, val modified: Long, val size: Long)

	private class Known(val source: Source, val hasGroup: Boolean, val constants: Map<String, String>)

	private class Seen(val sources: List<Source>, val settings: List<Setting>)

	private val known = ConcurrentHashMap<Path, Known>()
	private val seen = ConcurrentHashMap<List<Path>, Seen>()

	fun engine(sdk: Path): List<Setting> = inFolders(listOf(sdk.resolve("include/toast"))).sortedBy { setting -> ENGINE.indexOf(setting.group).let { if (it < 0) ENGINE.size else it } }

	fun extension(dir: Path, id: String, source: Path?): List<Setting> {
		val own = source?.let { inFolders(listOf(it.resolve("src"), it.resolve("include"))) }.orEmpty()
		return own.ifEmpty { if (id.isEmpty()) emptyList() else inFolders(listOf(dir.resolve(".toast/cache/extensions/$id/out/include"))) }
	}

	fun inFolders(folders: List<Path>): List<Setting> {
		val files = folders.flatMap(::sources)
		seen[folders]?.takeIf { it.sources == files }?.let { return it.settings }
		val constants = HashMap<String, String?>()
		for (file in files) for ((name, value) in look(file).constants) {
			if (name in constants && constants[name] != value) constants[name] = null else constants[name] = value
		}
		val order = files.filter { look(it).hasGroup }
		return order.flatMap { source ->
			val own = look(source).constants
			text(source.file)?.let(SettingScanner { name -> own[name] ?: constants[name] }::scan).orEmpty()
		}.distinctBy { it.key }.also { seen[folders] = Seen(files, it) }
	}

	private fun text(file: Path): String? = try {
		file.readText().replace("\r\n", "\n")
	} catch (_: IOException) {
		null
	}

	private fun look(source: Source): Known {
		known[source.file]?.takeIf { it.source == source }?.let { return it }
		val text = text(source.file).orEmpty()
		return Known(source, text.contains("Group<\""), if (text.contains("constexpr")) SettingScanner.constants(text) else emptyMap()).also { known[source.file] = it }
	}

	private fun sources(folder: Path): List<Source> {
		if (!folder.isDirectory()) return emptyList()
		val found = ArrayList<Source>()
		try {
			Files.walkFileTree(folder, object : SimpleFileVisitor<Path>() {
				override fun preVisitDirectory(dir: Path, attributes: BasicFileAttributes) = if (dir != folder && (dir.name in SKIPPED || dir.name.startsWith('.'))) FileVisitResult.SKIP_SUBTREE else FileVisitResult.CONTINUE
				override fun visitFileFailed(file: Path, error: IOException) = FileVisitResult.CONTINUE
				override fun visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult {
					if (file.extension in EXTENSIONS) found.add(Source(file, attributes.lastModifiedTime().toMillis(), attributes.size()))
					return if (found.size > MAX_FILES) FileVisitResult.TERMINATE else FileVisitResult.CONTINUE
				}
			})
		} catch (_: IOException) {
		}
		return found.sortedBy { it.file }
	}

	private val EXTENSIONS = setOf("hpp", "h", "cpp", "inl", "cc", "cxx", "hxx")
}
