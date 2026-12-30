package es.nullptr.toast.form

abstract class FormValue(protected val files: FormFiles, val file: String, val path: List<String>, val label: String) {
	val raw: Any? get() = files.toml(file)?.get(path)

	abstract val current: Any?

	open val isChanged: Boolean get() = false

	open val problem: String? get() = null

	abstract fun set(value: Any, isTyping: Boolean, group: Any?)

	open fun reset(group: Any?) = Unit

	protected fun change(group: Any?, edits: (TomlText) -> List<TextEdit>) = files.change(file, "Change '$label'", group, edits = edits)
}

class SettingValue(files: FormFiles, val setting: Setting) : FormValue(files, fileOf(setting), setting.id.split('.'), SettingPages.label(setting)) {
	override val current: Any? get() = raw?.let(setting::read) ?: setting.default
	override val isChanged: Boolean get() = raw.let { it != null && (setting.default == null || setting.read(it) != setting.default) }
	override val problem: String? get() = raw?.let { if (setting.read(it) == null) "The file has something else than ${typeName()} here" else null }

	private fun typeName(): String = if (setting.isList) "a list" else when (setting.type) {
		SettingType.BOOL -> "true or false"
		SettingType.INT -> "a whole number"
		SettingType.FLOAT -> "a number"
		SettingType.STRING -> "a text"
		SettingType.ASSET -> "an asset"
		else -> "${setting.type.components} numbers"
	}

	override fun set(value: Any, isTyping: Boolean, group: Any?) {
		if (value == setting.default && !isTyping) return reset(group)
		if (files.isKnown(file) && value == current && (raw != null || value == setting.default)) return
		change(group) { toml ->
			if (setting.isList) toml.setList(path, (value as List<*>).filterNotNull(), read = setting::readItem) { setting.write(it) }
			else toml.set(path, setting.write(value, toml.isLiteral(path) ?: true))
		}
	}

	override fun reset(group: Any?) {
		if (raw != null || !files.isKnown(file)) change(group) { it.remove(path) }
	}

	companion object {
		fun fileOf(setting: Setting) = (if (setting.kind == SettingKind.USER) "saveData/" else "") + "config/${setting.group}.toml"
	}
}

class ManifestText(files: FormFiles, path: List<String>, label: String, private val isRequired: Boolean = false, private val check: (String) -> String? = { null }) : FormValue(files, files.manifestPath, path, label) {
	override val current: String get() = raw as? String ?: ""
	override val problem: String? get() = if (raw == null || raw is String) check(current) else "The file has something else than a text here"

	override fun set(value: Any, isTyping: Boolean, group: Any?) {
		if (value == raw || check(value as String) != null || value.isEmpty() && raw == null && !isRequired) return
		change(group) { it.set(path, TomlText.quote(value, it.isLiteral(path) ?: false)) }
	}
}

class ManifestVersion(files: FormFiles) : FormValue(files, files.manifestPath, listOf("version"), "Version") {
	private val numbers get() = (raw as? List<*>)?.takeIf { it.size == 3 && it.all { part -> part is Long && part >= 0 } }
	override val current: List<Any?> get() = numbers ?: listOf(0L, 0L, 0L)
	override val problem: String? get() = if (raw == null || numbers != null) null else "The version is three numbers"

	override fun set(value: Any, isTyping: Boolean, group: Any?) {
		if (value == numbers) return
		change(group) { toml -> toml.setList(path, (value as List<*>).filterNotNull()) { it.toString() } }
	}
}

class ManifestOption(files: FormFiles, key: String, label: String, private val default: Any) : FormValue(files, files.manifestPath, listOf("Config", key), label) {
	private val valid get() = raw?.takeIf { it::class == default::class }
	override val current: Any get() = valid ?: default
	override val isChanged: Boolean get() = raw != null && valid != default
	override val problem: String? get() = if (raw != null && valid == null) "The file has something else than ${if (default is Boolean) "true or false" else "a whole number"} here" else null

	override fun set(value: Any, isTyping: Boolean, group: Any?) {
		if (value == default && !isTyping) return reset(group)
		if (value != current || raw == null && value != default) change(group) { it.set(path, value.toString()) }
	}

	override fun reset(group: Any?) {
		if (raw != null) change(group) { it.remove(path) }
	}
}
