package es.nullptr.toast.cpp

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.editor.markup.GutterIconRenderer
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.fileEditor.impl.LoadTextUtil
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.awt.RelativePoint
import com.intellij.util.concurrency.AppExecutorUtil
import es.nullptr.toast.hierarchy.FunctionCall
import es.nullptr.toast.hierarchy.NodeFunctions
import es.nullptr.toast.markers.EditorMarkers
import es.nullptr.toast.markers.LineMarker
import es.nullptr.toast.project.ToastProject
import es.nullptr.toast.reflect.NodeType
import es.nullptr.toast.reflect.ReflectDatabase
import es.nullptr.toast.view.NodeIcons
import java.awt.event.MouseEvent
import javax.swing.JList

data class TickMarker(val offset: Int, val own: FunctionCall, val calls: List<FunctionCall>) {
	val others: List<FunctionCall> get() = calls - own

	val ghost: String?
		get() = others.takeIf { it.isNotEmpty() }?.let { list ->
			val names = list.takeLast(SHOWN).joinToString { "${it.owner.substringAfterLast("::")}::${it.function}()" }
			"${list.size} more: ${if (list.size > SHOWN) "…, " else ""}$names"
		}

	companion object {
		private const val SHOWN = 3
		private val HEADERS = listOf("hpp", "h", "hh")

		fun find(project: Project, file: String, text: CharSequence): List<TickMarker> {
			val functions = TickScanner.scan(text)
			if (functions.isEmpty()) return emptyList()
			val types = ReflectDatabase.of(project).types
			val header by lazy { if (file.substringAfterLast('.') in HEADERS) emptyList() else inHeader(project, file.substringBeforeLast('.')) }
			return functions.mapNotNull { function ->
				val type = resolve(types, function.owner, "")
				val base = function.base ?: if (type == null) header.firstOrNull { sameClass(it.owner, function.owner) }?.base else null
				val parent = if (base != null) resolve(types, base, function.owner) else type?.parent?.let(types::get)
				if (type == null && parent == null) return@mapNotNull null
				val own = FunctionCall(type?.name ?: function.owner, function.name)
				val inherited = parent?.let { ReflectDatabase.of(project).chain(it.name) }.orEmpty().asReversed().filter { function.name in it.hooks }.map { FunctionCall(it.name, function.name) }
				TickMarker(function.offset, own, inherited + own)
			}
		}

		fun lines(project: Project, file: String, text: CharSequence): List<LineMarker> = find(project, file, text).map { LineMarker(it.offset, it.own.function.length, it.ghost, TickIcon(project, it)) }

		private fun sameClass(a: String, b: String) = a == b || a.endsWith("::$b") || b.endsWith("::$a")

		private fun resolve(types: Map<String, NodeType>, name: String, within: String): NodeType? {
			var space = within.substringBeforeLast("::", "")
			while (space.isNotEmpty()) {
				types["$space::$name"]?.let { return it }
				space = space.substringBeforeLast("::", "")
			}
			return types[name] ?: types.values.filter { it.name.endsWith("::$name") }.singleOrNull()
		}

		private fun inHeader(project: Project, name: String): List<TickFunction> {
			if (DumbService.isDumb(project)) return emptyList()
			return HEADERS.flatMap { FilenameIndex.getVirtualFilesByName("$name.$it", GlobalSearchScope.projectScope(project)) }.flatMap { TickScanner.scan(LoadTextUtil.loadText(it)) }
		}
	}
}

private data class TickIcon(private val project: Project, private val marker: TickMarker) : GutterIconRenderer() {
	override fun getIcon() = if (marker.others.isEmpty()) AllIcons.Gutter.RecursiveMethod else AllIcons.Gutter.OverridingMethod
	override fun isNavigateAction() = marker.others.isNotEmpty()
	override fun getAlignment() = Alignment.LEFT

	override fun getTooltipText(): String {
		val name = "${marker.own.function}()"
		if (marker.others.isEmpty()) return "The engine calls $name. No parent of ${marker.own.owner} has one"
		return "<html>The engine calls every $name, in this order:<br>" + marker.calls.joinToString("<br>") { if (it == marker.own) "<b>${it.symbol}()</b>" else "${it.symbol}()" } + "</html>"
	}

	override fun getClickAction(): AnAction? = if (marker.others.isEmpty()) null else object : DumbAwareAction() {
		override fun actionPerformed(e: AnActionEvent) {
			val popup = JBPopupFactory.getInstance().createPopupChooserBuilder(marker.calls)
				.setTitle("${marker.own.function}() in Call Order")
				.setRenderer(Renderer(project, marker.own))
				.setSelectedValue(marker.own, true)
				.setNamerForFiltering { it.symbol }
				.setItemChosenCallback { open(project, it) }
				.createPopup()
			val click = e.inputEvent as? MouseEvent
			if (click != null) popup.show(RelativePoint(click)) else popup.showInFocusCenter()
		}
	}

	override fun getPopupMenuActions() = EditorMarkers.menu(project)
}

private class Renderer(private val project: Project, private val own: FunctionCall) : ColoredListCellRenderer<FunctionCall>() {
	override fun customizeCellRenderer(list: JList<out FunctionCall>, value: FunctionCall, index: Int, selected: Boolean, hasFocus: Boolean) {
		icon = NodeIcons.of(project, value.owner)
		append("${value.owner.substringAfterLast("::")}::${value.function}()", if (value == own) SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES else SimpleTextAttributes.REGULAR_ATTRIBUTES)
		value.owner.substringBeforeLast("::", "").takeIf { it.isNotEmpty() }?.let { append("  $it", SimpleTextAttributes.GRAYED_ATTRIBUTES) }
	}
}

private fun open(project: Project, call: FunctionCall) {
	ReadAction.nonBlocking<OpenFileDescriptor?> { NodeFunctions.find(project, call) }.expireWith(ToastProject.of(project))
		.finishOnUiThread(ModalityState.nonModal()) { NodeFunctions.navigate(project, call, it) }.submit(AppExecutorUtil.getAppExecutorService())
}
