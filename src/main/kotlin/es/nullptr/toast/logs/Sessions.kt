package es.nullptr.toast.logs

import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.nameWithoutExtension

data class Session(val file: Path, val start: Long, val size: Long, val duration: Long, val isCrashed: Boolean)

object Sessions {
	private class Known(val size: Long, val changed: Long, val session: Session)

	private val known = ConcurrentHashMap<Path, Known>()
	private val NAME = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss")

	fun folder(env: (String) -> String? = System::getenv, isWindows: Boolean = com.intellij.openapi.util.SystemInfo.isWindows): Path? {
		fun path(name: String) = env(name)?.takeIf { it.isNotEmpty() }?.let {
			try {
				Path.of(it)
			} catch (_: InvalidPathException) {
				null
			}
		}
		val data = if (isWindows) path("APPDATA") else path("XDG_DATA_HOME") ?: path("HOME")?.resolve(".local/share")
		return data?.resolve("nullptr-studios/toast-engine/logs")
	}

	fun all(folder: Path? = folder(), limit: Int = Int.MAX_VALUE): List<Session> {
		val files = try {
			Files.newDirectoryStream(folder ?: return emptyList(), "*.csv").use { it.toList() }
		} catch (_: IOException) {
			return emptyList()
		}
		return files.mapNotNull { file ->
			try {
				val info = Files.readAttributes(file, BasicFileAttributes::class.java)
				if (info.isRegularFile) Triple(file, info, startOf(file) ?: info.lastModifiedTime().toMillis()) else null
			} catch (_: IOException) {
				null
			}
		}.sortedByDescending { it.third }.take(limit).map { (file, info, start) ->
			val changed = info.lastModifiedTime().toMillis()
			known[file]?.takeIf { it.size == info.size() && it.changed == changed }?.session ?: read(file, start, info.size()).also { known[file] = Known(info.size(), changed, it) }
		}
	}

	private fun read(file: Path, start: Long, size: Long): Session {
		val (first, last) = try {
			LogCsv.ends(file)
		} catch (_: IOException) {
			null to null
		}
		return Session(file, start, size, if (first == null || last == null) 0 else maxOf(last.nanos - first.nanos, 0) / 1_000_000, last?.message?.contains("connection lost", true) == true)
	}

	private fun startOf(file: Path): Long? = try {
		LocalDateTime.parse(file.nameWithoutExtension.take(19), NAME).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
	} catch (_: DateTimeParseException) {
		null
	}
}
