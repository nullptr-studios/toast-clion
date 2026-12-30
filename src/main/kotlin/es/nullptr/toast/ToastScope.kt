package es.nullptr.toast

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import kotlinx.coroutines.CoroutineScope

@Service(Service.Level.PROJECT)
class ToastScope(val scope: CoroutineScope) {
	companion object {
		fun of(project: Project): CoroutineScope = project.service<ToastScope>().scope
	}
}
