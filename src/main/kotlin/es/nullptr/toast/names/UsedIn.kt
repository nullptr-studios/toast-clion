package es.nullptr.toast.names

import com.intellij.codeInsight.codeVision.CodeVisionAnchorKind
import com.intellij.codeInsight.codeVision.CodeVisionEntry
import com.intellij.codeInsight.codeVision.CodeVisionHost
import com.intellij.codeInsight.codeVision.CodeVisionProvider
import com.intellij.codeInsight.codeVision.CodeVisionRelativeOrdering
import com.intellij.codeInsight.codeVision.CodeVisionState
import com.intellij.codeInsight.codeVision.settings.CodeVisionGroupSettingProvider
import com.intellij.codeInsight.codeVision.ui.model.ClickableTextCodeVisionEntry
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.ui.popup.ListSeparator
import com.intellij.openapi.ui.popup.PopupStep
import com.intellij.openapi.ui.popup.util.BaseListPopupStep
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.awt.RelativePoint
import com.intellij.util.concurrency.AppExecutorUtil
import es.nullptr.toast.assets.AssetIndex
import es.nullptr.toast.messages.MessageScanner
import es.nullptr.toast.project.ToastProject
import es.nullptr.toast.project.isGenerated
import es.nullptr.toast.tnode.TnodeFile
import es.nullptr.toast.scenes.Scenes
import java.awt.event.MouseEvent
import javax.swing.Icon

class UsedIn(val range: TextRange, val title: String, val uses: List<Use>) {
	val text: String
		get() {
			fun count(what: String, uses: List<Use>) = uses.map { it.file }.distinct().size.let { if (it == 0) null else if (it == 1) "1 $what" else "$it ${what}s" }
			return listOfNotNull(count("scene", uses.filter { it.kind.isScene }), count("script", uses.filter { it.kind.isLua })).joinToString(", ")
		}

	companion object {
		fun find(project: Project, file: VirtualFile, text: CharSequence): List<UsedIn> {
			if (isGenerated(project, file)) return emptyList()
			return when (file.extension?.lowercase()) {
				in MessageScanner.CPP_FILES -> inCpp(project, text)
				"lua" -> listOfNotNull(inLua(project, file, text))
				else -> emptyList()
			}
		}

		private fun inCpp(project: Project, text: CharSequence): List<UsedIn> {
			val classes = CppCode.parse(text).classes.filter { it.isNode }
			if (classes.isEmpty()) return emptyList()
			val search = NameSearch(project)
			val names = LinkedHashMap<Name, Int>()
			for (type in classes) {
				names[TypeName(type.full, false)] = type.start
				for (member in type.members) search.types.member(type.full, member.name)?.takeIf { it.owner == type.full }?.let { names.putIfAbsent(it, member.start) }
			}
			val uses = search.uses(names.keys)
			return names.mapNotNull { (name, start) -> of(TextRange(start, start + 1), name.name, uses.getValue(name)) }
		}

		private fun inLua(project: Project, file: VirtualFile, text: CharSequence): UsedIn? {
			val asset = AssetIndex.of(project).byFile(file) ?: return null
			val head = Regex("^[ \\t]*(?:---[ \\t]*@class\\b|local[ \\t]+\\w+[ \\t]*=[ \\t]*\\{)", RegexOption.MULTILINE).find(text) ?: return null
			val scenes = Scenes(project).nodesWithScript(file).mapNotNull { node ->
				val scene = (node.containingFile as? TnodeFile)?.virtualFile ?: return@mapNotNull null
				Use(scene, TextRange.from(node.textRange.startOffset, 1), UseKind.SCENE_NODE, true)
			}
			val scripts = WordIndex.files(project, listOf(file.nameWithoutExtension)).filter { it.extension == "lua" && it != file }.flatMap { other ->
				val code = textOf(other)
				Regex("(?<=[\"'])${Regex.escape(asset.uri.removeSuffix(".lua"))}(?:\\.lua)?(?=[\"'])").findAll(code).map { Use(other, TextRange(it.range.first, it.range.last + 1), UseKind.LUA_STRING, true) }.toList()
			}
			val at = head.range.first
			return of(TextRange(at, at + 1), file.name, scenes + scripts)
		}

		private fun of(range: TextRange, title: String, uses: List<Use>): UsedIn? =
			uses.filter { it.isCertain && (it.kind.isScene || it.kind.isLua) }.let { if (it.isEmpty()) null else UsedIn(range, title, it) }
	}
}

