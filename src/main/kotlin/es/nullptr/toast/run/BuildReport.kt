package es.nullptr.toast.run

import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import com.intellij.build.BuildDescriptor
import com.intellij.build.BuildProgressListener
import com.intellij.build.BuildViewManager
import com.intellij.build.DefaultBuildDescriptor
import com.intellij.build.FilePosition
import com.intellij.build.events.MessageEvent
import com.intellij.build.progress.BuildProgress
import com.intellij.build.progress.BuildProgressDescriptor
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import java.nio.file.InvalidPathException
import java.nio.file.Path

class BuildReport(private val root: BuildProgress<BuildProgressDescriptor>, private val listener: BuildProgressListener) {
	inner class Step(private val row: WaitingRow, folders: List<Path>) {
		private val compiler = CompilerOutput(folders)
		private var isOpen = true
		private var hasErrors = false

		fun begin() = row.begin()

		fun line(text: String) {
			begin()
			val clean = CompilerOutput.clean(text)
			row.output(clean + "\n")
			compiler.line(clean)?.let(::show)
		}

		fun error(text: String) {
			hasErrors = true
			row.message(text, text, MessageEvent.Kind.ERROR, null)
		}

		private fun show(message: CompilerMessage) {
			val kind = if (message.kind == CompilerMessage.Kind.ERROR) MessageEvent.Kind.ERROR else MessageEvent.Kind.WARNING
			if (kind == MessageEvent.Kind.ERROR) hasErrors = true
			row.message(message.text, message.details, kind, message.path?.let { FilePosition(it, maxOf(message.line - 1, 0), maxOf(message.column - 1, 0)) })
		}

		fun fail(why: String) = close {
			hasFailed = true
			if (!hasErrors) error(why)
			row.fail()
		}

		fun finish() = close { row.finish() }
		fun cancel() = close { row.cancel() }

		private fun close(how: () -> Unit) {
			if (!isOpen) return
			isOpen = false
			compiler.end()?.let(::show)
			how()
		}
	}

	private class Extension(val name: String, val folder: Path?)

	private val extensions = HashMap<String, Extension>()
	private val steps = LinkedHashMap<String, Step>()
	private var reload: Step? = null
	private var building: Step? = null
	private var isReloading = false
	private var hasFailed = false

	fun step(title: String, folders: List<Path>) = waiting(title, folders).apply { begin() }

	private fun waiting(title: String, folders: List<Path>) = Step(WaitingRow(listener, root.id, title), folders)

	fun message(params: JsonObject) {
		for (each in params.getAsJsonArray("extensions") ?: emptyList()) {
			val extension = each as? JsonObject ?: continue
			val folder = try {
				extension.text("folder").ifEmpty { null }?.let(Path::of)
			} catch (_: InvalidPathException) {
				null
			}
			extensions[extension.text("id")] = Extension(extension.text("name"), folder)
			extension(extension.text("id"))
		}
		if (steps.isNotEmpty()) reload()
		for (each in params.getAsJsonArray("events") ?: emptyList()) (each as? JsonObject)?.let { event(it.text("extension"), it.text("stage"), it.text("message")) }
	}

	private fun extension(id: String) = steps.getOrPut(id) { extensions[id].let { waiting(it?.name ?: id, listOfNotNull(it?.folder)) } }

	private fun reload() = reload ?: waiting("Reload", emptyList()).also { reload = it }

	private fun event(id: String, stage: String, text: String) {
		when (stage) {
			"build" -> if (id.isNotEmpty()) {
				val step = extension(id)
				if (building != step) building?.finish()
				building = step
				step.line(text)
			}
			"unload", "load", "restore" -> {
				isReloading = true
				steps.values.forEach(Step::finish)
				reload().line(text)
			}
			"failed" -> (if (isReloading) reload else steps[id])?.fail(text)
		}
	}

	fun finish() {
		steps.values.forEach(Step::finish)
		reload?.finish()
		root.finish()
	}

	fun stop(why: String) {
		root.fail(System.currentTimeMillis(), why)
	}

	fun fail(why: String) {
		if (isReloading) reload?.fail(why)
		if (!hasFailed) root.message(why, why, MessageEvent.Kind.ERROR, null)
		steps.values.forEach(Step::cancel)
		reload?.cancel()
		stop(why)
	}

	fun cancel() {
		steps.values.forEach(Step::cancel)
		reload?.cancel()
		root.cancel()
	}

	companion object {
		const val SHOW_FINISHED = "build.toolwindow.show.successful.steps.selection.state"
		private const val SHOWN = "es.nullptr.toast.build.finished.shown"

		fun showFinished(properties: PropertiesComponent = PropertiesComponent.getInstance()) {
			if (properties.getBoolean(SHOWN)) return
			properties.setValue(SHOWN, true)
			properties.setValue(SHOW_FINISHED, true)
		}

		fun start(project: Project, title: String, folder: String, vararg actions: AnAction): BuildReport {
			showFinished()
			val descriptor = DefaultBuildDescriptor(Any(), title, folder, System.currentTimeMillis()).withActions(*actions).apply {
				isActivateToolWindowWhenAdded = true
				isActivateToolWindowWhenFailed = true
			}
			val root = BuildViewManager.createBuildProgress(project)
			root.start(object : BuildProgressDescriptor {
				override fun getTitle() = title
				override fun getBuildDescriptor(): BuildDescriptor = descriptor
			})
			return BuildReport(root, project.service<BuildViewManager>())
		}

		private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.asString.orEmpty()
	}
}
