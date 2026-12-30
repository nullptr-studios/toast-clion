package es.nullptr.toast.form

import com.intellij.openapi.Disposable

object AssetBrowserPage {
	const val KEY = "editor/asset_browser"
	private const val PREFIX = "editor.asset_browser."

	private fun flag(id: String, default: Boolean, name: String, description: String) = Setting("$PREFIX$id", SettingType.BOOL, false, default, name, description, kind = SettingKind.USER)
	private fun choice(id: String, default: Long, name: String, options: List<String>, description: String = "") = Setting("$PREFIX$id", SettingType.INT, false, default, name, description, kind = SettingKind.USER, options = options)

	val DISPLAY = listOf(
		flag("show_tags", true, "Show tags", "Tag chips under the name of each asset card"),
		flag("show_type_badge", true, "Show type badge", "The colored type chip over each preview"),
		choice("card_size", 1, "Card size", listOf("Small", "Medium", "Large")),
		flag("show_core", true, "Show core://", "The read-only engine assets"),
		flag("show_cache", false, "Show cache://", "Files the engine generates: manifests, thumbnails, compiled output"),
	)
	val BEHAVIOR = listOf(
		choice("sort_by", 0, "Sort by", listOf("Name", "Type", "Modified"), "Modified lists the most recently changed assets first"),
		flag("folders_first", true, "Folders first", "When off, folders are listed after the assets"),
		choice("search_scope", 0, "Search in", listOf("Everywhere", "Current folder"), "Current folder searches the selected folder and everything under it"),
		flag("confirm_delete", true, "Confirm delete", "Ask before deleting assets and folders"),
		Setting("${PREFIX}hidden_patterns", SettingType.STRING, true, emptyList<String>(), "Hidden patterns", "Comma separated, * and ? wildcards, matched against file and folder names. e.g. *.bak, _wip*", kind = SettingKind.USER),
	)
	val SETTINGS = DISPLAY + BEHAVIOR

	fun create(files: FormFiles, editor: FormPage, everything: List<SettingValue>, parent: Disposable) = SettingsPage(KEY, "Asset Browser", files, editor, SETTINGS, listOf(TagsTable.FILE), everything) {
		val tags = TagsTable(files, parent)
		listOf(
			FormSection("asset_browser/tags", "Tags", emptyList(), table = tags.component, onRefresh = tags::refresh),
			FormSection("asset_browser/display", "Display", DISPLAY.map { FormRow.of(files, it, parent) }),
			FormSection("asset_browser/behavior", "Behavior", BEHAVIOR.map { if (it.isList) patterns(files, it, parent) else FormRow.of(files, it, parent) }),
		)
	}

	private fun patterns(files: FormFiles, setting: Setting, parent: Disposable) = FormRow(SettingValue(files, setting), TextWidget(parent, 28, { (it as? List<*>).orEmpty().joinToString(", ") }) { text ->
		text.split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
	}, description = setting.description + ".")
}
