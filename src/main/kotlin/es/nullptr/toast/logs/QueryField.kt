package es.nullptr.toast.logs

import com.intellij.icons.AllIcons
import com.intellij.ide.util.PropertiesComponent
import com.intellij.lang.Language
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CustomShortcutSet
import com.intellij.openapi.actionSystem.impl.ActionButton
import com.intellij.openapi.actionSystem.ActionToolbar
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.LanguageTextField
import com.intellij.util.Alarm
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.components.BorderLayoutPanel
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import javax.swing.JComponent
import javax.swing.JPanel

class QueryField(private val project: Project, private val words: QueryWords, parent: Disposable, private val onChange: (String) -> Unit, private val onDone: () -> Unit) : BorderLayoutPanel() {
	private val typing = Alarm(parent)
	private val properties = PropertiesComponent.getInstance(project)

	val editor = LanguageTextField(QueryLanguage, project, "", true)
	val target: JComponent get() = editor

	var text: String
		get() = editor.text
		set(value) {
			editor.text = value
		}

	var isRegex = false
		set(value) {
			if (field == value) return
			field = value
			val language = if (value) Language.findLanguageByID("RegExp") else QueryLanguage
			val type = language?.associatedFileType ?: PlainTextFileType.INSTANCE
			editor.setNewDocumentAndFileType(type, prepared(LanguageTextField.createDocument(editor.text, language ?: PlainTextFileType.INSTANCE.language, project, LanguageTextField.SimpleDocumentCreator())))
			updateHint()
		}

	private val clear: JComponent = button(Clear()).apply { isVisible = false }

	init {
		isOpaque = false
		prepared(editor.document)
		editor.border = JBUI.Borders.empty()
		editor.addSettingsProvider {
			it.setBorder(JBUI.Borders.empty())
			it.backgroundColor = UIUtil.getPanelBackground()
		}
		editor.setShowPlaceholderWhenFocused(true)
		updateHint()
		editor.addDocumentListener(object : DocumentListener {
			override fun documentChanged(event: DocumentEvent) {
				typing.cancelAllRequests()
				typing.addRequest({ onChange(editor.text) }, 200)
				clear.isVisible = event.document.textLength > 0
			}
		})
		editor.addFocusListener(object : FocusAdapter() {
			override fun focusLost(e: FocusEvent) = remember()
		})
		addToLeft(button(History()))
		addToCenter(JPanel(GridBagLayout()).apply {
			isOpaque = false
			add(editor, GridBagConstraints().apply {
				fill = GridBagConstraints.HORIZONTAL
				weightx = 1.0
			})
		})
		addToRight(clear)
		Done().registerCustomShortcutSet(CustomShortcutSet.fromString("ENTER", "ESCAPE", "DOWN"), editor)
	}

	private fun button(action: DumbAwareAction) = ActionButton(action, null, ActionPlaces.TOOLWINDOW_CONTENT, ActionToolbar.NAVBAR_MINIMUM_BUTTON_SIZE)

	private fun prepared(document: Document) = document.also { it.putUserData(QueryWords.KEY, words) }

	private fun updateHint() = editor.setPlaceholder(if (isRegex) "Regular expression" else "Filter by text, sink:Render, -without, \"a phrase\"…")

	private fun remember() {
		val text = editor.text.trim()
		if (text.isNotEmpty()) properties.setList(HISTORY, (listOf(text) + history() - "").distinct().take(20))
	}

	private fun history(): List<String> = properties.getList(HISTORY).orEmpty()

	private inner class History : DumbAwareAction("Recent Filters", null, AllIcons.Actions.SearchWithHistory) {
		override fun getActionUpdateThread() = ActionUpdateThread.EDT
		override fun actionPerformed(e: AnActionEvent) {
			remember()
			val entries = history().ifEmpty { return JBPopupFactory.getInstance().createMessage("No recent filters").showUnderneathOf(this@QueryField) }
			JBPopupFactory.getInstance().createPopupChooserBuilder(entries).setItemChosenCallback {
				text = it
				editor.requestFocusInWindow()
			}.createPopup().showUnderneathOf(this@QueryField)
		}
	}

	private inner class Clear : DumbAwareAction("Clear", null, AllIcons.Actions.Close) {
		init {
			templatePresentation.hoveredIcon = AllIcons.Actions.CloseHovered
		}

		override fun getActionUpdateThread() = ActionUpdateThread.EDT
		override fun actionPerformed(e: AnActionEvent) {
			remember()
			text = ""
			editor.requestFocusInWindow()
		}
	}

	private inner class Done : DumbAwareAction() {
		override fun getActionUpdateThread() = ActionUpdateThread.EDT
		override fun update(e: AnActionEvent) {
			e.presentation.isEnabled = com.intellij.codeInsight.lookup.LookupManager.getInstance(project).activeLookup == null
		}

		override fun actionPerformed(e: AnActionEvent) = onDone()
	}

	private companion object {
		const val HISTORY = "es.nullptr.toast.kenzo.filters"
	}
}
