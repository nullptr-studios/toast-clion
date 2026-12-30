package es.nullptr.toast.reflect

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import es.nullptr.toast.sdk.ToastSdk
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries

data class ReflectedField(val name: String, val cppType: String, val fieldType: String, val isArray: Boolean, val attributes: Map<String, List<String>>, val default: String?) {
	val fileType: String get() = (if (isArray) "array_" else "") + (FILE_TYPES[fieldType] ?: fieldType.removeSuffix("_t"))

	val nodeType: String? get() = BOX.find(cppType)?.groupValues?.get(1)

	val assetType: String? get() = HANDLE.find(cppType)?.groupValues?.get(1)

	private companion object {
		val FILE_TYPES = mapOf("quaternion_t" to "quat")
		val BOX = Regex("\\bBox<\\s*([\\w:]+)\\s*>")
		val HANDLE = Regex("\\bHandle<\\s*([\\w:]+)\\s*>")
	}
}

data class ReflectedGroup(val name: String, val fields: List<ReflectedField>, val subgroups: List<ReflectedGroup>)

data class ReflectedMethod(val name: String, val parameters: List<String>, val returnType: String)

data class NodeType(
	val name: String, val parent: String?, val attributes: Map<String, List<String>>, val fields: List<ReflectedField>, val rootFields: List<ReflectedField>,
	val groups: List<ReflectedGroup>, val methods: List<ReflectedMethod>, val signals: List<String>, val hooks: Set<String>, val sourceFile: String, val isInterface: Boolean,
	val signalTypes: Map<String, List<String>> = emptyMap(),
)

data class AssetLook(val icon: String, val color: String)

@Service(Service.Level.PROJECT)
class ReflectDatabase(private val project: Project) {
	private class State(
		val stamp: Map<Path, FileTime>, val types: Map<String, NodeType>, val assets: Map<String, String>, val events: Map<String, String>,
		val tables: Set<String>, val eventFields: Map<String, List<String>>, val looks: Map<String, AssetLook>, val extensions: Map<String, String>,
		val assetSources: Map<String, String>,
	) {
		private val byName: Map<String, NodeType?> = types.values.groupBy { it.name.substringAfterLast("::") }.mapValues { it.value.singleOrNull() }

		fun type(name: String): NodeType? = types[name] ?: if (name.startsWith("toast::")) byName[name.removePrefix("toast::")] else null

		fun chain(name: String): List<NodeType> = generateSequence(type(name)) { it.parent?.let(::type) }.take(64).toList()
	}

	@Volatile private var state = State(emptyMap(), emptyMap(), emptyMap(), emptyMap(), emptySet(), emptyMap(), emptyMap(), emptyMap(), emptyMap())
	@Volatile private var checked = 0L

	val types: Map<String, NodeType> get() = current().types

	val events: Map<String, String> get() = current().events

	val eventFields: Map<String, List<String>> get() = current().eventFields

	fun type(name: String): NodeType? = current().type(name)

	fun chain(name: String): List<NodeType> = current().chain(name)

	fun known(name: String): List<NodeType> = state.chain(name)

	fun snapshot(): Map<String, NodeType> = if (ApplicationManager.getApplication().isDispatchThread) state.types else types

	fun knownAssets(): Map<String, String> = if (ApplicationManager.getApplication().isDispatchThread) state.assetSources else current().assetSources

	fun knownEvents(): Map<String, List<String>> = if (ApplicationManager.getApplication().isDispatchThread) state.eventFields else eventFields

	fun isA(name: String, base: String): Boolean = chain(name).any { it.name == base }

	fun assetType(cppType: String): String {
		val name = cppType.substringAfterLast("::")
		return current().assets[cppType] ?: BUILT_IN[name] ?: name.lowercase()
	}

	fun isData(assetType: String): Boolean = assetType == "data" || assetType in current().tables

	fun look(assetType: String): AssetLook? = current().looks[assetType]

	fun assetTypeOf(file: String): String? = current().extensions.let { types -> file.indices.filter { file[it] == '.' }.firstNotNullOfOrNull { types[file.substring(it).lowercase()] } }

	private fun files(): List<Path> {
		val base = project.basePath?.let { folder(it) }
		val own = try {
			base?.resolve(".toast/cache/extensions")?.takeIf { it.isDirectory() }?.listDirectoryEntries().orEmpty().map { it.resolve("out/reflect.json") }
		} catch (_: IOException) {
			emptyList()
		}
		return listOfNotNull(ToastSdk.folder(project)?.resolve("reflect/engine.json")) + own
	}

