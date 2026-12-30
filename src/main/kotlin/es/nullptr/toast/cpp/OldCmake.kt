package es.nullptr.toast.cpp

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUiKind
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import com.jetbrains.cidr.project.workspace.CidrWorkspaceManager
import com.jetbrains.cidr.project.workspace.CidrWorkspaceState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import kotlin.time.Duration.Companion.milliseconds

internal object OldCmake {
	private const val UNLOAD = "CMake.UnloadCMakeProject"
	private const val TRIES = 120
	private val FOLDER = Regex("<component name=\"CMakeWorkspace\"[^>]*\\bPROJECT_DIR=\"([^\"]+)\"")

	suspend fun close(project: Project) {
		val base = project.basePath?.let { Path.of(it) } ?: return
		val action = ActionManager.getInstance().getAction(UNLOAD) ?: return
		if (withContext(Dispatchers.IO) { !isGone(base) }) return
		repeat(TRIES) {
			val isClosed = withContext(Dispatchers.EDT) {
				if (!isStarted(project)) return@withContext false
				val context = SimpleDataContext.builder().add(CommonDataKeys.PROJECT, project).build()
				val event = AnActionEvent.createEvent(context, action.templatePresentation.clone(), ActionPlaces.UNKNOWN, ActionUiKind.NONE, null)
				ActionUtil.updateAction(action, event)
				event.presentation.isEnabled.also { if (it) ActionUtil.performAction(action, event) }
			}
			if (isClosed) return
			delay(500.milliseconds)
		}
	}

	private fun isStarted(project: Project) = CidrWorkspaceManager.getInstance(project).workspaces.any { (workspace, state) ->
		workspace.javaClass.simpleName == "CMakeWorkspace" && state.passedInitializationState && state != CidrWorkspaceState.NotLoaded
	}

	fun isGone(base: Path): Boolean = try {
		val settings = base.resolve(".idea/misc.xml").takeIf(Files::isRegularFile)?.let { Files.readString(it) }.orEmpty()
		FOLDER.find(settings)?.groupValues?.get(1)?.let { !Files.exists(Path.of(it.replace("\$PROJECT_DIR\$", base.toString())).resolve("CMakeLists.txt")) } == true
	} catch (_: IOException) {
		false
	} catch (_: InvalidPathException) {
		true
	}
}