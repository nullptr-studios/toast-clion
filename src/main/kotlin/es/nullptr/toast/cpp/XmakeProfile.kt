package es.nullptr.toast.cpp

import com.intellij.execution.ExecutionTargetManager
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.application.EDT
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.io.FileUtil
import es.nullptr.toast.run.Xmake
import es.nullptr.toast.view.EngineHeaders
import io.xmake.project.directory.XMakeProjectDirectoryState
import io.xmake.project.directory.xmakeProjectDirectories
import io.xmake.project.profile.XMakeBuildProfile
import io.xmake.project.profile.xmakeBuildProfiles
import io.xmake.project.toolkit.Toolkit
import io.xmake.project.toolkit.ToolkitManager
import io.xmake.project.xmakeSettings
import io.xmake.run.target.XMakeBuildProfileExecutionTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.time.Duration.Companion.seconds

object XmakeProfile {
	const val MODE = "releasedbg"
	private const val STOPPED = "es.nullptr.toast.cpp.xmake"
	private const val LAST = "es.nullptr.toast.cpp.mode"
	private const val ADDED = "es.nullptr.toast.cpp.modes"
	private val EXTENSIONS = Regex("\\s*(?:\"--toast_deps=[^\"]*\"|--toast_deps=\\S*)\\s*")
	private val DECLARED = Regex("[\"']mode\\.(\\w+)[\"']")

	suspend fun ensure(project: Project, folder: Path) {
		try {
			val toolkits = ToolkitManager.getInstance()
			val toolkit = withContext(Dispatchers.IO) {
				toolkits.registeredToolkits(project).firstOrNull { it.isAvailable } ?: found(project)?.let { toolkits.register(it.id, project) }
			} ?: return
			val directories = project.xmakeProjectDirectories
			val needsFolder = withContext(Dispatchers.IO) { !directories.hasDirectorySource() }
			val extensions = withContext(Dispatchers.IO) { folder.parent?.let(EngineHeaders::built).orEmpty().map { folder.relativize(it).invariantSeparatorsPathString } }
			val properties = PropertiesComponent.getInstance(project)
			val modes = if (properties.getBoolean(ADDED)) emptyList() else withContext(Dispatchers.IO) { modes(Files.readString(folder.resolve("xmake.lua"))) }
			withContext(Dispatchers.EDT) {
				if (needsFolder) directories.replaceState(XMakeProjectDirectoryState(folder.toString(), mutableListOf()))
				val profiles = project.xmakeBuildProfiles
				val before = profiles.profiles
				val after = adjusted(before, toolkit.id, modes) { toolkits.isRegistered(it) }.map { it.copy(configureArguments = withExtensions(it.configureArguments, extensions)) }
				if (after != before) profiles.replaceProfiles(after)
				properties.setValue(ADDED, true)
			}
		} catch (e: CancellationException) {
			throw e
		} catch (e: IOException) {
			logger<XmakeProfile>().warn("Can't read xmake.lua", e)
		} catch (e: RuntimeException) {
			logger<XmakeProfile>().warn("Can't set up the XMake plugin", e)
		}
	}

	fun mode(project: Project): String = PropertiesComponent.getInstance(project).getValue(LAST, MODE)

	internal fun changeMode(project: Project): Boolean {
		val id = (ExecutionTargetManager.getActiveTarget(project) as? XMakeBuildProfileExecutionTarget)?.profileId ?: return false
		val mode = project.xmakeBuildProfiles.findProfile(id)?.buildMode ?: return false
		if (mode == mode(project)) return false
		PropertiesComponent.getInstance(project).setValue(LAST, mode, MODE)
		return true
	}

	fun stopUpdating(project: Project) {
		val properties = PropertiesComponent.getInstance(project)
		if (properties.getBoolean(STOPPED)) return
		properties.setValue(STOPPED, true)
		project.xmakeSettings.autoUpdateCompileCommands = false
	}

	private suspend fun found(project: Project): Toolkit? {
		val toolkits = ToolkitManager.getInstance()
		fun all() = toolkits.toolkits(project).filter { it.isAvailable && !it.requiresBackend }
		if (all().isEmpty()) toolkits.detect(project)
		withTimeoutOrNull(20.seconds) { while (all().isEmpty()) delay(200) }
		val program = Xmake.find()
		return all().let { found -> found.firstOrNull { it.path.isNotEmpty() && program != null && FileUtil.pathsEqual(it.path, program.toString()) } ?: found.firstOrNull() }
	}

	internal fun withExtensions(arguments: String, extensions: List<String>): String =
		if (extensions.isEmpty()) arguments else (arguments.replace(EXTENSIONS, " ").trim() + " \"--toast_deps=" + extensions.joinToString(";") + "\"").trim()

	internal fun modes(script: String): List<String> = DECLARED.findAll(script).map { it.groupValues[1] }.distinct().toList()

	internal fun adjusted(profiles: List<XMakeBuildProfile>, toolkit: String, modes: List<String> = emptyList(), isKnown: (String) -> Boolean): List<XMakeBuildProfile> {
		val isUntouched = profiles.singleOrNull()?.let { it.toolkitId.isNullOrEmpty() && it.name == "Default" && it.buildMode == "release" && it.configureArguments.isEmpty() } == true
		val isOnlyOurs = isUntouched || profiles.singleOrNull()?.let { it.name == MODE && it.buildMode == MODE } == true
		val known = profiles.map { profile ->
			when {
				isUntouched -> profile.copy(name = MODE, buildMode = MODE, toolkitId = toolkit)
				profile.toolkitId?.let(isKnown) != true -> profile.copy(toolkitId = toolkit)
				else -> profile
			}
		}
		return if (isOnlyOurs) known + (modes - MODE).map { XMakeBuildProfile(name = it, buildMode = it, toolkitId = known.single().toolkitId) } else known
	}
}
