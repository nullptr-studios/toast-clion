package es.nullptr.toast.hierarchy

import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.fileEditor.impl.LoadTextUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import es.nullptr.toast.cpp.TickScanner
import es.nullptr.toast.debug.DebugSetup
import es.nullptr.toast.notify
import es.nullptr.toast.project.ToastProject
import es.nullptr.toast.reflect.ReflectDatabase
import es.nullptr.toast.sdk.ToastSdk
import es.nullptr.toast.view.EngineHeaders
import java.nio.file.Path

data class FunctionCall(val owner: String, val function: String) {
	val isScript: Boolean get() = "://" in owner

	val symbol: String get() = "$owner::$function"
}

data class NodeFunction(val name: String, val calls: List<FunctionCall>)

object NodeFunctions {
	private val LIFECYCLE = TickScanner.LIFECYCLE

	private val DEFINITION = Regex("^[ \\t]*(?:function[ \\t]+[A-Za-z_]\\w*[.:]([A-Za-z_]\\w*)[ \\t]*\\(|[A-Za-z_]\\w*\\.([A-Za-z_]\\w*)[ \\t]*=[ \\t]*function\\b)", RegexOption.MULTILINE)

	fun of(project: Project, type: String, scripts: List<String>): List<NodeFunction> {
		val calls = LinkedHashMap<String, MutableList<FunctionCall>>()
		fun add(owner: String, function: String) {
			calls.getOrPut(function, ::ArrayList).let { list -> FunctionCall(owner, function).let { if (it !in list) list += it } }
		}
		for (each in ReflectDatabase.of(project).chain(type).asReversed()) {
			for (hook in each.hooks) add(each.name, hook)
			for (method in each.methods) add(each.name, method.name)
		}
		for (script in scripts) {
			val file = ToastProject.of(project).fileOf(script) ?: continue
			for (function in inScript(LoadTextUtil.loadText(file)).keys) add(script, function)
		}
		val order = LIFECYCLE.withIndex().associate { it.value to it.index }
		return calls.map { (name, list) -> NodeFunction(name, list) }.sortedBy { order[it.name] ?: LIFECYCLE.size }
	}

	fun inScript(text: CharSequence): Map<String, Int> {
		val found = LinkedHashMap<String, Int>()
		for (match in DEFINITION.findAll(text)) {
			val name = match.groups[1] ?: match.groups[2] ?: continue
			found[name.value] = name.range.first
		}
		return found
	}

	fun find(project: Project, call: FunctionCall): OpenFileDescriptor? {
		if (call.isScript) {
			val file = ToastProject.of(project).fileOf(call.owner) ?: return null
			return OpenFileDescriptor(project, file, inScript(LoadTextUtil.loadText(file))[call.function] ?: 0)
		}
		val header = ReflectDatabase.of(project).type(call.owner)?.sourceFile?.ifEmpty { null } ?: return null
		val name = Regex.escape(call.function)
		val definition = Regex("\\b${Regex.escape(call.owner.substringAfterLast("::"))}\\s*::\\s*($name)\\s*\\(")
		val source = header.substringBeforeLast('.')
		for (root in sources(project)) {
			for (extension in listOf("cpp", "cc", "cxx")) at(project, root, "$source.$extension", definition)?.let { return it }
		}
		return sources(project).firstNotNullOfOrNull { at(project, it, header, Regex("\\b($name)\\s*\\(")) }
	}

	fun navigate(project: Project, call: FunctionCall, target: OpenFileDescriptor?) {
		if (target != null) target.navigate(true)
		else notify(project, "There's nothing to open", "The source of ${call.symbol} isn't in this project or its SDK.", NotificationType.INFORMATION)
	}

	fun declaration(project: Project, header: String, what: Regex): OpenFileDescriptor? = sources(project).firstNotNullOfOrNull { at(project, it, header, what) }

	private fun at(project: Project, root: VirtualFile, path: String, what: Regex): OpenFileDescriptor? {
		val file = root.findFileByRelativePath(path)?.takeIf { !it.isDirectory } ?: return null
		val match = what.find(LoadTextUtil.loadText(file)) ?: return null
		return OpenFileDescriptor(project, file, match.groups[1]!!.range.first)
	}

	private fun sources(project: Project): List<VirtualFile> {
		val toast = ToastProject.of(project)
		val dir = toast.dir ?: return emptyList()
		val dependencies = toast.info?.dependencies.orEmpty().filter { "://" !in it }.mapNotNull { runCatching { dir.findFileByRelativePath(it) }.getOrNull() }
		val downloaded = DebugSetup.game(project)?.let { game -> runCatching { EngineHeaders.built(Path.of(game)) }.getOrNull() }.orEmpty()
			.flatMap { out -> listOf(out.resolve("include"), out.resolveSibling("src")) }.mapNotNull(LocalFileSystem.getInstance()::findFileByNioFile)
		val folders = listOfNotNull(toast.lib) + dependencies + downloaded
		val include = ToastSdk.folder(project)?.resolve("include")
		val sdk = include?.let(LocalFileSystem.getInstance()::findFileByNioFile)
		if (sdk == null && include != null) ApplicationManager.getApplication().executeOnPooledThread { LocalFileSystem.getInstance().refreshAndFindFileByNioFile(include) }
		return folders.flatMap { listOfNotNull(it.findChild("src"), it, it.findChild("include")) } + listOfNotNull(sdk)
	}
}
