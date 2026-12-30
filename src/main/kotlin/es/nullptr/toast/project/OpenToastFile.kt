package es.nullptr.toast.project

import com.intellij.ide.impl.OpenProjectTask
import com.intellij.ide.impl.ProjectUtil
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.readAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.projectImport.ProjectOpenProcessor
import com.intellij.ssh.config.unified.SshConfigManager
import es.nullptr.toast.ToastIcons
import es.nullptr.toast.debug.DebugSetup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class OpenToastFile : ProjectOpenProcessor() {
	override val name get() = "Toast Engine"
	override val icon get() = ToastIcons.Toast
	override fun lookForProjectsInDirectory() = false

	override fun canOpenProject(file: VirtualFile) = !file.isDirectory && file.extension == "toast"

	override suspend fun openProjectAsync(virtualFile: VirtualFile, options: ProjectOpenOptions): Project? {
		val problem = readAction { problem(VfsUtilCore.loadText(virtualFile)) }
		if (problem != null) {
			withContext(Dispatchers.EDT) { Messages.showErrorDialog("${virtualFile.name} isn't a Toast Engine project: $problem.", "Can't Open Project") }
			return null
		}
		val task = OpenProjectTask {
			projectToClose = options.projectToClose
			forceOpenInNewFrame = options.forceOpenInNewFrame
			beforeOpen = { project ->
				loadSshSettings(project)
				true
			}
		}
		val project = ProjectUtil.openOrImportAsync(virtualFile.parent.toNioPath(), task) ?: return null
		DebugSetup.ensure(project)
		return project
	}

	private suspend fun loadSshSettings(project: Project) = withContext(Dispatchers.IO) {
		try {
			SshConfigManager.getInstance(project)
		} catch (_: NoClassDefFoundError) {
		}
	}

	companion object {
		fun problem(text: String): String? {
			val toml = FlatToml.parse(text) ?: return "it has a syntax error"
			val missing = listOf("name", "id").filter { toml.string(it).isNullOrBlank() }
			return if (missing.isEmpty()) null else "it has no ${missing.joinToString(" or ")}"
		}
	}
}