	private fun current(): State {
		val now = System.nanoTime()
		if (checked != 0L && now - checked < RECHECK) return state
		val stamp = LinkedHashMap<Path, FileTime>()
		for (file in files()) try {
			stamp[file] = Files.getLastModifiedTime(file)
		} catch (_: IOException) {
		}
		if (stamp != state.stamp) state = read(stamp)
		checked = now
		return state
	}

	private fun read(stamp: Map<Path, FileTime>): State {
		val types = HashMap<String, NodeType>()
		val assets = HashMap<String, String>()
		val tables = HashSet<String>()
		val events = HashMap<String, String>()
		val eventFields = HashMap<String, List<String>>()
		val looks = HashMap<String, AssetLook>()
		val extensions = HashMap<String, String>()
		val assetSources = HashMap<String, String>()
		for (file in stamp.entries.sortedBy { it.value }.map { it.key }) try {
			val json = JsonParser.parseString(Files.readString(file)).asJsonObject
			for (each in json.array("nodes")) node(each.asJsonObject).let { types[it.name] = it }
			for (each in json.array("assets")) with(each.asJsonObject) {
				assets[full(this)] = text("type").orEmpty()
				assetSources[full(this)] = text("source_file").orEmpty()
				val type = text("type").orEmpty()
				if (text("loader").orEmpty().endsWith("toml")) tables += type
				text("icon")?.ifEmpty { null }?.let { looks[type] = AssetLook(it, text("color").orEmpty()) }
				for (extension in array("extensions")) extensions[extension.asString.lowercase()] = type
			}
			for (each in json.array("events")) with(each.asJsonObject) {
				val name = text("name") ?: return@with
				if (text("namespace") == "_detail") return@with
				events[name] = text("source_file").orEmpty()
				eventFields[name] = array("fields").mapNotNull { it.asJsonObject.text("name") }
			}
		} catch (e: Exception) {
			if (e !is IOException && e !is RuntimeException) throw e
			logger<ReflectDatabase>().info("Can't read $file", e)
		}
		return State(stamp, types, assets, events, tables, eventFields, looks, extensions, assetSources)
	}

	companion object {
		private const val RECHECK = 2_000_000_000L
		private val BUILT_IN = mapOf("Prefab" to "node")

		fun of(project: Project): ReflectDatabase = project.service()

		private fun folder(path: String): Path? = try {
			Path.of(path)
		} catch (_: InvalidPathException) {
			null
		}

		private fun JsonObject.text(key: String): String? = get(key)?.takeIf { it.isJsonPrimitive }?.asString
		private fun JsonObject.array(key: String): List<JsonElement> = get(key)?.takeIf { it.isJsonArray }?.asJsonArray?.toList().orEmpty()
		private fun JsonObject.attributes(): Map<String, List<String>> =
			get("attributes")?.takeIf { it.isJsonObject }?.asJsonObject?.entrySet().orEmpty().associate { (name, args) -> name to if (args.isJsonArray) args.asJsonArray.map { it.asString } else emptyList() }

		private fun full(json: JsonObject) = listOfNotNull(json.text("namespace")?.ifEmpty { null }, json.text("name")).joinToString("::")

		private fun field(json: JsonElement) = with(json.asJsonObject) {
			ReflectedField(text("name").orEmpty(), text("typename").orEmpty(), text("field_type").orEmpty(), get("is_array")?.asBoolean == true, attributes(), text("default"))
		}

		private fun group(json: JsonElement): ReflectedGroup = with(json.asJsonObject) {
			ReflectedGroup(text("name").orEmpty(), array("fields").map(::field), array("subgroups").map(::group))
		}

		private fun camel(name: String) = name.split('_').mapIndexed { i, part -> if (i == 0) part else part.replaceFirstChar(Char::uppercase) }.joinToString("")

		private fun node(json: JsonObject): NodeType {
			val own = full(json)
			val parent = json.get("parent")?.takeIf { it.isJsonObject }?.asJsonObject?.let { if (it.text("namespace") == null && own != "toast::Node") "toast::" + it.text("name") else full(it) }
			return NodeType(own, parent, json.attributes(), json.array("fields").map(::field), json.array("global_fields").map(::field), json.array("groups").map(::group),
				json.array("methods").map { method ->
					with(method.asJsonObject) {
						ReflectedMethod(text("name").orEmpty(), array("parameters").map { it.asJsonObject.text("type").orEmpty() }, text("return_type").orEmpty())
					}
				},
				json.array("signals").map { it.asJsonObject.text("name").orEmpty() },
				json.get("tick_functions")?.asJsonObject?.entrySet().orEmpty().filter { it.value.asBoolean }.map { camel(it.key) }.toSet(),
				json.text("source_file").orEmpty(), json.get("is_interface")?.asBoolean == true,
				json.array("signals").associate { signal -> with(signal.asJsonObject) { text("name").orEmpty() to array("arguments").map { it.asString } } })
		}
	}
}
