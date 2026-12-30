package es.nullptr.toast.lua

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.fileEditor.impl.LoadTextUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import es.nullptr.toast.project.ToastProject
import es.nullptr.toast.reflect.ReflectDatabase
import es.nullptr.toast.sdk.ToastSdk

internal class Declared(val name: String, val shape: Shape, val isMethod: Boolean, val isStatic: Boolean, val source: String?, val offset: Int) {
	var file: VirtualFile? = null

	fun find(project: Project): OpenFileDescriptor? = source?.let { inCpp(project, it) } ?: file?.takeIf { it.isValid }?.let { OpenFileDescriptor(project, it, offset) }

	private fun inCpp(project: Project, source: String): OpenFileDescriptor? {
		val match = SOURCE.matchEntire(source) ?: return null
		val header = LocalFileSystem.getInstance().findFileByPath(match.groupValues[1].let { if (it.getOrNull(2) == ':') it.drop(1) else it }) ?: return null
		val text = LoadTextUtil.loadText(header)
		var line = 0
		repeat(match.groupValues[2].toInt() - 1) { line = text.indexOf('\n', line).takeIf { it >= 0 }?.plus(1) ?: return OpenFileDescriptor(project, header, 0) }
		val end = text.indexOf('\n', line).let { if (it < 0) text.length else it }
		val at = Regex("\\b(?:m_)?${Regex.escape(name)}\\b").find(text.subSequence(line, end))?.range?.first ?: 0
		return OpenFileDescriptor(project, header, line + at)
	}

	private companion object {
		val SOURCE = Regex("file://(/.*?):(\\d+)(?::\\d+)?")
	}
}

internal class Operator(val name: String, val with: Shape?, val result: Shape)

internal class DeclaredClass(val name: String, var parameters: List<String> = emptyList(), var bases: List<String> = emptyList()) {
	var place: Declared? = null
	val members = LinkedHashMap<String, Declared>()
	val operators = ArrayList<Operator>()

	fun add(other: DeclaredClass) {
		if (parameters.isEmpty()) parameters = other.parameters
		bases = (bases + other.bases).distinct()
		if (place == null || place?.source == null && other.place?.source != null) place = other.place
		for ((name, member) in other.members) if (members[name].let { it == null || it.source == null && member.source != null }) members[name] = member
		operators += other.operators
	}
}

internal class Notes {
	var type: Shape? = null
	var className: String? = null
	var enumName: String? = null
	var source: String? = null
	val parameters = LinkedHashMap<String, Shape>()
	val returns = ArrayList<Shape>()
	val generics = LinkedHashMap<String, Shape?>()

	fun function(names: List<String>) = Shape.Function(names.map { it to (parameters[it] ?: ANY) }, returns.toList(), generics.toMap())

	fun read(line: String, tag: String, at: Int) {
		when (tag) {
			"type" -> type = ShapeReader(line, at).read()
			"enum" -> enumName = line.substring(at).trim()
			"source" -> source = line.substring(at).trim()
			"param" -> NAMED.matchAt(line, at)?.let { match -> ShapeReader(line, match.range.last + 1).read()?.let { parameters[match.groupValues[1]] = it } }
			"generic" -> for (each in line.substring(at).split(',')) GENERIC.find(each)?.let { generics[it.groupValues[1]] = it.groups[2]?.value?.let(Shape::parse) }
			"return" -> {
				val reader = ShapeReader(line, at)
				do {
					returns += reader.read() ?: return
					val more = MORE.matchAt(line, reader.at) ?: return
					reader.at = more.range.last + 1
				} while (true)
			}
		}
	}

	companion object {
		private val ANY = Shape.Named("any")
		private val GENERIC = Regex("(\\w+)(?:\\s*:\\s*(\\S+))?")
		private val MORE = Regex("\\s*,\\s*")
		val NAMED = Regex("(\\w+|\\.\\.\\.)\\??[ \\t]+")
		val TAG = Regex("^[ \\t]*---[ \\t]*@(\\w+)[ \\t]*")

		fun above(text: CharSequence, offset: Int): Notes {
			val notes = Notes()
			var end = text.lastIndexOf('\n', offset - 1)
			while (end > 0) {
				val start = text.lastIndexOf('\n', end - 1) + 1
				val line = text.subSequence(start, end).toString()
				if (!line.trimStart().startsWith("--")) break
				TAG.find(line)?.let { tag ->
					val returns = notes.returns.toList()
					notes.returns.clear()
					notes.read(line, tag.groupValues[1], tag.range.last + 1)
					notes.returns += returns
				}
				end = start - 1
			}
			return notes
		}
	}
}

internal class LuaNotes(text: CharSequence) {
	val classes = LinkedHashMap<String, DeclaredClass>()
	val globals = LinkedHashMap<String, Declared>()
	val tables = HashMap<String, String>()
	val aliases = HashMap<String, Shape>()

	private val locals = HashSet<String>()
	private var notes = Notes()
	private var current: DeclaredClass? = null

	private var values: DeclaredClass? = null

	private var where: String? = null

	val moved = HashSet<String>()

