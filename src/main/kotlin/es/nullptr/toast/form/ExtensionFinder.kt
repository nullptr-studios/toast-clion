package es.nullptr.toast.form

import com.google.gson.JsonObject
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.project.Project
import es.nullptr.toast.view.Lucide
import java.io.IOException
import java.nio.file.InvalidPathException
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText

data class Dependency(val text: String) {
	val isUrl: Boolean = "://" in text || text.trim().startsWith("git@")
	val url: String get() = if (isUrl) text.trim().substringBefore(' ').substringBefore('\t') else ""
	val version: String get() = if (isUrl) text.trim().removePrefix(url).trim().takeIf { it != "latest" }.orEmpty() else ""

	fun folder(base: Path): Path? = if (isUrl) null else try {
		base.resolve(text.trim()).normalize()
	} catch (_: InvalidPathException) {
		null
	}

	companion object {
		fun of(url: String, version: String) = Dependency(if (version.isBlank() || version.trim() == "latest") url.trim() else "${url.trim()} ${version.trim()}")
	}
}

data class ExtensionInfo(
	val dependency: Dependency?, val id: String, val name: String, val namespace: String, val version: String, val author: String, val description: String, val icon: String, val color: String,
	val source: Path?, val manifest: Path?, val isLocal: Boolean, val url: String, val commit: String, val isEnabled: Boolean,
)

class ExtensionFinder(private val dir: Path, private val state: (String) -> String? = { null }, private val read: (Path) -> Manifest?) {
	data class Manifest(
		val id: String, val name: String, val namespace: String, val version: List<Long>, val author: String, val description: String, val icon: String, val color: String,
		val dependencies: List<Dependency>, val order: Long, val isLate: Boolean,
	)

	private val cache = dir.resolve(".toast/cache")
	private val lock = text(ExtensionState.LOCK)?.let(ExtensionState::parse) as? JsonObject
	private val overrides = text(ExtensionState.FOLDERS)?.let(ExtensionState::parse) as? JsonObject
	private val disabled = ExtensionState.disabled(text(ExtensionState.DISABLED))

	private fun text(path: String): String? = state(path) ?: try {
		dir.resolve(path).readText()
	} catch (_: IOException) {
		null
	}

	fun find(dependencies: List<Dependency>): List<ExtensionInfo> {
		val found = LinkedHashMap<String, Pair<ExtensionInfo, Manifest?>>()
		fun visit(dependency: Dependency, base: Path, isAsked: Boolean, depth: Int) {
			val folder = dependency.folder(base)
			val id = if (folder == null) idOf(dependency.url) else null
			val override = id?.let(::override)
			val source = override ?: folder ?: id?.let { cache.resolve("extensions/$it/src") }
			val file = source?.let(::manifestIn)
			val manifest = file?.let(read)
			val key = manifest?.id ?: dependency.text
			found[key]?.let { (known, itsManifest) ->
				if (isAsked && known.dependency == null) found[key] = known.copy(dependency = dependency) to itsManifest
				return
			}
			val fallback = if (dependency.isUrl) normalize(dependency.url).substringAfterLast('/') else folder?.name.orEmpty()
			found[key] = ExtensionInfo(
				dependency.takeIf { isAsked }, manifest?.id ?: id.orEmpty(), manifest?.name?.ifEmpty { null } ?: fallback.ifEmpty { dependency.text }, manifest?.namespace.orEmpty(),
				manifest?.version?.joinToString(".").orEmpty(), manifest?.author.orEmpty(), manifest?.description.orEmpty(), manifest?.icon.orEmpty(), manifest?.color.orEmpty(),
				source?.takeIf { manifest != null }, file, override != null || !dependency.isUrl, dependency.url, if (override == null) commit(id) else "", (manifest?.id ?: id) !in disabled,
			).also {
				Lucide.extension(it.icon, it.color, it.isEnabled)
			} to manifest
			if (depth < 16) manifest?.dependencies?.forEach { visit(it, source, false, depth + 1) }
		}
		for (dependency in dependencies) if (dependency.text.isNotBlank()) visit(dependency, dir, true, 0)
		return order(found.values.toList())
	}

	private fun order(all: List<Pair<ExtensionInfo, Manifest?>>): List<ExtensionInfo> {
		val placed = LinkedHashSet<ExtensionInfo>()
		val started = HashSet<ExtensionInfo>()
		fun place(entry: Pair<ExtensionInfo, Manifest?>) {
			if (!started.add(entry.first)) return
			for (needed in entry.second?.dependencies.orEmpty()) {
				all.firstOrNull { (info, _) -> if (needed.isUrl) normalize(info.url) == normalize(needed.url) else info.source != null && info.source == entry.first.source?.let(needed::folder) }?.let(::place)
			}
			placed += entry.first
		}
		for (entry in all.sortedWith(compareBy({ it.second?.isLate == true }, { -(it.second?.order ?: 0) }, { it.first.id }))) place(entry)
		return placed.toList()
	}

	private fun idOf(url: String): String? = lock?.entrySet()?.firstOrNull { (_, value) -> (value as? JsonObject)?.get("url")?.takeIf { it.isJsonPrimitive }?.asString?.let(::normalize) == normalize(url) }?.key

	private fun commit(id: String?): String = ((id?.let { lock?.get(it) } as? JsonObject)?.get("commit")?.takeIf { it.isJsonPrimitive }?.asString).orEmpty().take(7)

	private fun override(id: String): Path? = overrides?.get(id)?.takeIf { it.isJsonPrimitive }?.asString?.let {
		try {
			Path.of(it)
		} catch (_: InvalidPathException) {
			null
		}
	}

	companion object {
		fun normalize(url: String): String {
			var text = listOf("https://", "http://", "ssh://", "git://").fold(url) { all, prefix -> all.removePrefix(prefix) }
			text.indexOf('@').let { at -> if (at >= 0 && at < text.indexOf('/').let { if (it < 0) text.length else it }) text = text.substring(at + 1) }
			text.indexOf(':').let { at -> if (at >= 0 && at < text.indexOf('/').let { if (it < 0) text.length else it }) text = text.replaceRange(at, at + 1, "/") }
			return text.trimEnd('/').removeSuffix(".git").trimEnd('/').lowercase()
		}

		fun manifestIn(folder: Path): Path? = try {
			if (!folder.isDirectory()) null else folder.listDirectoryEntries("*.toast").filter { it.extension == "toast" && it.isRegularFile() }.minByOrNull { it.name }
		} catch (_: IOException) {
			null
		}

		fun manifest(toml: TomlText): Manifest {
			fun text(vararg path: String) = (toml[path.toList()] as? String).orEmpty()
			return Manifest(
				text("id"), text("name"), text("namespace"), (toml[listOf("version")] as? List<*>)?.filterIsInstance<Long>().orEmpty(), text("author"), text("Metadata", "description"), text("Metadata", "icon"), text("Metadata", "color"),
				(toml[listOf("dependencies")] as? List<*>)?.filterIsInstance<String>().orEmpty().map(::Dependency), toml[listOf("Config", "order")] as? Long ?: 0, toml[listOf("Config", "after_dependencies")] == true,
			)
		}

		fun manifest(project: Project, file: Path): Manifest? = try {
			file.readText().replace("\r\n", "\n").let { text -> ReadAction.compute<Manifest, RuntimeException> { manifest(TomlText.parse(project, text)) } }
		} catch (_: IOException) {
			null
		}
	}
}
