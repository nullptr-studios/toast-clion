package es.nullptr.toast.sdk

import com.intellij.execution.RunManager
import com.intellij.execution.configurations.ConfigurationTypeUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.SystemInfo
import com.intellij.util.EnvironmentUtil
import es.nullptr.toast.debug.ToastConfigurationType
import es.nullptr.toast.debug.ToastRunConfiguration
import es.nullptr.toast.editor.EditorInfo
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path

object ToastSdk {
	const val VARIABLE = "TOAST_SDK"

	const val EDITOR_VARIABLE = "TOAST_EDITOR_SDK"

	private val FILES = listOf("50-toast-sdk.conf", "50-toast-engine.conf")

	fun executable(name: String): String = if (SystemInfo.isWindows) "$name.exe" else name

	fun variable(name: String): String? = (saved(name) ?: EnvironmentUtil.getValue(name))?.trim()?.ifEmpty { null }

	fun environment(sdk: Path?): Map<String, String> =
		listOfNotNull(sdk?.let { VARIABLE to it.toString() }, variable(EDITOR_VARIABLE)?.let { EDITOR_VARIABLE to it }).toMap()

	private fun saved(name: String): String? = if (SystemInfo.isWindows) WindowsEnvironment.get(name) else try {
		saved(name, Path.of(System.getProperty("user.home"), ".config", "environment.d"))
	} catch (_: IOException) {
		null
	}

	internal fun saved(name: String, folder: Path): String? = FILES.map(folder::resolve).filter(Files::isRegularFile)
		.firstNotNullOfOrNull { file -> Files.readAllLines(file).firstOrNull { it.startsWith("$name=") }?.substringAfter('=') }

	fun candidates(chosen: String?, editor: String? = null): List<String?> =
		if (!chosen.isNullOrBlank()) listOf(chosen) else listOf(editor, variable(VARIABLE))

	fun folder(project: Project): Path? {
		val chosen = RunManager.getInstance(project).getConfigurationsList(ConfigurationTypeUtil.findConfigurationType(ToastConfigurationType::class.java))
			.firstNotNullOfOrNull { (it as? ToastRunConfiguration)?.sdk?.ifBlank { null } }
		return find("toast-dap", candidates(chosen, project.basePath?.let(EditorInfo::read)?.sdk))?.parent
	}

	fun find(program: String, folders: List<String?>): Path? = folders.asSequence()
		.filterNot { it.isNullOrBlank() }
		.mapNotNull {
			try {
				Path.of(it!!.trim()).resolve(executable(program))
			} catch (_: InvalidPathException) {
				null
			}
		}
		.firstOrNull(Files::isRegularFile)

	fun missing(program: String, chosen: String?): String =
		if (chosen.isNullOrBlank()) "${executable(program)} wasn't found. Pick an SDK that has it in the Toast editor, set the $VARIABLE environment variable to its folder, or pick the folder here"
		else "${executable(program)} isn't in $chosen. Pick the folder of an SDK that has it, or leave it empty to use the $VARIABLE environment variable"
}
