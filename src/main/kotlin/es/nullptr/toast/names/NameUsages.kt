package es.nullptr.toast.names

import com.intellij.codeInsight.hint.HintManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.smartReadAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.psi.PsiManager
import com.intellij.usageView.UsageInfo
import com.intellij.usages.UsageInfo2UsageAdapter
import com.intellij.usages.UsageTarget
import com.intellij.usages.UsageView
import com.intellij.usages.UsageViewManager
import com.intellij.usages.UsageViewPresentation
import com.intellij.usages.impl.rules.UsageType
import es.nullptr.toast.ToastScope
import es.nullptr.toast.messages.MessageScanner
import es.nullptr.toast.project.ToastProject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.function.Supplier

class NameUsage(val use: Use, info: UsageInfo) : UsageInfo2UsageAdapter(info) {
	override fun getUsageType(): UsageType = TYPES.getValue(use.kind)

	companion object {
		private val TYPES = UseKind.entries.associateWith { kind -> UsageType(Supplier { kind.title }) }

		fun of(project: Project, uses: List<Use>): List<NameUsage> {
			val psi = PsiManager.getInstance(project)
			return uses.mapNotNull { use -> psi.findFile(use.file)?.let { NameUsage(use, UsageInfo(it, use.range, !use.isCertain)) } }
		}

		fun presentation(name: String) = UsageViewPresentation().apply {
			targetsNodeText = "Name in C++, Lua and scenes"
			tabText = "Toast Usages of $name"
			searchString = name
			codeUsagesString = "Uses of $name"
			nonCodeUsagesString = "Possible uses of $name (it isn't certain what has the name there)"
			isNonCodeUsageAvailable = true
			isCodeUsages = true
			isOpenInNewTab = false
		}

		fun show(project: Project, name: String, usages: List<NameUsage>): UsageView =
			UsageViewManager.getInstance(project).showUsages(UsageTarget.EMPTY_ARRAY, usages.toTypedArray(), presentation(name))
	}
}

abstract class NameAction : DumbAwareAction() {
	override fun getActionUpdateThread() = ActionUpdateThread.BGT

	private fun file(event: AnActionEvent): VirtualFile? =
		event.getData(CommonDataKeys.VIRTUAL_FILE)?.takeIf { file -> file.extension?.lowercase().let { it == "lua" || it == "tnode" || it in MessageScanner.CPP_FILES } }

	override fun update(event: AnActionEvent) {
		val project = event.project
		val editor = event.getData(CommonDataKeys.EDITOR)
		event.presentation.isEnabledAndVisible = project != null && editor != null && file(event) != null && ToastProject.of(project).manifest != null
		if (event.presentation.isEnabled) event.presentation.isEnabled = NameSearch.wordAt(editor!!.document.immutableCharSequence, editor.caretModel.offset) != null
	}

	override fun actionPerformed(event: AnActionEvent) {
		val project = event.project ?: return
		val editor = event.getData(CommonDataKeys.EDITOR) ?: return
		val file = file(event) ?: return
		val offset = editor.caretModel.offset
		ToastScope.of(project).launch { run(project, editor, file, offset) }
	}

	internal abstract suspend fun run(project: Project, editor: Editor, file: VirtualFile, offset: Int)

	protected suspend fun hint(editor: Editor, text: String) = withContext(Dispatchers.EDT) {
		if (!editor.isDisposed) HintManager.getInstance().showErrorHint(editor, text)
	}

	protected companion object {
		const val NOTHING = "Put the caret on a node class, a reflected field or method, a signal, an event or something of a script"
	}
}

class FindToastUsagesAction : NameAction() {
	override suspend fun run(project: Project, editor: Editor, file: VirtualFile, offset: Int) {
		val found = withBackgroundProgress(project, "Finding Toast usages") {
			smartReadAction(project) {
				val search = NameSearch(project)
				val at = search.at(file, textOf(file), offset) ?: return@smartReadAction null
				at.names.first() to NameUsage.of(project, search.uses(at.names.first()))
			}
		} ?: return hint(editor, NOTHING)
		withContext(Dispatchers.EDT) { NameUsage.show(project, found.first.name, found.second) }
	}
}
