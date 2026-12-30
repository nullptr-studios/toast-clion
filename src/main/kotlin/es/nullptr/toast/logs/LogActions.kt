package es.nullptr.toast.logs

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionPromoter
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.actionSystem.KeepPopupOnPerform
import com.intellij.openapi.actionSystem.Separator
import com.intellij.openapi.actionSystem.Toggleable
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.ui.popup.JBPopupFactory

object LogActions {
	private const val PREFIX = "es.nullptr.toast.Kenzo."

	fun of(name: String): AnAction = ActionManager.getInstance().getAction(PREFIX + name)

	private fun group(vararg names: String) = DefaultActionGroup(names.map { if (it == "|") Separator() else of(it) })

	private fun menu(name: String, icon: javax.swing.Icon?, children: DefaultActionGroup) = children.apply {
		templatePresentation.text = name
		templatePresentation.icon = icon
		isPopup = true
	}

	fun side() = DefaultActionGroup().apply {
		add(of("PreviousError"))
		add(of("NextError"))
		addSeparator()
		add(of("Follow"))
		add(of("Undo"))
		add(of("Clear"))
		addSeparator()
		add(menu("View Options", AllIcons.Actions.Show, group("Relative", "Repeated", "|").apply {
			add(menu("Columns", null, DefaultActionGroup(LogColumn.entries.filter { it != LogColumn.MESSAGE }.map(::ShowColumn))))
			addSeparator()
			add(of("Severities"))
			addSeparator()
			add(of("UnfoldAll"))
			add(of("FoldAll"))
		}))
	}

	fun filters() = group("Trace", "Info", "Warnings", "Errors", "|", "Sinks", "Regex")

	fun severities() = group("Trace", "Info", "Warnings", "Errors", "|", "AllSeverities", "InvertSeverities")

	fun copy() = menu("Copy", AllIcons.Actions.Copy, group("CopyLine", "CopyMessage", "CopyBacktrace"))

	fun popup() = DefaultActionGroup().apply {
		val manager = ActionManager.getInstance()
		add(of("Details"))
		add(manager.getAction(IdeActions.ACTION_EDIT_SOURCE))
		addSeparator()
		add(manager.getAction(IdeActions.ACTION_COPY))
		add(of("CopyMessage"))
		add(of("CopyBacktrace"))
		addSeparator()
		add(menu("Hide", null, group("HideSeverity", "HideSink", "HideBoth")))
		add(of("OnlySink"))
		add(of("Undo"))
		addSeparator()
		add(of("Fold"))
	}
}

abstract class LogAction : DumbAwareAction() {
	protected open val isForLines get() = false

	override fun getActionUpdateThread() = ActionUpdateThread.EDT

	override fun update(e: AnActionEvent) {
		val panel = panel(e)
		e.presentation.isEnabled = panel != null && (!isForLines || e.isFromActionToolbar || e.isFromContextMenu || e.getData(CommonDataKeys.EDITOR) == null) && isEnabled(panel)
		if (panel != null) update(e, panel)
	}

	protected fun panel(e: AnActionEvent): LogPanel? = e.getData(LogPanel.KEY)

	protected open fun isEnabled(panel: LogPanel) = true
	protected open fun update(e: AnActionEvent, panel: LogPanel) = Unit
	protected abstract fun run(panel: LogPanel)

	override fun actionPerformed(e: AnActionEvent) {
		run(panel(e) ?: return)
	}
}

abstract class LogToggle : LogAction(), Toggleable {
	override fun update(e: AnActionEvent, panel: LogPanel) {
		Toggleable.setSelected(e.presentation, isOn(panel))
		e.presentation.keepPopupOnPerform = KeepPopupOnPerform.IfPreferred
	}

	protected abstract fun isOn(panel: LogPanel): Boolean
}

class LogPromoter : ActionPromoter {
	override fun promote(actions: List<AnAction>, context: DataContext): List<AnAction> = if (context.getData(LogPanel.KEY) == null) emptyList() else actions.filter { it is LogAction }
}

class FindInLog : LogAction() {
	override fun run(panel: LogPanel) {
		panel.query.editor.selectAll()
		panel.query.editor.requestFocusInWindow()
	}
}

abstract class ToError(private val isForward: Boolean) : LogAction() {
	override val isForLines get() = true
	override fun isEnabled(panel: LogPanel) = if (isForward) panel.hasNextOccurence() else panel.hasPreviousOccurence()
	override fun run(panel: LogPanel) {
		if (isForward) panel.goNextOccurence() else panel.goPreviousOccurence()
	}
}

class NextError : ToError(true)
class PreviousError : ToError(false)

class FollowLog : LogToggle() {
	override val isForLines get() = true
	override fun isOn(panel: LogPanel) = panel.isFollowing
	override fun run(panel: LogPanel) {
		panel.isFollowing = !panel.isFollowing
	}
}

