package es.nullptr.toast.cpp

import com.intellij.icons.AllIcons
import com.intellij.execution.ExecutionTarget
import com.intellij.execution.ExecutionTargetManager
import com.intellij.execution.RunManager
import com.intellij.execution.configurations.ConfigurationTypeUtil
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.ex.ComboBoxAction
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.task.ProjectTaskListener
import com.intellij.task.ProjectTaskManager
import es.nullptr.toast.ToastScope
import es.nullptr.toast.debug.ToastRunConfiguration
import es.nullptr.toast.project.ToastProject
import io.xmake.run.XMakeRunConfigurationType
import io.xmake.run.target.XMakeBuildProfileExecutionTarget
import kotlinx.coroutines.launch
import javax.swing.JComponent

class XmakeSwitcher : ComboBoxAction(), DumbAware {
	override fun getActionUpdateThread() = ActionUpdateThread.BGT

	override fun update(e: AnActionEvent) {
		val project = e.project
		val active = project?.let { ExecutionTargetManager.getActiveTarget(it) } as? XMakeBuildProfileExecutionTarget
		e.presentation.isEnabledAndVisible = active != null && isNeeded(project)
		if (active != null) e.presentation.setText(active.displayName, false)
	}

	override fun createPopupActionGroup(button: JComponent, context: DataContext): DefaultActionGroup {
		val group = DefaultActionGroup()
		val project = context.getData(CommonDataKeys.PROJECT) ?: return group
		val active = ExecutionTargetManager.getActiveTarget(project)
		for (target in targets(project)) group.add(Pick(target, target == active))
		ActionManager.getInstance().getAction("XMake.EditBuildProfiles")?.let {
			group.addSeparator()
			group.add(it)
		}
		return group
	}

	private class Pick(private val target: ExecutionTarget, isActive: Boolean) : DumbAwareAction({ target.displayName }, if (isActive) AllIcons.Actions.Checked else null) {
		override fun actionPerformed(e: AnActionEvent) {
			e.project?.let { ExecutionTargetManager.setActiveTarget(it, target) }
		}
	}

	internal companion object {
		private fun selected(project: Project) = RunManager.getInstance(project).selectedConfiguration?.configuration

		fun targets(project: Project): List<ExecutionTarget> =
			selected(project)?.let { ExecutionTargetManager.getInstance(project).getTargetsFor(it) }.orEmpty().filterIsInstance<XMakeBuildProfileExecutionTarget>()

		fun isNeeded(project: Project): Boolean = selected(project) is ToastRunConfiguration && ToastProject.of(project).dir?.findChild("xmake.lua") == null &&
			RunManager.getInstance(project).getConfigurationsList(ConfigurationTypeUtil.findConfigurationType(XMakeRunConfigurationType::class.java)).isEmpty()
	}
}

class XmakeModeSync(private val project: Project) : ProjectTaskListener {
	override fun finished(result: ProjectTaskManager.Result) {
		if (ToastProject.of(project).manifest == null || !XmakeProfile.changeMode(project)) return
		ToastScope.of(project).launch { CppProject.load(project, true) }
	}
}