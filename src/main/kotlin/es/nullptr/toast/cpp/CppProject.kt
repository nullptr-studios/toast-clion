package es.nullptr.toast.cpp

import com.intellij.execution.ExecutionException
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.execution.process.ProcessOutput
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.ide.util.PropertiesComponent
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUiKind
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.readAction
import com.intellij.openapi.externalSystem.settings.AbstractExternalSystemLocalSettings
import com.intellij.openapi.externalSystem.service.project.manage.ExternalProjectsManagerImpl
import com.intellij.openapi.externalSystem.importing.ImportSpecBuilder
import com.intellij.openapi.externalSystem.service.project.ProjectDataManager
import com.intellij.openapi.externalSystem.service.project.manage.ExternalProjectsManager
import com.intellij.openapi.externalSystem.util.ExternalSystemApiUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.ide.progress.withBackgroundProgress
import es.nullptr.toast.notify
import es.nullptr.toast.project.ToastProject
import es.nullptr.toast.run.Xmake
import es.nullptr.toast.sdk.ToastSdk
import es.nullptr.toast.view.EngineHeaders
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path

object CppProject {
	private const val LOADED = "es.nullptr.toast.cpp.loaded"
	private const val LOAD = "CompDB.LoadMakefileProject"
	private const val DATABASE = "compile_commands.json"
	private val DIRECTORY = Regex("\"directory\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")

	fun folder(project: Project): VirtualFile? {
		val toast = ToastProject.of(project)
		return (if (toast.isGame) toast.lib else toast.dir)?.takeIf { it.findChild("xmake.lua") != null }
	}

	private fun settings(project: Project) = ExternalSystemApiUtil.getAllManagers().map { it.settingsProvider.`fun`(project) }

	private fun linked(project: Project): List<String> = settings(project).flatMap { each -> each.linkedProjectsSettings.mapNotNull { it.externalProjectPath } }

	internal fun isOwn(linked: String, folder: Path): Boolean = Path.of(linked).let { it == folder || it == folder.resolve(DATABASE) }

	fun isLoaded(project: Project): Boolean = linked(project).isNotEmpty()

	fun commands(folder: Path, extensions: List<Path> = emptyList(), isLost: Boolean = false, mode: String = XmakeProfile.MODE): List<List<String>> {
		val configure = (listOf("f", "-P", ".", "-y", "-m", mode) + if (extensions.isEmpty()) emptyList() else listOf("--toast_deps=" + extensions.joinToString(";")))
			.takeIf { isLost || !Files.isDirectory(folder.resolve(".xmake")) }
		return listOfNotNull(configure, listOf("project", "-P", ".", "-y", "-k", "compile_commands"))
	}

	internal fun isDead(database: Path): Boolean = try {
		database.fileName.toString() == DATABASE && (!Files.isRegularFile(database) || DIRECTORY.find(Files.readString(database))?.groupValues?.get(1)?.let { !Files.isDirectory(Path.of(it.replace("\\\\", "\\"))) } == true)
	} catch (_: IOException) {
		false
	} catch (_: InvalidPathException) {
		true
	}

	private fun plain(text: String) = text.replace("\\\\", "/").replace('\\', '/').lowercase()

	internal fun isLost(database: Path, extensions: List<Path>): Boolean = try {
		val text = if (extensions.isEmpty() || !Files.isRegularFile(database)) "" else plain(Files.readString(database))
		text.isNotEmpty() && extensions.any { plain(it.toString()) + "/" !in text }
	} catch (_: IOException) {
		false
	}

	private fun extensions(folder: Path): List<Path> = folder.parent?.let(EngineHeaders::built).orEmpty()

	internal fun isFor(database: Path, sdk: Path): Boolean = try {
		plain(sdk.toString()).trimEnd('/') + "/" in plain(Files.readString(database))
	} catch (_: IOException) {
		false
	}

	suspend fun setUp(project: Project) {
		val folder = readAction { folder(project)?.takeIf { it.isInLocalFileSystem }?.toNioPath() } ?: return
		if (!TrustedProjects.isProjectTrusted(project) || ActionManager.getInstance().getAction(LOAD) == null) return
		OldCmake.close(project)
		val sdk = withContext(Dispatchers.IO) { Xmake.find()?.let { Xmake.sdk(project) } } ?: return
		val properties = PropertiesComponent.getInstance(project)
		val own = folder.resolve(DATABASE)
		val alive = withContext(Dispatchers.IO) { linked(project).filter { isOwn(it, folder) || !isDead(Path.of(it)) } }
		val hadDead = linked(project).size > alive.size
		val isOurs = alive.any { isOwn(it, folder) }
		if (isOurs || alive.isEmpty() && (hadDead || !properties.getBoolean(LOADED))) {
			withContext(Dispatchers.EDT) { XmakeProfile.stopUpdating(project) }
			if (!isOurs || withContext(Dispatchers.IO) { !isFor(own, sdk) || isLost(own, extensions(folder)) }) load(project)
			else if (forgetOthers(project)) reload(project, folder)
		}
		XmakeProfile.ensure(project, folder)
	}