class UsedInVision : CodeVisionProvider<Unit> {
	override val id get() = ID
	override val name get() = "Used in scenes and scripts"
	override val defaultAnchor get() = CodeVisionAnchorKind.Default
	override val relativeOrderings get() = emptyList<CodeVisionRelativeOrdering>()

	override fun precomputeOnUiThread(editor: Editor) = Unit

	override fun computeCodeVision(editor: Editor, uiData: Unit): CodeVisionState {
		val project = editor.project ?: return CodeVisionState.READY_EMPTY
		val file = FileDocumentManager.getInstance().getFile(editor.document) ?: return CodeVisionState.READY_EMPTY
		if (file.extension?.lowercase().let { it != "lua" && it !in MessageScanner.CPP_FILES }) return CodeVisionState.READY_EMPTY
		return ReadAction.nonBlocking<CodeVisionState> {
			if (DumbService.isDumb(project)) return@nonBlocking CodeVisionState.NotReady
			if (ToastProject.of(project).manifest == null) return@nonBlocking CodeVisionState.READY_EMPTY
			CodeVisionState.Ready(UsedIn.find(project, file, editor.document.immutableCharSequence).map { it.range to entry(project, it) })
		}.expireWhen { editor.isDisposed }.executeSynchronously() ?: CodeVisionState.NotReady
	}

	private fun entry(project: Project, used: UsedIn): CodeVisionEntry =
		ClickableTextCodeVisionEntry(used.text, ID, { click, editor -> UsesPopup.show(project, used, click, editor) }, null, used.text, "Show where ${used.title} is used", emptyList())

	class Settings : CodeVisionGroupSettingProvider {
		override val groupId get() = ID
		override val groupName get() = "Toast: used in scenes and scripts"
		override val description get() = "Shows how many scenes and scripts use a node class, a reflected member, a signal or a script"
	}

	class Refresh : ProjectActivity {
		override suspend fun execute(project: Project) {
			project.messageBus.connect(ToastProject.of(project)).subscribe(DumbService.DUMB_MODE, object : DumbService.DumbModeListener {
				override fun exitDumbMode() = project.service<CodeVisionHost>().invalidateProvider(CodeVisionHost.LensInvalidateSignal(null, listOf(ID)))
			})
		}
	}

	companion object {
		const val ID = "es.nullptr.toast.used"
	}
}

internal object UsesPopup {
	private class Row(val section: String, val text: String, val icon: Icon?, val place: OpenFileDescriptor)

	fun show(project: Project, used: UsedIn, click: MouseEvent?, editor: Editor) {
		ReadAction.nonBlocking<List<Row>> { rows(project, used.uses) }.expireWith(ToastProject.of(project)).finishOnUiThread(ModalityState.defaultModalityState()) { rows ->
			rows.singleOrNull()?.let { return@finishOnUiThread it.place.navigate(true) }
			if (rows.isEmpty() || editor.isDisposed) return@finishOnUiThread
			val popup = JBPopupFactory.getInstance().createListPopup(object : BaseListPopupStep<Row>(used.title, rows) {
				override fun getTextFor(value: Row) = value.text
				override fun getIconFor(value: Row) = value.icon
				override fun isSpeedSearchEnabled() = true
				override fun getSeparatorAbove(value: Row): ListSeparator? = value.section.takeIf { rows.getOrNull(rows.indexOf(value) - 1)?.section != it }?.let { ListSeparator(it) }
				override fun onChosen(value: Row, finalChoice: Boolean): PopupStep<*>? = doFinalStep { value.place.navigate(true) }
			})
			if (click != null && click.component?.isShowing == true) popup.show(RelativePoint(click)) else popup.showInBestPositionFor(editor)
		}.submit(AppExecutorUtil.getAppExecutorService())
	}

	private fun rows(project: Project, uses: List<Use>): List<Row> = uses.filter { it.file.isValid }.sortedBy { !it.kind.isScene }.groupBy { it.file }.flatMap { (file, inFile) ->
		val text = textOf(file)
		inFile.map { use ->
			val at = use.range.startOffset.coerceAtMost(text.length)
			val line = text.subSequence(0, at).count { it == '\n' } + 1
			val code = text.subSequence(text.lastIndexOf('\n', at - 1) + 1, text.indexOf('\n', at).let { if (it < 0) text.length else it }).trim()
			Row(if (use.kind.isScene) "Scenes" else "Scripts", "${file.name}:$line   ${code.take(80)}", file.fileType.icon, OpenFileDescriptor(project, file, at))
		}
	}
}
