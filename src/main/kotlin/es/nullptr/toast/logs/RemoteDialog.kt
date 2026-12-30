package es.nullptr.toast.logs

import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.progress.runBlockingCancellable
import com.intellij.openapi.project.Project
import com.intellij.notification.NotificationType
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.DoubleClickListener
import com.intellij.ui.SearchTextField
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.TableUtil
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.Align
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.table.TableView
import com.intellij.util.text.DateFormatUtil
import com.intellij.util.ui.ColumnInfo
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.ListTableModel
import es.nullptr.toast.ToastScope
import es.nullptr.toast.notify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.event.MouseEvent
import java.nio.file.Path
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.ListSelectionModel
import javax.swing.SortOrder
import javax.swing.event.DocumentEvent

class RemoteDialog(private val project: Project, address: String = RemoteLogs.address, private val folder: Path? = Sessions.folder()?.resolve("remote"), private val connect: (address: String, folder: Path) -> RemoteLogs = { at, to -> RemoteLogs(at, to) }) : DialogWrapper(project) {
	val address = JBTextField(address, 30)
	val filter = SearchTextField(false)
	val button = JButton("Connect")
	private val model = ListTableModel<RemoteLog>(arrayOf(
		column("Host", { it.host }, compareBy { it.host.lowercase() }), column("User", { it.user }, compareBy { it.user.lowercase() }),
		column("Started", { DateFormatUtil.formatPrettyDateTime(it.start.toEpochMilli()) }, compareBy { it.start }),
		column("Duration", { length(it.duration * 1000) }, compareBy { it.duration }), column("Size", { StringUtil.formatFileSize(it.size) }, compareBy { it.size })), emptyList(), 2, SortOrder.DESCENDING)
	val table = TableView(model)
	private var remote: RemoteLogs? = null
	private var logs = emptyList<RemoteLog>()
	private var asking: Job? = null

	init {
		title = "Remote Logs"
		setOKButtonText("Open")
		table.setShowGrid(false)
		table.selectionModel.selectionMode = ListSelectionModel.SINGLE_SELECTION
		table.selectionModel.addListSelectionListener { isOKActionEnabled = table.selectedObject != null }
		table.emptyText.text = "Connect to see the sessions"
		table.emptyText.appendLine("Your ssh-agent signs you in", SimpleTextAttributes.GRAYED_ATTRIBUTES, null)
		filter.textEditor.emptyText.text = "Host or user"
		filter.addDocumentListener(object : DocumentAdapter() {
			override fun textChanged(e: DocumentEvent) = fill()
		})
		button.addActionListener { ask() }
		this.address.addActionListener { ask() }
		object : DoubleClickListener() {
			override fun onDoubleClick(event: MouseEvent): Boolean {
				if (table.selectedObject == null) return false
				doOKAction()
				return true
			}
		}.installOn(table)
		init()
		isOKActionEnabled = false
		Disposer.register(disposable) { asking?.cancel() }
	}

	private fun column(name: String, text: (RemoteLog) -> String, order: Comparator<RemoteLog>) = object : ColumnInfo<RemoteLog, String>(name) {
		override fun valueOf(item: RemoteLog) = text(item)
		override fun getComparator() = order
	}

	public override fun createCenterPanel(): JComponent = panel {
		row("Server:") {
			cell(address).align(AlignX.FILL).resizableColumn()
			cell(button)
		}
		row { cell(filter).align(AlignX.FILL) }
		row { scrollCell(table).align(Align.FILL) }.resizableRow()
	}.apply { preferredSize = JBUI.size(640, 420) }

	override fun getPreferredFocusedComponent() = address
	override fun getDimensionServiceKey() = "es.nullptr.toast.kenzo.RemoteLogs"

	override fun createDefaultActions() {
		super.createDefaultActions()
		okAction.putValue(DEFAULT_ACTION, null)
	}

	fun ask() {
		val folder = folder ?: return
		if (!RemoteLogs.isAddress(address.text)) return setErrorInfoAll(listOf(ValidationInfo("It isn't an address like http://logs.example.com:8080", address)))
		setErrorInfoAll(emptyList())
		RemoteLogs.address = address.text.trim()
		val remote = connect(address.text, folder).also { this.remote = it }
		logs = emptyList()
		fill()
		table.emptyText.text = "Loading\u2026"
		table.setPaintBusy(true)
		button.isEnabled = false
		asking?.cancel()
		asking = ToastScope.of(project).launch(Dispatchers.EDT + ModalityState.any().asContextElement()) {
			var problem: String? = "Can't get the sessions"
			try {
				val found = withContext(Dispatchers.IO) { remote.list() }
				if (this@RemoteDialog.remote === remote) logs = found
				problem = null
			} catch (e: RemoteException) {
				problem = e.message
			} finally {
				if (!isDisposed && this@RemoteDialog.remote === remote) answered(problem)
			}
		}
	}

	private fun answered(problem: String?) {
		table.setPaintBusy(false)
		button.isEnabled = true
		button.text = if (problem == null) "Refresh" else "Connect"
		table.emptyText.text = problem ?: if (logs.isEmpty()) "There are no sessions" else "No sessions match the filter"
		fill()
	}

	private fun fill() {
		val words = filter.text.trim().split(' ').filter { it.isNotEmpty() }
		model.items = logs.filter { log -> words.all { log.host.contains(it, true) || log.user.contains(it, true) } }
		TableUtil.ensureSelectionExists(table)
	}

	override fun doOKAction() {
		val log = table.selectedObject ?: return
		val remote = remote ?: return
		super.doOKAction()
		download(project, remote, log)
	}

	companion object {
		fun download(project: Project, remote: RemoteLogs, log: RemoteLog, onDone: (LogSource) -> Unit = { LogToolWindow.open(project, it) }) = object : Task.Backgroundable(project, "Downloading log of ${log.host}", true) {
			private var file: Path? = null

			override fun run(indicator: ProgressIndicator) {
				indicator.isIndeterminate = true
				file = try {
					runBlockingCancellable {
						remote.download(log) { done, total ->
							if (total > 0) {
								indicator.isIndeterminate = false
								indicator.fraction = done.toDouble() / total
							}
							indicator.text2 = StringUtil.formatFileSize(done)
						}
					}
				} catch (e: RemoteException) {
					notify(project, "Can't open the remote log", plain(e.message.orEmpty()), NotificationType.WARNING)
					return
				}
			}

			override fun onSuccess() {
				onDone(LogSource.Saved(file ?: return, "${log.user}@${log.host} ${DateFormatUtil.formatPrettyDateTime(log.start.toEpochMilli())}"))
			}
		}.queue()
	}
}
