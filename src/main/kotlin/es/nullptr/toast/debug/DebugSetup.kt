package es.nullptr.toast.debug

import com.intellij.execution.ProgramRunnerUtil
import com.intellij.execution.RunManager
import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.readAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.xdebugger.XDebuggerManager
import es.nullptr.toast.project.FlatToml
import es.nullptr.toast.cpp.CppProject
import es.nullptr.toast.project.ToastProject
import es.nullptr.toast.reflect.ReflectDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText

object DebugSetup {
	private const val OFFERED = "es.nullptr.toast.configuration.offered"

	suspend fun offer(project: Project) {
		if (!PropertiesComponent.getInstance(project).getBoolean(OFFERED)) ensure(project)
	}

	suspend fun ensure(project: Project) {
		if (readAction { ToastProject.of(project).manifest } == null) return
		if (configurations(project).isEmpty()) add(project)
		PropertiesComponent.getInstance(project).setValue(OFFERED, true)
	}

	private fun configurations(project: Project) = RunManager.getInstance(project).getConfigurationSettingsList(ToastConfigurationType::class.java)

	private suspend fun add(project: Project): RunnerAndConfigurationSettings {
		val extension = readAction { ToastProject.of(project).let { toast -> toast.dir?.takeIf { !toast.isGame && it.isInLocalFileSystem }?.toNioPath() } }
		val game = extension?.let { withContext(Dispatchers.IO) { gamesUsing(it) } }?.singleOrNull()
		return withContext(Dispatchers.EDT) {
			configurations(project).firstOrNull()?.let { return@withContext it }
			val settings = ToastConfigurationType.create(project, "Toast Engine")
			(settings.configuration as ToastRunConfiguration).game = game?.toString().orEmpty()
			val manager = RunManager.getInstance(project)
			manager.addConfiguration(settings)
			if (manager.selectedConfiguration == null) manager.selectedConfiguration = settings
			settings
		}
	}

	fun gamesUsing(extension: Path): List<Path> = try {
		extension.parent?.listDirectoryEntries().orEmpty().sorted().filter { folder ->
			folder != extension && folder.isDirectory() && !Files.exists(folder.resolve("xmake.lua")) &&
				manifest(folder)?.strings("dependencies").orEmpty().any { resolves(folder, it, extension) }
		}
	} catch (_: IOException) {
		emptyList()
	}

	private fun resolves(folder: Path, dependency: String, extension: Path) = try {
		!dependency.contains("://") && folder.resolve(dependency).normalize() == extension.normalize()
	} catch (_: InvalidPathException) {
		false
	}

	fun manifest(folder: Path): FlatToml? = try {
		if (!folder.isDirectory()) null
		else folder.listDirectoryEntries("*.toast").sorted().filter { it.extension == "toast" && !it.isDirectory() }
			.firstNotNullOfOrNull { FlatToml.parse(it.readText())?.takeIf { toml -> toml.string("id") != null } }
	} catch (_: IOException) {
		null
	}

	fun game(project: Project): String? {
		val manager = RunManager.getInstance(project)
		val selected = manager.selectedConfiguration?.configuration as? ToastRunConfiguration
		val configuration = selected ?: manager.getConfigurationSettingsList(ToastConfigurationType::class.java).firstOrNull()?.configuration as? ToastRunConfiguration
		return (configuration?.gameFolder() ?: project.basePath)?.takeIf { it.isNotEmpty() }
	}

	suspend fun attach(project: Project) {
		val settings = RunManager.getInstance(project).selectedConfiguration?.takeIf { it.configuration is ToastRunConfiguration } ?: configurations(project).firstOrNull() ?: add(project)
		withContext(Dispatchers.EDT) { if (!isAttached(project)) ProgramRunnerUtil.executeConfiguration(settings, DefaultDebugExecutor.getDebugExecutorInstance()) }
	}

	fun isAttached(project: Project): Boolean =
		XDebuggerManager.getInstance(project).debugSessions.any { it.runProfile is ToastRunConfiguration }
}

class DebugSetupActivity : ProjectActivity {
	override suspend fun execute(project: Project) {
		DebugSetup.offer(project)
		if (readAction { ToastProject.of(project).manifest } != null) withContext(Dispatchers.IO) { ReflectDatabase.of(project).types }
		CppProject.setUp(project)
	}
}