	init {
		val lines = BLOCK.replace(text) { match -> match.value.map { if (it == '\n') '\n' else ' ' }.joinToString("") }.lineSequence()
		var at = 0
		for (line in lines) {
			line(line, at)
			at += line.length + 1
		}
	}

	fun isIn(file: VirtualFile?) {
		for (type in classes.values) (type.members.values + listOfNotNull(type.place)).forEach { it.file = file }
		globals.values.forEach { it.file = file }
	}

	private fun line(line: String, start: Int) {
		val trimmed = line.trim()
		values?.let { enum ->
			if (trimmed.startsWith("}")) values = null
			else VALUE.find(line)?.let { value(enum, it, start) }
			return
		}
		if (trimmed.startsWith("--")) {
			val tag = Notes.TAG.find(line)
			if (tag == null) WHERE.find(line)?.let { where = it.groupValues[1] } else tag(line, tag.groupValues[1], tag.range.last + 1, start)
			return
		}
		if (trimmed.isNotEmpty()) FUNCTION.find(line)?.let { function(it, start) } ?: ASSIGNED.find(line)?.let { assignment(line, it, start) }
		notes = Notes()
		current = null
		where = null
	}

	private fun value(enum: DeclaredClass, match: MatchResult, start: Int) {
		enum.members.putIfAbsent(match.groupValues[1], Declared(match.groupValues[1], Shape.INTEGER, false, false, null, start + match.groups[1]!!.range.first))
	}

	private fun tag(line: String, tag: String, at: Int, start: Int) {
		when (tag) {
			"class" -> {
				val match = CLASS.matchAt(line, at) ?: return
				val name = match.groupValues[1]
				val bases = match.groupValues[3].split(',').mapNotNull { BASE.find(it)?.value }
				notes.className = name
				current = classes.getOrPut(name) { DeclaredClass(name) }.also {
					it.add(DeclaredClass(name, match.groupValues[2].split(',').map(String::trim).filter(String::isNotEmpty), bases))
					if (it.place == null) it.place = Declared(name, Shape.Named(name), false, false, notes.source, start + match.groups[1]!!.range.first)
				}
				notes.source = null
			}
			"field" -> {
				val match = FIELD.matchAt(line, at) ?: return
				val shape = ShapeReader(line, match.range.last + 1).read() ?: Shape.Named("any")
				current?.members?.putIfAbsent(match.groupValues[1], Declared(match.groupValues[1], shape, shape is Shape.Function, false, notes.source, start + match.groups[1]!!.range.first))
				notes.source = null
			}
			"operator" -> {
				val match = OPERATOR.matchAt(line, at) ?: return
				current?.operators?.add(Operator(match.groupValues[1], match.groups[2]?.value?.let(Shape::parse), Shape.parse(match.groupValues[3]) ?: return))
			}
			"alias" -> {
				val match = Notes.NAMED.matchAt(line, at) ?: return
				aliases[match.groupValues[1]] = ShapeReader(line, match.range.last + 1).read() ?: return
			}
			else -> notes.read(line, tag, at)
		}
	}

	private fun function(match: MatchResult, start: Int) {
		val path = match.groupValues[1]
		val isMethod = ':' in path
		val name = path.substringAfterLast(if (isMethod) ':' else '.')
		val owner = path.removeSuffix(name).dropLast(1)
		val names = match.groupValues[2].split(',').map(String::trim).filter(String::isNotEmpty)
		val declared = Declared(name, notes.function(names), isMethod, !isMethod, notes.source, start + match.groups[1]!!.range.last + 1 - name.length)
		tables[owner]?.let { classes[it]?.members?.put(name, declared) }
		if (owner !in locals) globals.putIfAbsent(path.replace(':', '.'), declared)
	}

	private fun assignment(line: String, match: MatchResult, start: Int) {
		val path = match.groupValues[2]
		val name = path.substringAfterLast('.')
		val offset = start + match.groups[2]!!.range.last + 1 - name.length
		val type = notes.type
		if (notes.enumName != null) {
			val enum = classes.getOrPut("$path{}") { DeclaredClass("$path{}") }
			where?.let { moved += it.substringBeforeLast('.') }
			for (each in listOfNotNull(path, where)) globals.putIfAbsent(each, Declared(each.substringAfterLast('.'), Shape.Named(enum.name), false, true, notes.source, offset))
			val open = line.indexOf('{')
			if (open >= 0) for (each in VALUES.findAll(line, open)) value(enum, each, start)
			if (open >= 0 && '}' !in line) values = enum
			return
		}
		val isLocal = match.groups[1] != null
		if (isLocal) locals += path
		if (type == null) notes.className?.let { tables[path] = it }
		val owner = tables[path.substringBeforeLast('.', "")]
		if (owner != null) {
			if (type != null) classes[owner]?.members?.put(name, Declared(name, type, false, false, notes.source, offset))
		} else if (!isLocal) globals.putIfAbsent(path, Declared(name, type ?: Shape.Global(path), false, true, notes.source, offset))
	}