	suspend fun refresh(project: Project) {
		val folder = readAction { folder(project)?.takeIf { it.isInLocalFileSystem }?.toNioPath() } ?: return
		if (!TrustedProjects.isProjectTrusted(project) || linked(project).none { isOwn(it, folder) }) return
		load(project)
		XmakeProfile.ensure(project, folder)
	}

	suspend fun load(project: Project, isNew: Boolean = false) {
		val folder = readAction { folder(project)?.toNioPath() } ?: return
		val problem = withBackgroundProgress(project, "Loading the C++ code") { write(project, folder, isNew) }
		if (problem != null) return notify(project, "The C++ code wasn't loaded", problem, NotificationType.ERROR)
		val own = folder.resolve(DATABASE)
		val file = withContext(Dispatchers.IO) { LocalFileSystem.getInstance().refreshAndFindFileByNioFile(own) }
			?: return notify(project, "The C++ code wasn't loaded", "xmake didn't write $DATABASE.", NotificationType.ERROR)
		PropertiesComponent.getInstance(project).setValue(LOADED, true)
		val dead = withContext(Dispatchers.IO) { linked(project).filter { !isOwn(it, folder) && isDead(Path.of(it)) } }
		withContext(Dispatchers.EDT) {
			for (path in dead) settings(project).forEach { it.unlinkExternalProject(path) }
		}
		val hadOthers = forgetOthers(project)
		withContext(Dispatchers.EDT) {
			if (isLoaded(project)) {
				if (hadOthers) reload(project, folder)
				return@withContext
			}
			val action = ActionManager.getInstance().getAction(LOAD) ?: return@withContext
			val context = SimpleDataContext.builder().add(CommonDataKeys.PROJECT, project).add(CommonDataKeys.VIRTUAL_FILE, file).add(CommonDataKeys.VIRTUAL_FILE_ARRAY, arrayOf(file)).build()
			ActionUtil.performAction(action, AnActionEvent.createEvent(context, action.templatePresentation.clone(), ActionPlaces.PROJECT_VIEW_POPUP, ActionUiKind.NONE, null))
		}
	}

	private suspend fun forgetOthers(project: Project): Boolean {
		val isReady = CompletableDeferred<Unit>()
		ExternalProjectsManager.getInstance(project).runWhenInitialized { isReady.complete(Unit) }
		isReady.await()
		return withContext(Dispatchers.EDT) {
			ExternalSystemApiUtil.getAllManagers().sumOf { manager ->
				val linked = manager.settingsProvider.`fun`(project).linkedProjectsSettings.mapNotNull { it.externalProjectPath }
				val others = ProjectDataManager.getInstance().getExternalProjectsData(project, manager.systemId)
					.filter { each -> each.externalProjectPath.let { path -> path.endsWith("/$DATABASE") && linked.none { FileUtil.pathsEqual(it, path) } } }
				for (each in others) {
					ExternalSystemApiUtil.getLocalSettings<AbstractExternalSystemLocalSettings<*>>(project, manager.systemId).forgetExternalProjects(setOf(each.externalProjectPath))
					ExternalProjectsManagerImpl.getInstance(project).forgetExternalProjectData(manager.systemId, each.externalProjectPath)
				}
				others.size
			} > 0
		}
	}

	private fun reload(project: Project, folder: Path) {
		for (manager in ExternalSystemApiUtil.getAllManagers()) for (each in manager.settingsProvider.`fun`(project).linkedProjectsSettings) {
			val path = each.externalProjectPath?.takeIf { isOwn(it, folder) } ?: continue
			ExternalProjectsManager.getInstance(project).refreshProject(path, ImportSpecBuilder(project, manager.systemId).build())
		}
	}

	private suspend fun write(project: Project, folder: Path, isNew: Boolean): String? = withContext(Dispatchers.IO) {
		val environment = ToastSdk.environment(Xmake.sdk(project))
		val extensions = extensions(folder)
		for (arguments in commands(folder, extensions, isNew || isLost(folder.resolve(DATABASE), extensions), XmakeProfile.mode(project))) {
			currentCoroutineContext().ensureActive()
			val command = GeneralCommandLine(listOf("xmake") + arguments).withWorkingDirectory(folder).withCharset(Charsets.UTF_8).withEnvironment("COLORTERM", "nocolor")
			command.withEnvironment(environment)
			val output = try {
				run(command)
			} catch (_: ExecutionException) {
				return@withContext "xmake didn't start. Install it, and restart CLion so that it finds it."
			}
			if (output.exitCode != 0) return@withContext problem(output)
		}
		null
	}

	private suspend fun run(command: GeneralCommandLine): ProcessOutput {
		val handler = CapturingProcessHandler(command)
		try {
			return runInterruptible { handler.runProcess() }
		} finally {
			if (!handler.isProcessTerminated) handler.destroyProcess()
		}
	}

	fun problem(output: ProcessOutput): String {
		val lines = (output.stdout + "\n" + output.stderr).replace(Regex("\u001B\\[[0-9;]*m"), "").lines().map { it.trim() }.filter { it.isNotEmpty() }
		return (lines.filter { it.startsWith("error:") }.ifEmpty { lines.takeLast(3) }).joinToString("\n").ifEmpty { "xmake stopped with code ${output.exitCode}." }
	}
}
