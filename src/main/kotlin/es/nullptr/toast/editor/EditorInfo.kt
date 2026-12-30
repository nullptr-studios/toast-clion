package es.nullptr.toast.editor

import com.google.gson.JsonParser
import com.google.gson.JsonSyntaxException
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path

data class EditorInfo(val pid: Long, val port: Int, val token: String, val sdk: String?) {
	val isAlive: Boolean get() = ProcessHandle.of(pid).map { it.isAlive }.orElse(false)

	companion object {
		const val VERSION = 1

		fun fileOf(project: String): Path = Path.of(project, ".toast", "cache", "ide.json")

		fun read(project: String): EditorInfo? = try {
			val json = JsonParser.parseString(Files.readString(fileOf(project))).asJsonObject
			EditorInfo(json["pid"].asLong, json["port"].asInt, json["token"].asString, json["sdk"]?.asString)
				.takeIf { json["version"].asInt == VERSION && it.isAlive }
		} catch (_: IOException) {
			null
		} catch (_: InvalidPathException) {
			null
		} catch (_: JsonSyntaxException) {
			null
		} catch (_: RuntimeException) {
			null
		}
	}
}
