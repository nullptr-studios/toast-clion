package es.nullptr.toast.form

import com.intellij.openapi.Disposable
import com.intellij.ide.actions.UndoRedoAction
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.ComponentValidator
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.DslComponentProperty
import com.intellij.ui.dsl.builder.VerticalComponentGap
import com.intellij.ui.dsl.gridLayout.UnscaledGaps
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.FlowLayout
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import javax.swing.DefaultComboBoxModel
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.event.DocumentEvent

abstract class Widget {
	abstract val component: JComponent

	abstract val value: Any?

	var onChange: (value: Any, isTyping: Boolean) -> Unit = { _, _ -> }

	open val isCleared: Boolean get() = false

	var onClear: () -> Unit = {}

	var onFocus: (Boolean) -> Unit = {}

	var onEnter: () -> Unit = {}

	var problem: String? = null

	abstract fun show(value: Any?)

	open fun setEnabled(isEnabled: Boolean) = UIUtil.setEnabled(component, isEnabled, true)

	open fun check() = Unit

	protected var isShowing = false

	protected fun quietly(action: () -> Unit) {
		isShowing = true
		try {
			action()
		} finally {
			isShowing = false
		}
	}

	protected fun hearFocus(component: JComponent) = component.addFocusListener(object : FocusAdapter() {
		override fun focusGained(e: FocusEvent) = onFocus(true)
		override fun focusLost(e: FocusEvent) {
			if (!e.isTemporary) onFocus(false)
		}
	})

	protected fun validator(parent: Disposable, component: JComponent, find: () -> String?): ComponentValidator =
		ComponentValidator(parent).withValidator { if (component.isEnabled) (find() ?: problem)?.let { ValidationInfo(it, component) } else null }.installOn(component)
}

class CheckWidget(parent: Disposable, text: String) : Widget() {
	override val component = JBCheckBox(text)
	override val value: Any get() = component.isSelected
	private val validator = validator(parent, component) { null }

	init {
		component.addActionListener { onChange(component.isSelected, false) }
	}

	override fun show(value: Any?) {
		component.isSelected = value == true
	}

	override fun check() = validator.revalidate()
}

class TextWidget(parent: Disposable, columns: Int, private val print: (Any?) -> String, private val parse: (String) -> Any?) : Widget() {
	class Wrong(val message: String)

	override val component = JBTextField(columns)
	override val value: Any? get() = parse(component.text).takeIf { it !is Wrong }
	override val isCleared: Boolean get() = parse(component.text) == null
	private val validator = validator(parent, component) { (parse(component.text) as? Wrong)?.message }

	init {
		component.putClientProperty(UndoRedoAction.IGNORE_SWING_UNDO_MANAGER, true)
		hearFocus(component)
		component.document.addDocumentListener(object : DocumentAdapter() {
			override fun textChanged(e: DocumentEvent) {
				if (isShowing) return
				validator.revalidate()
				if (isCleared) onClear() else value?.let { onChange(it, true) }
			}
		})
		component.addActionListener { onEnter() }
	}

	override fun show(value: Any?) = quietly {
		component.text = print(value)
		component.caretPosition = minOf(component.caretPosition, component.text.length)
	}

	override fun check() = validator.revalidate()
}

class NumbersWidget(parent: Disposable, names: List<String>, separator: String, private val type: SettingType, min: Double?) : Widget() {
	val fields = names.map { TextWidget(parent, if (type == SettingType.INT) 3 else 6, { Numbers.print(it) }) { text -> Numbers.parse(text, type, min, null, null) } }
	override val component = JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply { isOpaque = false }
	override val value: Any? get() = fields.map { it.value ?: return null }

	init {
		component.putClientProperty(DslComponentProperty.VISUAL_PADDINGS, UnscaledGaps(top = 3, left = if (names[0].isEmpty()) 3 else 0, bottom = 3, right = 3))
		component.putClientProperty(DslComponentProperty.VERTICAL_COMPONENT_GAP, VerticalComponentGap(top = true, bottom = true))
		fields.forEachIndexed { i, field ->
			if (i > 0) component.add(JBLabel(separator).apply { border = JBUI.Borders.empty(0, 4) })
			if (names[i].isNotEmpty()) component.add(JBLabel(names[i]).apply {
				border = JBUI.Borders.emptyRight(4)
				foreground = UIUtil.getContextHelpForeground()
			})
			component.add(field.component)
			field.onChange = { _, isTyping -> value?.let { onChange(it, isTyping) } }
			field.onFocus = { onFocus(it) }
		}
	}

