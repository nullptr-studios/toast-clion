package es.nullptr.toast.names

import com.intellij.notification.NotificationType
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.smartReadAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.psi.PsiDocumentManager
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.panel
import com.intellij.usageView.UsageViewUtil
import com.intellij.usages.Usage
import com.intellij.usages.UsageTarget
import com.intellij.usages.UsageView
import com.intellij.usages.UsageViewManager
import es.nullptr.toast.cpp.TickScanner
import es.nullptr.toast.notify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.swing.JComponent
import javax.swing.event.DocumentEvent

class RenamePlan(val names: Set<Name>, val word: String, private val taken: Map<String, String>) {
	val name: Name = names.first()

	class Names(val cpp: String, val lua: String)

	fun names(input: String): Names {
		if ((name as? MemberName)?.kind != MemberKind.FIELD) return Names(input, input)
		val cpp = if (word != name.name && !input.startsWith("m_")) "m_$input" else input
		return Names(cpp, cpp.removePrefix("m_").ifEmpty { cpp })
	}

	fun problem(input: String): String? {
		if (!IDENTIFIER.matches(input)) return "Use letters, digits and _, and don't start with a digit"
		val new = names(input)
		if (!IDENTIFIER.matches(new.lua)) return "Lua would call it “${new.lua}”, which isn't a name"
		val isInCpp = name !is ScriptName || names.size > 1
		if (isInCpp && (new.cpp in CPP_WORDS || "__" in new.cpp)) return "“${new.cpp}” is reserved in C++"
		if (new.lua in LUA_WORDS) return "“${new.lua}” is reserved in Lua"
		if (name !is TypeName && new.cpp in TickScanner.LIFECYCLE) return "The engine calls “${new.cpp}” by itself"
		if (name !is TypeName && new.lua in NODE_WORDS) return "Every node already has “${new.lua}” in Lua"
		(taken[new.cpp] ?: taken[new.lua])?.let { return "$it already has “${if (new.cpp in taken) new.cpp else new.lua}”" }
		return null
	}

	fun isWritten(old: String) = names.any { old == it.name || old == it.lua || it is MemberName && old == "m_" + it.lua }

	fun replacement(use: Use, old: String, input: String): String {
		val new = names(input)
		return if (use.kind.isLua && (name.name == name.lua || old != name.name)) new.lua else new.cpp
	}

	fun uses(search: NameSearch): List<Use> = search.uses(names).values.flatten().groupBy { it.file to it.range }.values.map { same ->
		val use = same.firstOrNull { it.isCertain } ?: same.first()
		if (use.isCertain && !names.containsAll(use.others)) use.copy(isCertain = false) else use
	}.sortedWith(compareBy({ it.kind }, { it.file.path }, { it.range.startOffset }))

	companion object {
		private val IDENTIFIER = Regex("[A-Za-z_][A-Za-z0-9_]*")
		private val LUA_WORDS = "and break do else elseif end false for function goto if in local nil not or repeat return then true until while self".split(' ').toSet()
		private val CPP_WORDS = ("alignas alignof and and_eq asm auto bitand bitor bool break case catch char char8_t char16_t char32_t class compl concept const consteval constexpr constinit const_cast continue co_await co_return " +
			"co_yield decltype default delete do double dynamic_cast else enum explicit export extern false float for friend goto if inline int long mutable namespace new noexcept not not_eq nullptr operator or or_eq private protected " +
			"public register reinterpret_cast requires return short signed sizeof static static_assert static_cast struct switch template this thread_local throw true try typedef typeid typename union unsigned using virtual void volatile " +
			"wchar_t while xor xor_eq").split(' ').toSet()

		private val NODE_WORDS = "exists name uid find search parent root searchType getChildren create addDependsOn interactsWith call playMode listener enabled".split(' ').toSet()

		fun of(search: NameSearch, found: Found): Pair<RenamePlan?, String?> {
			val name = found.names.first()
			if (search.owner(name) == null) return null to "“${name.name}” isn't from this project, so it can't be renamed here"
			if (name !is TypeName && name.name in TickScanner.LIFECYCLE) return null to "The engine calls “${name.name}” by itself, so it has to keep its name"
			val names = linkedSetOf(name)
			val left = ArrayDeque(listOf(name))
			while (left.isNotEmpty()) for (use in search.uses(left.removeFirst())) {
				if (use.isCertain && use.others.all { search.owner(it) != null }) use.others.forEach { if (names.add(it)) left += it }
			}
			val taken = HashMap<String, String>()
			names.forEach { taken += search.taken(it) }
			names.forEach { taken -= setOf(it.name, it.lua) }
			return RenamePlan(names, found.word, taken) to null
		}
	}
}

