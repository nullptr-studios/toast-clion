package es.nullptr.toast.logs

import com.intellij.ide.CopyProvider
import com.intellij.ide.OccurenceNavigator
import com.intellij.ide.OccurenceNavigator.OccurenceInfo
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.DataKey
import com.intellij.openapi.actionSystem.DataSink
import com.intellij.openapi.actionSystem.PlatformDataKeys
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.invokeLater
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.StatusBar
import com.intellij.pom.Navigatable
import com.intellij.ui.ClickListener
import com.intellij.ui.DoubleClickListener
import com.intellij.ui.PopupHandler
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.components.JBLabel
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.components.BorderLayoutPanel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.awt.datatransfer.StringSelection
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.io.IOException
import java.nio.file.Path
import java.text.NumberFormat
import java.util.concurrent.RejectedExecutionException
import javax.swing.JComponent
import javax.swing.KeyStroke

sealed interface LogSource {
	val name: String

	data class Server(val server: LogServer = LogServer(), override val name: String = server.toString()) : LogSource
	data class Saved(val file: Path, override val name: String = file.fileName.toString()) : LogSource
}

class LogSettings(private val properties: PropertiesComponent) {
	private fun flag(name: String, isOn: Boolean) = object : kotlin.properties.ReadWriteProperty<Any?, Boolean> {
		override fun getValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>) = properties.getBoolean("es.nullptr.toast.kenzo.$name", isOn)
		override fun setValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>, value: Boolean) = properties.setValue("es.nullptr.toast.kenzo.$name", value, isOn)
	}

	var isRelative by flag("relative", false)
	var isFolding by flag("folding", true)

	var severities: Set<Severity>
		get() = properties.getList(SEVERITIES)?.mapNotNull { name -> Severity.entries.find { it.name == name } }?.toSet() ?: LogFilter().severities
		set(value) = properties.setList(SEVERITIES, value.map { it.name })

	var columns: Set<LogColumn>
		get() = LogColumn.entries.toSet() - properties.getList(HIDDEN).orEmpty().mapNotNull { name -> LogColumn.entries.find { it.name == name } }.toSet()
		set(value) = properties.setList(HIDDEN, (LogColumn.entries - value).map { it.name })

	private companion object {
		const val SEVERITIES = "es.nullptr.toast.logs.severities"
		const val HIDDEN = "es.nullptr.toast.kenzo.hiddenColumns"
	}
}

class LogPanel(val project: Project, val source: LogSource = LogSource.Server()) : SimpleToolWindowPanel(false, true), CopyProvider, OccurenceNavigator, Disposable {
	enum class State { SEARCHING, CONNECTED, DISCONNECTED, LOADING, LOADED, FAILED }

	private class Info(val counts: Map<String, List<Int>>, val files: Set<String>, val size: Int, val dropped: Int, val origin: Long?, val isWrong: Boolean)

	private val worker = AppExecutorUtil.createBoundedApplicationPoolExecutor("Kenzo", 1)
	private val store = LogStore(if (source is LogSource.Saved) 500_000 else 100_000)

	val settings = LogSettings(PropertiesComponent.getInstance(project))
	val table = LogTable(this)

	var details: LogDetails? = null
		private set
	private val status = JBLabel().apply {
		foreground = UIUtil.getContextHelpForeground()
		border = JBUI.Borders.empty(0, 8)
	}

	private val lock = Any()
	private var waiting = ArrayList<LogEntry>()
	private var startsOver = false
	private var isScheduled = false

	@Volatile
	var filter = LogFilter(settings.severities)
		private set

	private var info = Info(emptyMap(), emptySet(), 0, 0, null, false)
	val counts: Map<String, List<Int>> get() = info.counts
	val sinks: Set<String> get() = info.counts.keys

	var state = if (source is LogSource.Saved) State.LOADING else State.SEARCHING
		private set
	private var problem = ""

	private var loaded = 0.0

	val listeners = com.intellij.util.containers.ContainerUtil.createLockFreeCopyOnWriteList<() -> Unit>()

	val query = QueryField(project, object : QueryWords {
		override val sinks get() = this@LogPanel.sinks
		override val files get() = info.files
	}, this, { text -> filter { it.copy(text = text) } }) { table.requestFocusInWindow() }