class ClearLog : LogAction() {
	override val isForLines get() = true
	override fun isEnabled(panel: LogPanel) = panel.counts.values.any { counts -> counts.any { it > 0 } }
	override fun run(panel: LogPanel) = panel.clear()
}

class UndoInLog : LogAction() {
	override val isForLines get() = true
	override fun isEnabled(panel: LogPanel) = panel.undoName != null
	override fun update(e: AnActionEvent, panel: LogPanel) = e.presentation.setText("Undo ${plain(panel.undoName.orEmpty())}".trim(), false)
	override fun run(panel: LogPanel) = panel.undo()
}

abstract class ShowSeverity(private val name: String, private vararg val severities: Severity) : LogToggle() {
	override fun isOn(panel: LogPanel) = severities.all { it in panel.filter.severities }
	override fun update(e: AnActionEvent, panel: LogPanel) {
		super.update(e, panel)
		if (!e.isFromActionToolbar) return
		e.presentation.setText(severities.sumOf(panel::count).toString(), false)
		e.presentation.description = "Show $name"
		e.presentation.putClientProperty(ActionUtil.SHOW_TEXT_IN_TOOLBAR, true)
	}

	override fun run(panel: LogPanel) {
		val isOn = isOn(panel)
		panel.filter("${if (isOn) "Hide" else "Show"} $name") { it.copy(severities = if (isOn) it.severities - severities.toSet() else it.severities + severities) }
	}
}

class ShowTrace : ShowSeverity("Trace", Severity.TRACE)
class ShowInfo : ShowSeverity("Info", Severity.INFO)
class ShowWarnings : ShowSeverity("Warnings", Severity.WARNING)
class ShowErrors : ShowSeverity("Errors", Severity.ERROR, Severity.CRITICAL)

class SeveritiesOfLog : LogAction() {
	override val isForLines get() = true
	override fun run(panel: LogPanel) = Unit
	override fun actionPerformed(e: AnActionEvent) {
		if (panel(e) == null) return
		JBPopupFactory.getInstance().createActionGroupPopup("Severities", LogActions.severities(), e.dataContext, JBPopupFactory.ActionSelectionAid.NUMBERING, true).showInBestPositionFor(e.dataContext)
	}
}

class ShowAllLines : LogAction() {
	override fun run(panel: LogPanel) = panel.filter("Show All Severities") { it.copy(severities = Severity.entries.toSet()) }
}

class InvertSeverities : LogAction() {
	override fun run(panel: LogPanel) = panel.filter("Invert Severities") { it.copy(severities = Severity.entries.toSet() - it.severities) }
}

class RegexInLog : LogToggle() {
	override fun isOn(panel: LogPanel) = panel.filter.isRegex
	override fun run(panel: LogPanel) = panel.filter { it.copy(isRegex = !it.isRegex) }
}

class SinksOfLog : LogAction() {
	override val isForLines get() = true
	override fun update(e: AnActionEvent, panel: LogPanel) {
		val hidden = panel.sinks.count { panel.filter.shown(it).isEmpty() }
		Toggleable.setSelected(e.presentation, panel.filter.hidden.isNotEmpty())
		if (e.isFromActionToolbar) {
			e.presentation.setText(if (hidden > 0) "Sinks, $hidden Hidden" else "Sinks", false)
			e.presentation.putClientProperty(ActionUtil.SHOW_TEXT_IN_TOOLBAR, true)
		}
	}

	override fun run(panel: LogPanel) = SinksPopup(panel).show(null)
	override fun actionPerformed(e: AnActionEvent) {
		SinksPopup(panel(e) ?: return).show(e.inputEvent?.component?.takeIf { e.isFromActionToolbar })
	}
}

abstract class ForLine : LogAction() {
	final override fun isEnabled(panel: LogPanel) = panel.entry?.let(::isEnabled) == true
	protected open fun isEnabled(entry: LogEntry) = true

	protected open fun nameFor(entry: LogEntry): String? = null

	override fun update(e: AnActionEvent, panel: LogPanel) {
		if (e.isFromContextMenu) e.presentation.setText(nameFor(panel.entry ?: return) ?: return, false)
	}

	final override fun run(panel: LogPanel) {
		run(panel, panel.entry ?: return)
	}
	protected abstract fun run(panel: LogPanel, entry: LogEntry)

	protected fun sinkOf(entry: LogEntry) = plain(entry.sink).ifEmpty { "(No Sink)" }
}

class CopyEntry : ForLine() {
	override fun run(panel: LogPanel, entry: LogEntry) = panel.copy(entry.asText())
}

class CopyMessage : ForLine() {
	override val isForLines get() = true
	override fun run(panel: LogPanel, entry: LogEntry) = panel.copy(entry.message)
}