class RenameInProjectAction : NameAction() {
	override suspend fun run(project: Project, editor: Editor, file: VirtualFile, offset: Int) {
		val (plan, problem) = withBackgroundProgress(project, "Looking up the name") {
			smartReadAction(project) {
				val search = NameSearch(project)
				search.at(file, textOf(file), offset)?.let { RenamePlan.of(search, it) } ?: (null to NOTHING)
			}
		}
		if (plan == null) return hint(editor, problem.orEmpty())
		val input = withContext(Dispatchers.EDT) { RenameDialog(project, plan).apply { show() }.takeIf { it.isOK }?.input } ?: return
		val usages = withBackgroundProgress(project, "Finding everything to rename") {
			smartReadAction(project) { NameUsage.of(project, plan.uses(NameSearch(project))) }
		}
		withContext(Dispatchers.EDT) { preview(project, plan, input, usages) }
	}

	companion object {
		internal fun preview(project: Project, plan: RenamePlan, input: String, usages: List<NameUsage>): UsageView {
			val new = plan.names(input)
			val presentation = NameUsage.presentation(plan.name.name).apply {
				tabText = "Rename ${plan.name.name} to ${new.cpp}"
				targetsNodeText = "Rename in Toast project"
				codeUsagesString = "To be renamed to ${new.cpp}" + if (new.lua != new.cpp) " (${new.lua} in Lua)" else ""
				nonCodeUsagesString = "Possibly the same name (excluded; include the ones to rename)"
				isShowCancelButton = true
				isShowReadOnlyStatusAsRed = true
				isMergeDupLinesAvailable = false
			}
			val view = UsageViewManager.getInstance(project).showUsages(UsageTarget.EMPTY_ARRAY, usages.toTypedArray<Usage>(), presentation)
			view.excludeUsages(usages.filter { !it.use.isCertain }.toTypedArray())
			view.addPerformOperationAction({
				val infos = UsageViewUtil.getNotExcludedUsageInfos(view)
				apply(project, plan, input, usages.filter { it.usageInfo in infos })
			}, "Rename in Toast Project", "Some of the places changed. Search again?", "Do Refactor")
			return view
		}

		internal fun apply(project: Project, plan: RenamePlan, input: String, usages: List<NameUsage>) {
			val documents = PsiDocumentManager.getInstance(project)
			documents.commitAllDocuments()
			var skipped = 0
			WriteCommandAction.writeCommandAction(project).withName("Rename ${plan.name.name} to ${plan.names(input).cpp}").withGlobalUndo().run<RuntimeException> {
				for ((file, inFile) in usages.groupBy { it.usageInfo.file }) {
					val document = file?.let(documents::getDocument)
					for (usage in inFile.sortedByDescending { it.usageInfo.segment?.startOffset ?: -1 }) {
						val place = usage.usageInfo.segment
						val old = if (document == null || place == null || place.endOffset > document.textLength) null else document.charsSequence.subSequence(place.startOffset, place.endOffset).toString()
						if (old == null || !plan.isWritten(old)) skipped++
						else document!!.replaceString(place!!.startOffset, place.endOffset, plan.replacement(usage.use, old, input))
					}
					document?.let(documents::commitDocument)
				}
			}
			if (skipped > 0) notify(project, "Some places weren't renamed", "$skipped of them changed in the meantime.", NotificationType.WARNING)
		}
	}
}

internal class RenameDialog(project: Project, private val plan: RenamePlan) : DialogWrapper(project) {
	val box = JBTextField(plan.word, 30)
	private val spelling = JBLabel(" ")
	val input: String get() = box.text.trim()

	init {
		title = "Rename in Toast Project"
		setOKButtonText("Preview")
		box.selectAll()
		box.document.addDocumentListener(object : DocumentAdapter() {
			override fun textChanged(event: DocumentEvent) = showSpelling()
		})
		init()
		initValidation()
		showSpelling()
	}

	private fun showSpelling() {
		val new = plan.names(input)
		spelling.text = if (plan.problem(input) == null && new.cpp != new.lua) "${new.cpp} in C++ and scenes, ${new.lua} in Lua" else " "
	}

	override fun getPreferredFocusedComponent(): JComponent = box

	override fun createCenterPanel(): JComponent = panel {
		row("Rename “${plan.word}” to:") {}
		row { cell(box).align(AlignX.FILL).focused() }
		row { cell(spelling) }
	}

	override fun doValidate(): ValidationInfo? = if (input == plan.word) null else plan.problem(input)?.let { ValidationInfo(it, box) }
	fun problems(): List<ValidationInfo> = doValidateAll()
	override fun doOKAction() = if (input == plan.word) doCancelAction() else super.doOKAction()
}