	private companion object {
		val BLOCK = Regex("--\\[(=*)\\[.*?]\\1]", RegexOption.DOT_MATCHES_ALL)
		val CLASS = Regex("(?:\\([^)]*\\)[ \\t]*)?([\\w.]+)[ \\t]*(?:<([^>]*)>)?[ \\t]*(?::[ \\t]*(.*))?")
		val BASE = Regex("[\\w.]+")
		val FIELD = Regex("(?:(?:public|private|protected|package)[ \\t]+)?(\\w+)\\??[ \\t]+")
		val OPERATOR = Regex("(\\w+)(?:\\(([^)]*)\\))?[ \\t]*:[ \\t]*(.*)")
		val FUNCTION = Regex("^[ \\t]*(?:local[ \\t]+)?function[ \\t]+([\\w.:]+)[ \\t]*\\(([^)]*)\\)?")
		val ASSIGNED = Regex("^[ \\t]*(local[ \\t]+)?([A-Za-z_][\\w.]*)[ \\t]*=(?!=)")
		val VALUE = Regex("^[ \\t]*(\\w+)[ \\t]*=")
		val VALUES = Regex("(\\w+)[ \\t]*=")
		val WHERE = Regex("\\bvalues are in `(\\w+\\.\\w+)`")
	}
}

@Service(Service.Level.PROJECT)
internal class Declarations(private val project: Project) {
	class State(val classes: Map<String, DeclaredClass>, val globals: Map<String, Declared>, val tables: Map<String, String>, val aliases: Map<String, Shape>, val moved: Set<String>) {
		val spaces: Set<String> = globals.keys.flatMapTo(HashSet()) { path -> generateSequence(path.substringBeforeLast('.', "")) { it.substringBeforeLast('.', "") }.takeWhile(String::isNotEmpty) }
	}

	@Volatile private var state = State(emptyMap(), emptyMap(), emptyMap(), emptyMap(), emptySet())
	@Volatile private var checked = -1L
	private var stamps: Map<VirtualFile, Long> = emptyMap()
	private val read = HashMap<VirtualFile, Pair<Long, LuaNotes>>()

	fun get(): State {
		val now = VirtualFileManager.getInstance().modificationCount
		if (checked == now || ApplicationManager.getApplication().isDispatchThread) return state
		synchronized(this) {
			val found = files().associateWith { it.modificationStamp }
			if (found != stamps) {
				state = merge(found)
				stamps = found
			}
			checked = now
			return state
		}
	}

	private fun files(): List<VirtualFile> {
		val dir = ToastProject.of(project).dir ?: return emptyList()
		fun lua(folder: VirtualFile?) = folder?.takeIf { it.isValid && it.isDirectory }?.children.orEmpty().filter { !it.isDirectory && it.extension == "lua" }.sortedBy { it.name }
		lua(dir.findFileByRelativePath(".toast/lua")).let { if (it.isNotEmpty()) return it }
		val extensions = dir.findFileByRelativePath(".toast/cache/extensions")?.children.orEmpty().sortedBy { it.name }
		val declared = listOf("lib/lua", "lib/out/lua", "assets/lua", "out/lua").map { dir.findFileByRelativePath(it) } + extensions.flatMap { extension -> listOf("out/lua", "out/assets/lua").map { extension.findFileByRelativePath(it) } }
		return (listOf(engine()) + declared).flatMap(::lua).filter { it.name.endsWith(".d.lua") }
	}

	private fun engine(): VirtualFile? {
		val folder = ToastSdk.folder(project)?.resolve("assets/lua") ?: return null
		val files = LocalFileSystem.getInstance()
		return files.findFileByNioFile(folder) ?: null.also { ApplicationManager.getApplication().executeOnPooledThread { files.refreshAndFindFileByNioFile(folder)?.children } }
	}

	private fun merge(files: Map<VirtualFile, Long>): State {
		val classes = LinkedHashMap<String, DeclaredClass>()
		val globals = LinkedHashMap<String, Declared>()
		val tables = HashMap<String, String>()
		val aliases = HashMap<String, Shape>()
		val moved = HashSet<String>()
		read.keys.retainAll(files.keys)
		for ((file, stamp) in files) {
			val notes = read[file]?.takeIf { it.first == stamp }?.second ?: LuaNotes(LoadTextUtil.loadText(file)).also { notes ->
				notes.isIn(file)
				read[file] = stamp to notes
			}
			for ((name, type) in notes.classes) classes.getOrPut(name) { DeclaredClass(name) }.add(type)
			for ((path, global) in notes.globals) if (globals[path].let { it == null || it.shape is Shape.Global && global.shape !is Shape.Global }) globals[path] = global
			tables += notes.tables
			aliases += notes.aliases
			moved += notes.moved
		}
		return State(classes, globals, tables, aliases, moved)
	}

	companion object {
		fun of(project: Project): Declarations = project.service()
	}
}

class DeclarationsActivity : ProjectActivity {
	override suspend fun execute(project: Project) {
		readAction {
			if (ToastProject.of(project).manifest == null) return@readAction
			Declarations.of(project).get()
			ReflectDatabase.of(project).types
		}
	}
}
