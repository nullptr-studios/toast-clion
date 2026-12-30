package es.nullptr.toast.run

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.editor.markup.GutterIconRenderer
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VirtualFile
import es.nullptr.toast.code.closing
import es.nullptr.toast.code.withoutComments
import es.nullptr.toast.markers.LineMarker

object TestTargets {
	const val FILE = "xmake.lua"
	private val TARGET = Regex("(?<![\\w.:])target\\s*\\(")
	private val RULES = Regex("(?<![\\w.:])add_rules\\s*\\(")
	private val NAME = Regex("\\s*([\"'])([^\"'\n]+)\\1")

	fun find(text: CharSequence): List<TextRange> {
		val code = withoutComments(text, isLua = true)
		val starts = TARGET.findAll(code).toList()
		return starts.mapIndexedNotNull { i, start ->
			val name = NAME.matchAt(text, start.range.last + 1)?.groups?.get(2)?.range ?: return@mapIndexedNotNull null
			val end = starts.getOrNull(i + 1)?.range?.first ?: code.length
			val isTest = RULES.findAll(code.subSequence(0, end), start.range.last).any { rules ->
				Regex("([\"'])toast\\.tests\\1").containsMatchIn(text.subSequence(rules.range.last, closing(code, rules.range.last)))
			}
			if (isTest) TextRange(name.first, name.last + 1) else null
		}
	}

	fun lines(project: Project, file: VirtualFile, text: CharSequence): List<LineMarker> =
		find(text).map { LineMarker(it.startOffset, it.length, null, TestIcon(project, file, it.subSequence(text).toString())) }
}

private data class TestIcon(private val project: Project, private val file: VirtualFile, private val target: String) : GutterIconRenderer() {
	override fun getIcon() = AllIcons.RunConfigurations.TestState.Run
	override fun getAlignment() = Alignment.LEFT
	override fun isNavigateAction() = true
	override fun getTooltipText() = "Build and run $target"
	override fun getClickAction(): AnAction = object : DumbAwareAction() {
		override fun actionPerformed(e: AnActionEvent) {
			file.parent?.let { ExtensionBuilds.of(project).test(it, target) }
		}
	}
}