	init {
		store.filter(filter)
		table.folds.isOn = settings.isFolding
		table.showColumns(settings.columns)
		table.selectionModel.addListSelectionListener { if (!it.valueIsAdjusting && !isRefreshing) selected() }
		object : DoubleClickListener() {
			override fun onDoubleClick(event: MouseEvent): Boolean {
				if (table.isArrow(event.point)) return false
				if (entry == null) return false
				openDetails()
				return true
			}
		}.installOn(table)
		object : ClickListener() {
			override fun onClick(event: MouseEvent, clickCount: Int): Boolean {
				if (!table.isArrow(event.point)) return false
				val row = table.folds.at(table.rowAtPoint(event.point))
				fold(row.position, !row.isFolded)
				return true
			}
		}.installOn(table)
		table.registerKeyboardAction({ foldSelected(false) }, KeyStroke.getKeyStroke(KeyEvent.VK_RIGHT, 0), JComponent.WHEN_FOCUSED)
		table.registerKeyboardAction({ foldSelected(true) }, KeyStroke.getKeyStroke(KeyEvent.VK_LEFT, 0), JComponent.WHEN_FOCUSED)
		table.registerKeyboardAction({ openDetails() }, KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), JComponent.WHEN_FOCUSED)
		PopupHandler.installPopupMenu(table, LogActions.popup(), "KenzoPopup")

