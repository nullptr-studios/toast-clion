package es.nullptr.toast.view

import com.intellij.ide.projectView.ProjectView
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.readAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import es.nullptr.toast.project.ToastProject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class DefaultView : ProjectActivity {
	override suspend fun execute(project: Project) {
		if (readAction { ToastProject.of(project).manifest } == null) return
		withContext(Dispatchers.EDT) {
			val view = ProjectView.getInstance(project)
			if (view.currentViewId != ToastProjectViewPane.ID && ToastProjectViewPane.ID in view.paneIds) view.changeView(ToastProjectViewPane.ID)
		}
	}
}