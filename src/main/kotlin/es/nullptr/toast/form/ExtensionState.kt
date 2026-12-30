package es.nullptr.toast.form

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.IOException
import java.io.StringReader

object ExtensionState {
	private const val CACHE = ".toast/cache/"
	const val DISABLED = "${CACHE}extensions_disabled.json"
	const val FOLDERS = "${CACHE}extensions_overrides.json"
	const val LOCK = "${CACHE}extensions_lock.json"

	const val EDITOR = "com.nullptr.toast.editor"

	private val gson = GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create()

	fun parse(text: String): JsonElement? = try {
		val reader = JsonReader(StringReader(text))
		Gson().getAdapter(JsonElement::class.java).read(reader).takeIf { reader.peek() == JsonToken.END_DOCUMENT }
	} catch (_: IOException) {
		null
	} catch (_: JsonParseException) {
		null
	} catch (_: IllegalStateException) {
		null
	}

	fun isFine(disabled: String?, folders: String?): Boolean = (disabled.isNullOrBlank() || parse(disabled) is JsonArray) && (folders.isNullOrBlank() || parse(folders) is JsonObject)

	fun disabled(text: String?): Set<String> = (text?.let(::parse) as? JsonArray)?.mapNotNull { it.takeIf { it.isJsonPrimitive }?.asString }.orEmpty().toSet()

	fun setEnabled(text: String, id: String, isEnabled: Boolean): String? {
		val ids = (if (text.isBlank()) JsonArray() else parse(text) as? JsonArray) ?: return null
		if (isEnabled == (id !in disabled(text))) return text
		val new = JsonArray()
		for (item in ids) if (!item.isJsonPrimitive || item.asString != id) new.add(item)
		if (!isEnabled) new.add(id)
		return write(new)
	}

	fun setFolder(text: String, id: String, folder: String?): String? {
		val all = (if (text.isBlank()) JsonObject() else parse(text) as? JsonObject) ?: return null
		if (folder == null && !all.has(id)) return text
		if (folder == null) all.remove(id) else all.addProperty(id, folder)
		return write(all)
	}

	private fun write(json: JsonElement) = gson.toJson(json) + "\n"
}