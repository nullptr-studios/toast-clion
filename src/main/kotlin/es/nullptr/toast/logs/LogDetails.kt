package es.nullptr.toast.logs

import com.intellij.execution.filters.TextConsoleBuilderFactory
import com.intellij.execution.impl.ConsoleViewImpl
import com.intellij.execution.ui.ConsoleView
import com.intellij.execution.ui.ConsoleViewContentType
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.Separator
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.Disposer
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.SimpleColoredComponent
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.ActionLink
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.components.BorderLayoutPanel
import java.awt.FlowLayout
import javax.swing.JPanel

class LogDetails(private val panel: LogPanel) : BorderLayoutPanel(), Disposable {
	private val title = SimpleColoredComponent().apply { ipad = JBUI.emptyInsets() }
	private val source = ActionLink("") { shown?.let(panel::open) }
	private val place = SimpleColoredComponent().apply { ipad = JBUI.emptyInsets() }
	val message: ConsoleView = console()
	val trace: ConsoleView = console()
	private val split = OnePixelSplitter(false, "es.nullptr.toast.kenzo.trace", 0.6f)
	private var shown: LogEntry? = null

	fun open() {
		val popup = JBPopupFactory.getInstance().createComponentPopupBuilder(this, message.preferredFocusableComponent)
			.setTitle("Log Line").setProject(panel.project).setResizable(true).setMovable(true).setRequestFocus(true)
			.setCancelOnWindowDeactivation(false).setDimensionServiceKey(panel.project, "es.nullptr.toast.kenzo.details", false)
			.setMinSize(JBUI.size(480, 240)).createPopup()
		Disposer.register(panel, popup)
		Disposer.register(popup, this)
		popup.showCenteredInCurrentWindow(panel.project)
	}

	init {
		val actions = ActionManager.getInstance().createActionToolbar("KenzoDetails", DefaultActionGroup(PreviousLine(), NextLine(), Separator(), LogActions.copy()), true)
		actions.targetComponent = panel.table
		val header = BorderLayoutPanel().apply {
			border = JBUI.Borders.customLineBottom(JBUI.CurrentTheme.ToolWindow.borderColor())
			addToCenter(JPanel(FlowLayout(FlowLayout.LEADING, JBUI.scale(10), JBUI.scale(6))).apply {
				add(title)
				add(source)
				add(place)
			})
			addToRight(actions.component)
		}
		addToTop(header)
		split.firstComponent = message.component
		addToCenter(split)
		preferredSize = JBUI.size(1000, 520)
		show(null, "")
	}

	private fun console(): ConsoleView = TextConsoleBuilderFactory.getInstance().createBuilder(panel.project).apply {
		setViewer(true)
		addFilter(LogLinks.ConsoleFilter(panel.project))
	}.console.also {
		Disposer.register(this, it)
		it.component
		(it as? ConsoleViewImpl)?.editor?.settings?.isUseSoftWraps = true
	}

	fun show(entry: LogEntry?, where: String) {
		place.clear()
		place.append(where, SimpleTextAttributes.GRAYED_ATTRIBUTES)
		if (entry === shown && entry != null) return
		shown = entry
		title.clear()
		title.icon = entry?.severity?.icon
		if (entry == null) title.append("No line selected", SimpleTextAttributes.GRAYED_ATTRIBUTES) else {
			title.append(entry.severity.title, SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
			if (entry.sink.isNotEmpty()) title.append("  " + entry.sink)
			title.append("  " + LogTimes.full(entry.nanos), SimpleTextAttributes.GRAYED_ATTRIBUTES)
		}
		source.isVisible = !entry?.location.isNullOrEmpty()
		source.text = plain(entry?.location.orEmpty())
		message.clear()
		trace.clear()
		if (entry != null) {
			message.print(entry.message + "\n", when (entry.severity) {
				Severity.TRACE, Severity.INFO -> ConsoleViewContentType.NORMAL_OUTPUT
				Severity.WARNING -> ConsoleViewContentType.LOG_WARNING_OUTPUT
				Severity.ERROR, Severity.CRITICAL -> ConsoleViewContentType.LOG_ERROR_OUTPUT
			})
			if (entry.details.isNotEmpty()) message.print("\n${entry.details}\n", ConsoleViewContentType.NORMAL_OUTPUT)
			message.toStart()
		}
		val frames = entry?.backtrace.orEmpty()
		if (frames.isNotEmpty()) {
			val count = frames.lineSequence().count()
			trace.print("Backtrace, $count ${if (count == 1) "frame" else "frames"}\n", ConsoleViewContentType.LOG_DEBUG_OUTPUT)
			trace.print(frames + "\n", ConsoleViewContentType.NORMAL_OUTPUT)
			trace.toStart()
		}
		split.secondComponent = if (frames.isEmpty()) null else trace.component
		revalidate()
		repaint()
	}

	private fun ConsoleView.toStart() = performWhenNoDeferredOutput { scrollTo(0) }

	override fun dispose() = Unit
}
