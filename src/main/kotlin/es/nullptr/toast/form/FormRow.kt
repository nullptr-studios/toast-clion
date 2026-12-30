package es.nullptr.toast.form

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.impl.ActionButton
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.util.text.HtmlChunk
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.Panel
import com.intellij.ui.dsl.builder.RightGap
import com.intellij.ui.dsl.builder.Row
import com.intellij.util.ui.JBUI
import java.awt.Dimension

class FormRow(val value: FormValue, val widget: Widget, private val unit: String = "", private val description: String = "", private val isWide: Boolean = false, key: String = "") {
	private var row: Row? = null
	private var known: Any? = null
	private var hasShown = false

	private var visit = Any()
	private var isTyping = false

	private val reset = object : DumbAwareAction("Restore Default", null, AllIcons.General.Reset) {
		override fun getActionUpdateThread() = ActionUpdateThread.EDT
		override fun actionPerformed(e: AnActionEvent) {
			value.reset(Any())
			refresh(true)
		}
	}
	private val button = ActionButton(reset, reset.templatePresentation.clone(), ActionPlaces.UNKNOWN, Dimension(JBUI.scale(22), JBUI.scale(22))).apply { isVisible = false }

	private val words = "${value.label} ${key.ifEmpty { value.path.joinToString(".") }} $description"

	init {
		widget.onFocus = { hasFocus ->
			if (!hasFocus) finish()
			if (hasFocus) visit = Any()
		}
		widget.onEnter = ::finish
		widget.onClear = { isTyping = true }
		widget.onChange = { new, typing ->
			isTyping = typing
			value.set(new, typing, if (typing) visit else Any())
		}
	}

	private fun finish() {
		if (!isTyping) return
		isTyping = false
		if (widget.isCleared) value.reset(visit) else widget.value?.let { value.set(it, false, visit) }
	}

	fun addTo(panel: Panel) {
		val content: Row.() -> Unit = {
			val field = cell(widget.component)
			if (isWide) field.align(AlignX.FILL).resizableColumn()
			if (description.isNotEmpty()) widget.component.toolTipText = HtmlChunk.text(description).toString().replace("\n", "<br>").let { "<html>$it</html>" }
			if (unit.isNotEmpty()) {
				field.gap(RightGap.SMALL)
				label(unit)
			}
			cell(button)
		}
		row = if (widget is CheckWidget) panel.row(init = content) else panel.row("${value.label}:", content)
	}

	fun refresh(isEditable: Boolean) {
		val now = value.current
		if (!hasShown || now != known) {
			if (!hasShown || widget.value != now) widget.show(now)
			known = now
			hasShown = true
		}
		widget.problem = value.problem
		widget.setEnabled(isEditable)
		widget.check()
		button.isVisible = isEditable && value.isChanged
	}

	fun show(isVisible: Boolean) {
		row?.visible(isVisible)
		button.isVisible = isVisible && value.isChanged
	}

	fun matches(text: String) = matches(words, text)

	companion object {
		private fun matches(words: String, text: String) = text.split(' ').all { words.contains(it, ignoreCase = true) }

		fun matches(setting: Setting, text: String) = matches("${SettingPages.label(setting)} ${setting.key} ${setting.description}", text)

		fun of(files: FormFiles, setting: Setting, parent: Disposable): FormRow {
			val value = SettingValue(files, setting)
			val default = setting.default
			val number = { text: String -> Numbers.parse(text, setting.type, setting.min, setting.max, default, default == null) }
			val widget: Widget = when {
				setting.isList -> when (setting.type) {
					SettingType.INT, SettingType.FLOAT -> ListWidget(if (setting.type == SettingType.INT) 0L else 0.0, Numbers::print) { Numbers.parse(it, setting.type, null, null, null).takeIf { item -> item is Number } }
					SettingType.STRING, SettingType.ASSET -> ListWidget("", Any?::toString) { it }
					SettingType.BOOL -> ListWidget(false, Any?::toString) { it.trim().lowercase().toBooleanStrictOrNull() }
					else -> ListWidget(setting.emptyVector(), Numbers::printAll) { Numbers.parseAll(it, setting.type.components) }
				}
				setting.options.isNotEmpty() && setting.type == SettingType.INT -> ChoiceWidget(parent, setting.options.mapIndexed { i, name -> ChoiceWidget.Item(i.toLong(), name) })
				setting.options.isNotEmpty() && setting.type == SettingType.STRING -> ChoiceWidget(parent, setting.options.map { ChoiceWidget.Item(it, it) })
				else -> when (setting.type) {
					SettingType.BOOL -> CheckWidget(parent, value.label)
					SettingType.INT, SettingType.FLOAT -> TextWidget(parent, 8, Numbers::print, number)
					SettingType.STRING -> TextWidget(parent, 28, { it as? String ?: "" }) { it }
					SettingType.ASSET -> AssetWidget(parent, files, setting.assetType)
					else -> NumbersWidget(parent, listOf("X", "Y", "Z", "W").take(setting.type.components), " ", SettingType.FLOAT, null)
				}
			}
			if (default == null && widget is TextWidget) widget.component.emptyText.text = "Default"
			return FormRow(value, widget, setting.unit, listOfNotNull(setting.description.trim().ifEmpty { null }?.let { if (it.last().isLetterOrDigit() || it.last() == ')') "$it." else it }, "Applies on restart.".takeIf { setting.requiresRestart }).joinToString(" "), key = setting.key)
		}
	}
}