class CopyBacktrace : ForLine() {
	override fun isEnabled(entry: LogEntry) = entry.backtrace.isNotEmpty()
	override fun run(panel: LogPanel, entry: LogEntry) = panel.copy(entry.backtrace)
}

class HideSeverity : ForLine() {
	override fun nameFor(entry: LogEntry) = entry.severity.title
	override fun run(panel: LogPanel, entry: LogEntry) = panel.hide(entry.severity.title) { it.copy(severities = it.severities - entry.severity) }
}

class HideSink : ForLine() {
	override fun nameFor(entry: LogEntry) = "Sink ${sinkOf(entry)}"
	override fun run(panel: LogPanel, entry: LogEntry) = panel.hide("Sink ${sinkOf(entry)}") { filter -> filter.withSinks(listOf(entry.sink)) { emptySet() } }
}

class HideBoth : ForLine() {
	override fun nameFor(entry: LogEntry) = "${entry.severity.title} in ${sinkOf(entry)}"
	override fun run(panel: LogPanel, entry: LogEntry) = panel.hide("${entry.severity.title} in ${sinkOf(entry)}") { filter -> filter.withSinks(listOf(entry.sink)) { filter.shown(it) - entry.severity } }
}

class OnlySink : ForLine() {
	override fun nameFor(entry: LogEntry) = "Show Only Sink ${sinkOf(entry)}"
	override fun run(panel: LogPanel, entry: LogEntry) = panel.filter("Show Only Sink ${sinkOf(entry)}") { it.only(entry.sink, panel.sinks) }
}

class FoldLines : LogAction() {
	override fun isEnabled(panel: LogPanel) = panel.place?.let { it.count > 1 } == true
	override fun update(e: AnActionEvent, panel: LogPanel) {
		e.presentation.text = if (panel.place?.let { it.count > 1 && !it.isFolded } == true) "Collapse Repeated Lines" else "Expand Repeated Lines"
	}

	override fun run(panel: LogPanel) {
		panel.place?.let { panel.fold(it.position, !it.isFolded) }
	}
}

class FoldAllLines : LogAction() {
	override fun isEnabled(panel: LogPanel) = panel.settings.isFolding
	override fun run(panel: LogPanel) = panel.table.refold { foldAll(true) }
}

class UnfoldAllLines : LogAction() {
	override fun isEnabled(panel: LogPanel) = panel.settings.isFolding
	override fun run(panel: LogPanel) = panel.table.refold { foldAll(false) }
}

class RelativeTimes : LogToggle() {
	override val isForLines get() = true
	override fun isOn(panel: LogPanel) = panel.settings.isRelative
	override fun run(panel: LogPanel) {
		panel.settings.isRelative = !panel.settings.isRelative
		panel.showSettings()
	}
}

class RepeatedLines : LogToggle() {
	override fun isOn(panel: LogPanel) = panel.settings.isFolding
	override fun run(panel: LogPanel) {
		panel.settings.isFolding = !panel.settings.isFolding
		panel.showSettings()
	}
}

class DetailsOfLog : LogAction() {
	override fun isEnabled(panel: LogPanel) = panel.entry != null
	override fun run(panel: LogPanel) = panel.openDetails()
}

class ShowColumn(private val column: LogColumn) : LogToggle(), DumbAware {
	init {
		templatePresentation.text = column.title
	}

	override fun isOn(panel: LogPanel) = column in panel.settings.columns
	override fun run(panel: LogPanel) {
		panel.settings.columns = panel.settings.columns.let { if (column in it) it - column else it + column }
		panel.showSettings()
	}
}

class PreviousLine : LogAction() {
	init {
		templatePresentation.text = "Previous Line"
		templatePresentation.icon = AllIcons.Actions.Back
	}

	override fun isEnabled(panel: LogPanel) = panel.canStep(-1)
	override fun run(panel: LogPanel) = panel.step(-1)
}

class NextLine : LogAction() {
	init {
		templatePresentation.text = "Next Line"
		templatePresentation.icon = AllIcons.Actions.Forward
	}

	override fun isEnabled(panel: LogPanel) = panel.canStep(1)
	override fun run(panel: LogPanel) = panel.step(1)
}

abstract class ToScreen(private val at: Double, private val isSelection: Boolean) : LogAction() {
	override val isForLines get() = true
	override fun run(panel: LogPanel) = panel.toScreen(at, isSelection)
}

class ScrollToTop : ToScreen(0.0, false)
class ScrollToCenter : ToScreen(0.5, false)
class ScrollToBottom : ToScreen(1.0, false)
class SelectTop : ToScreen(0.0, true)
class SelectMiddle : ToScreen(0.5, true)
class SelectBottom : ToScreen(1.0, true)