		val manager = ActionManager.getInstance()
		toolbar = manager.createActionToolbar("Kenzo", LogActions.side(), false).apply { targetComponent = table }.component
		val filters = manager.createActionToolbar("KenzoFilters", LogActions.filters(), true).apply { targetComponent = table }
		val top = BorderLayoutPanel().apply {
			border = JBUI.Borders.customLineBottom(JBUI.CurrentTheme.ToolWindow.borderColor())
			addToCenter(query)
			addToRight(BorderLayoutPanel().addToCenter(status).addToRight(filters.component))
		}
		val pane = ScrollPaneFactory.createScrollPane(table, true)
		table.markErrors(pane)
		setContent(BorderLayoutPanel().addToTop(top).addToCenter(pane))
		describe()
	}

	fun start(scope: CoroutineScope): Job = when (source) {
		is LogSource.Server -> LogClient(scope, source.server, onState = { isConnected -> changed { if (isConnected) State.CONNECTED else if (state == State.SEARCHING) state else State.DISCONNECTED } }, onLogs = ::receive).start()
		is LogSource.Saved -> scope.launch(Dispatchers.IO) {
			var isFirst = true
			try {
				LogCsv.read(source.file) { logs, done ->
					ensureActive()
					receive(logs, isFirst)
					isFirst = false
					changed {
						loaded = done
						if (done < 1) State.LOADING else State.LOADED
					}
				}
				changed { State.LOADED }
			} catch (e: IOException) {
				changed {
					problem = e.message ?: "It can't be read"
					State.FAILED
				}
			}
		}
	}.also { job -> Disposer.register(this) { job.cancel() } }

	private fun changed(next: () -> State) = invokeLater(ModalityState.any()) {
		if (isClosed) return@invokeLater
		state = next()
		describe()
	}

	private fun work(task: () -> Unit) = try {
		worker.execute(task)
	} catch (_: RejectedExecutionException) {
	}

	fun receive(logs: List<LogEntry>, isFirst: Boolean) {
		synchronized(lock) {
			if (isFirst) {
				waiting = ArrayList()
				startsOver = true
			}
			waiting.addAll(logs)
			if (isScheduled) return
			isScheduled = true
		}
		work {
			val (new, over) = synchronized(lock) {
				isScheduled = false
				(waiting to startsOver).also {
					waiting = ArrayList()
					startsOver = false
				}
			}
			if (over) store.startOver()
			val added = store.add(new)
			show(if (over) null else added, over)
		}
	}

	private fun show(added: List<LogEntry>?, isOther: Boolean = false) {
		val lines = added ?: ArrayList(store.visible)
		val info = Info(store.counts, store.files, store.size, store.dropped, store.origin, store.filter.isWrong)
		invokeLater(ModalityState.any()) {
			if (isClosed) return@invokeLater
			val hasNewSinks = info.counts.size != this.info.counts.size
			this.info = info
			if (isOther) {
				table.folds.forget()
				undos.removeAll { it.isClear }
			}
			refresh(lines, added != null)
			if (hasNewSinks) table.fitSinks(sinks)
			describe()
		}
	}

	private var isRefreshing = false

	private fun refresh(lines: List<LogEntry>, onlyAdded: Boolean) {
		val follows = isFollowing
		isRefreshing = true
		try {
			if (onlyAdded) table.append(lines) else {
				table.replace(lines)
				position = if (entry == null) -1 else table.lines.indexOfLast { it === entry }
				if (position >= 0) table.folds.rowOf(position).let { table.setRowSelectionInterval(it, it) } else entry = null
			}
		} finally {
			isRefreshing = false
		}
		if (follows) toEnd()
		if (isPaused && !isAtEnd()) isPaused = false
		showDetails()
	}

	private fun isAtEnd(): Boolean = table.visibleRect.let { it.y + it.height >= (table.rowCount - 1) * table.rowHeight }

	private fun toEnd() {
		if (table.rowCount > 0) table.scrollRectToVisible(table.getCellRect(table.rowCount - 1, 0, true))
	}

	private var isPaused = false

	var isFollowing: Boolean
		get() = !isPaused && isAtEnd()
		set(value) {
			isPaused = !value
			if (value) toEnd()
		}

	var entry: LogEntry? = null
		private set

	private var position = -1

	val place: Folds.Row? get() = table.selectedRow.takeIf { it in 0 until table.rowCount }?.let(table.folds::at)

	private fun selected() {
		val row = place ?: return
		if (position !in row.position until row.position + (if (row.isFolded) row.count else 1)) {
			position = row.position
			entry = table.lines.getOrNull(position)
		}
		isPaused = table.selectedRow != table.rowCount - 1
		showDetails()
	}

	private fun showDetails() {
		val details = details ?: return
		val group = if (position >= 0) table.folds.placeOf(position) else null
		details.show(entry, if (entry == null) "" else "${number(position + 1)} of ${number(table.lines.size)}" + if (group == null) "" else ", repeated ${group.first} of ${group.second}")
	}

	fun openDetails() {
		if (entry == null || details != null) return
		val shown = LogDetails(this)
		details = shown
		Disposer.register(shown) { details = null }
		showDetails()
		shown.open()
	}

	fun select(position: Int, opens: Boolean = false) {
		if (position !in table.lines.indices) return
		if (opens) table.folds.at(table.folds.rowOf(position)).let { if (it.isFolded) table.refold { fold(position, false) } }
		this.position = position
		entry = table.lines[position]
		val row = table.folds.rowOf(position)
		table.setRowSelectionInterval(row, row)
		table.scrollRectToVisible(table.getCellRect(row, 0, true))
		selected()
	}

	fun canStep(by: Int) = position >= 0 && position + by in table.lines.indices
	fun step(by: Int) = select(position + by)

	fun fold(position: Int, isFolded: Boolean) = table.refold { fold(position, isFolded) }
	private fun foldSelected(isFolded: Boolean) = place?.takeIf { it.count > 1 && it.isFolded != isFolded }?.let { fold(it.position, isFolded) }

	private class Undo(val name: String, val isClear: Boolean, val run: () -> Unit)

	private val undos = ArrayDeque<Undo>()
	val undoName: String? get() = undos.lastOrNull()?.name

	private fun canUndo(name: String, isClear: Boolean = false, run: () -> Unit) {
		if (isClear) undos.removeAll { it.isClear }
		undos.addLast(Undo(name, isClear, run))
		if (undos.size > 30) undos.removeFirst()
	}

	fun undo() {
		undos.removeLastOrNull()?.run?.invoke()
	}

	fun filter(name: String? = null, change: (LogFilter) -> LogFilter) {
		val before = filter
		val wanted = change(before)
		if (wanted == before) return
		if (name != null) canUndo(name) { filter { it.copy(severities = before.severities, hidden = before.hidden) } }
		filter = wanted
		settings.severities = wanted.severities
		query.isRegex = wanted.isRegex
		work { if (filter === wanted && store.filter(wanted) { filter !== wanted }) show(null) }
	}

	fun hide(name: String, change: (LogFilter) -> LogFilter) {
		filter("Hide $name", change)
		StatusBar.Info.set("Hid ${plain(name)}. Undo brings it back", project)
	}

	fun clear() {
		if (info.size == 0) return
		canUndo("Clear", true) {
			work {
				store.restore()
				show(null)
			}
		}
		work {
			store.clear()
			show(null)
		}
	}

	fun timeOf(entry: LogEntry): String = if (settings.isRelative) LogTimes.offset(entry.nanos, info.origin ?: entry.nanos) else LogTimes.clock(entry.nanos)

	fun count(severity: Severity): Int = info.counts.values.sumOf { it[severity.ordinal] }

	fun showSettings() {
		table.showColumns(settings.columns)
		if (table.folds.isOn != settings.isFolding) {
			table.folds.isOn = settings.isFolding
			table.refold { reset(table.lines) }
		}
		table.repaint()
	}

	private fun number(value: Int) = NumberFormat.getIntegerInstance().format(value)

	private fun describe() {
		val shown = table.lines.size
		val lines = if (shown != info.size) "${number(shown)} of ${number(info.size)}" else if (shown == 1) "1 line" else "${number(shown)} lines"
		status.text = listOfNotNull(when (state) {
			State.LOADING -> "Loading, ${(loaded * 100).toInt()}%"
			State.DISCONNECTED -> "Disconnected"
			else -> null
		}, lines.takeIf { info.size > 0 }).joinToString(" \u00b7 ")
		status.toolTipText = if (info.dropped > 0) "${number(info.dropped)} older lines were dropped to save memory" else null
		table.setPaintBusy(state == State.LOADING)

		val empty = table.emptyText
		empty.clear()
		when {
			info.size > 0 && info.isWrong -> empty.setText("The regular expression isn't complete")
			info.size > 0 -> {
				empty.setText("No lines match the filter")
				empty.appendLine("Show all lines", com.intellij.ui.SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES) { showAll() }
			}
			state == State.LOADING -> empty.setText("Loading\u2026")
			state == State.LOADED -> empty.setText("The session has no lines")
			state == State.FAILED -> empty.setText("Can't read the session: $problem")
			state == State.CONNECTED -> empty.setText("Connected, waiting for logs")
			source is LogSource.Server && source.server.host != null -> empty.setText("Waiting for ${plain(source.name)}")
			else -> {
				empty.setText("Waiting for the engine")
				empty.appendLine("Its logs show here while the Toast editor or a game runs")
			}
		}
		listeners.forEach { it() }
	}

	fun showAll() {
		query.text = ""
		filter("Show All") { LogFilter() }
	}

	fun open(entry: LogEntry) {
		if (entry.file.isEmpty()) return
		LogLinks.navigate(project, entry.file, entry.line, this) { StatusBar.Info.set("${plain(entry.location)} isn't in this project", project) }
	}

	fun copy(text: String) = CopyPasteManager.getInstance().setContents(StringSelection(text))

	override fun uiDataSnapshot(sink: DataSink) {
		super.uiDataSnapshot(sink)
		sink[KEY] = this
		sink[PlatformDataKeys.COPY_PROVIDER] = this
		val selected = entry?.takeIf { it.file.isNotEmpty() } ?: return
		sink[CommonDataKeys.NAVIGATABLE] = object : Navigatable {
			override fun navigate(requestFocus: Boolean) = open(selected)
			override fun canNavigate() = true
			override fun canNavigateToSource() = true
		}
	}

	override fun getActionUpdateThread() = ActionUpdateThread.EDT
	override fun isCopyVisible(context: DataContext) = true
	override fun isCopyEnabled(context: DataContext) = table.selectedRowCount > 0

	override fun performCopy(context: DataContext) = copy(table.selectedRows.flatMap { row ->
		val place = table.folds.at(row)
		if (table.selectedRowCount == 1) listOfNotNull(entry) else table.lines.subList(place.position, place.position + if (place.isFolded) place.count else 1)
	}.joinToString("\n\n") { it.asText() })

	private fun error(isForward: Boolean) = table.nextError(if (position < 0 && !isForward) table.lines.size else position, isForward)
	override fun hasNextOccurence() = error(true) >= 0
	override fun hasPreviousOccurence() = error(false) >= 0
	override fun goNextOccurence() = go(true)
	override fun goPreviousOccurence() = go(false)
	override fun getNextOccurenceActionName() = "Next Error"
	override fun getPreviousOccurenceActionName() = "Previous Error"

	private fun go(isForward: Boolean): OccurenceInfo? {
		select(error(isForward), true)
		return null
	}

	fun toScreen(at: Double, isSelection: Boolean) {
		val seen = table.visibleRect
		if (table.rowCount == 0 || seen.height < table.rowHeight) return
		if (isSelection) {
			val first = (seen.y + table.rowHeight - 1) / table.rowHeight
			val last = minOf((seen.y + seen.height) / table.rowHeight, table.rowCount) - 1
			select(table.folds.at(first + ((last - first) * at).toInt().coerceAtLeast(0)).position)
		} else {
			val y = table.selectedRow.coerceAtLeast(0) * table.rowHeight - ((seen.height - table.rowHeight) * at).toInt()
			table.scrollRectToVisible(java.awt.Rectangle(seen.x, y.coerceIn(0, maxOf(table.height - seen.height, 0)), 1, seen.height))
		}
	}

	private var isClosed = false

	override fun dispose() {
		isClosed = true
		worker.shutdownNow()
	}

	companion object {
		val KEY = DataKey.create<LogPanel>("es.nullptr.toast.kenzo")
	}
}