	override fun show(value: Any?) = fields.forEachIndexed { i, field ->
		val part = (value as? List<*>)?.getOrNull(i)
		if (field.value == null || field.value != part) field.show(part)
	}

	override fun check() = fields.forEachIndexed { i, field ->
		field.problem = problem.takeIf { i == 0 }
		field.check()
	}
}

class ChoiceWidget(parent: Disposable, private val items: List<Item>) : Widget() {
	class Item(val value: Any, val text: String, val icon: Icon? = null) {
		override fun toString() = text
	}

	override val component = ComboBox<Item>()
	override val value: Any? get() = (component.selectedItem as? Item)?.value
	private val validator = validator(parent, component) { null }

	init {
		component.isSwingPopup = false
		component.model = DefaultComboBoxModel(items.toTypedArray())
		component.renderer = object : ColoredListCellRenderer<Item>() {
			override fun customizeCellRenderer(list: JList<out Item>, value: Item?, index: Int, selected: Boolean, hasFocus: Boolean) {
				append(value?.text.orEmpty())
				icon = value?.icon
			}
		}
		component.addActionListener { if (!isShowing) value?.let { onChange(it, false) } }
	}

	override fun show(value: Any?) = quietly {
		val item = items.find { it.value == value }
		component.model = DefaultComboBoxModel((if (item != null || value == null || value == "") items else listOf(Item(value, value.toString())) + items).toTypedArray())
		component.selectedItem = item ?: if (value == null || value == "") null else component.getItemAt(0)
	}

	override fun check() = validator.revalidate()
}

class AssetWidget(parent: Disposable, files: FormFiles, type: String) : Widget() {
	override val component = AssetBox(files.project, type, parent)
	override val value: Any get() = component.value

	init {
		component.onChange = { onChange(it, false) }
	}

	override fun show(value: Any?) {
		component.value = value as? String ?: ""
	}

	override fun setEnabled(isEnabled: Boolean) {
		component.isEnabled = isEnabled
	}
}

object Numbers {
	fun parse(text: String, type: SettingType, min: Double?, max: Double?, default: Any?, isBlankFine: Boolean = false): Any? {
		val plain = text.trim()
		if (plain.isEmpty()) return if (isBlankFine) null else TextWidget.Wrong(if (default == null) "Enter a number" else "Enter a number. The default is ${print(default)}")
		val number: Number? = if (type == SettingType.INT) plain.toLongOrNull() else plain.takeIf { it.last().isDigit() || it.last() == '.' }?.toDoubleOrNull()?.takeIf { it.isFinite() }
		if (number == null) return TextWidget.Wrong(if (type == SettingType.INT) "Enter a whole number" else "Enter a number")
		val value = number.toDouble()
		if (min != null && value < min || max != null && value > max) return TextWidget.Wrong(range(min, max))
		return number
	}

	private fun range(min: Double?, max: Double?) = when {
		min == null -> "It can't be more than ${print(max)}"
		max == null -> if (min == 0.0) "It can't be negative" else "It can't be less than ${print(min)}"
		else -> "Enter a number between ${print(min)} and ${print(max)}"
	}

	fun printAll(value: Any?): String = (value as? List<*>).orEmpty().joinToString(" ", transform = ::print)

	fun parseAll(text: String, count: Int): List<Double>? =
		text.split(' ', ',', '\t').filter { it.isNotEmpty() }.map { parse(it, SettingType.FLOAT, null, null, null) as? Double ?: return null }.takeIf { it.size == count }

	fun print(value: Any?): String = when (value) {
		is Double -> TomlText.float(value).removeSuffix(".0")
		null -> ""
		else -> value.toString()
	}
}

