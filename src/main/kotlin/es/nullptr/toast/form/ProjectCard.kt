package es.nullptr.toast.form

import com.intellij.openapi.Disposable
import com.intellij.ui.JBColor
import com.intellij.util.ui.ColorIcon
import com.intellij.util.ui.JBUI
import java.awt.Color

object ProjectCard {
	private val COLORS = linkedMapOf(
		"Red" to JBColor(0xDB3B4B, 0xDB5C5C), "Orange" to JBColor(0xE66D17, 0xE08855), "Yellow" to JBColor(0xC27D04, 0xD6AE58), "Green" to JBColor(0x208A3C, 0x5FAD65),
		"Cyan" to JBColor(0x238E82, 0x24A394), "Blue" to JBColor(0x3574F0, 0x548AF7), "Magenta" to JBColor(0x834DF0, 0xA571E6), "Beige" to JBColor(0x8C7A5B, 0xBCAE8E))

	private val icons: List<String> by lazy { ProjectCard::class.java.getResource("/form/lucide.txt")?.readText()?.lines()?.filter { it.isNotEmpty() }.orEmpty() }

	fun rows(files: FormFiles, parent: Disposable): List<FormRow> {
		fun text(value: ManifestText, check: (String) -> String? = { null }, columns: Int = 28, description: String = "") =
			FormRow(value, TextWidget(parent, columns, { it as? String ?: "" }) { text -> check(text)?.let(TextWidget::Wrong) ?: text }, description = description, isWide = columns > 30)
		fun plain(label: String, vararg path: String) = ManifestText(files, path.toList(), label)
		return listOf(
			text(ManifestText(files, listOf("name"), "Name", true, ::checkName), ::checkName),
			FormRow(ManifestVersion(files), NumbersWidget(parent, listOf("", "", ""), ".", SettingType.INT, 0.0)),
			text(ManifestText(files, listOf("id"), "Id", false, ::checkId), ::checkId, description = "Such as com.studio.game. Extensions and saved data know the project by it."),
			text(plain("Developer", "author")),
			text(ManifestText(files, listOf("namespace"), "Namespace", false, ::checkNamespace), ::checkNamespace, description = "What the types and settings of its code start with."),
			FormRow(plain("Icon", "Metadata", "icon"), ChoiceWidget(parent, icons.map { ChoiceWidget.Item(it, it) })),
			FormRow(plain("Color", "Metadata", "color"), ChoiceWidget(parent, COLORS.map { (name, color) -> ChoiceWidget.Item(name, name, ColorIcon(JBUI.scale(14), color)) })),
			text(plain("Description", "Metadata", "description"), columns = 40),
		)
	}

	fun loading(files: FormFiles, parent: Disposable): List<FormRow> = listOf(
		FormRow(ManifestOption(files, "order", "Order", 0L), TextWidget(parent, 8, Numbers::print) { Numbers.parse(it, SettingType.INT, -128.0, 127.0, 0L) }, description = "Extensions with a higher number load first."),
		FormRow(ManifestOption(files, "after_dependencies", "Load after everything else", false), CheckWidget(parent, "Load after everything else")),
		FormRow(ManifestOption(files, "editor_only", "Only in the editor", false), CheckWidget(parent, "Only in the editor"), description = "It has no C++ library, and games run without it."),
	)

	private fun checkName(text: String): String? = if (text.isBlank()) "The project needs a name" else null

	fun checkId(text: String): String? = when {
		text.isEmpty() -> "The project needs an id"
		text.all { it in 'a'..'z' || it in '0'..'9' || it in "._-" } -> null
		else -> "Only lowercase letters, digits, dots, dashes and _"
	}

	fun checkNamespace(text: String): String? = when {
		text.isEmpty() -> null
		text[0] !in 'a'..'z' -> "Start with a lowercase letter"
		text.all { it in 'a'..'z' || it in '0'..'9' || it == '_' } -> null
		else -> "Only lowercase letters, digits and _"
	}
}
