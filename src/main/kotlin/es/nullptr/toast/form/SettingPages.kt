package es.nullptr.toast.form

import java.util.Locale

class SettingCard(val key: String, val title: String) {
	val normal = ArrayList<Setting>()
	val advanced = ArrayList<Setting>()
	val debug = ArrayList<Setting>()
	val all: List<Setting> get() = normal + advanced + debug
}

class SettingPage(val key: String, val title: String) {
	val cards = ArrayList<SettingCard>()
}

object SettingPages {
	const val PROJECT = "project"
	const val GAME = "game"
	const val EDITOR = "editor"
	const val PHYSICS = "physics"

	const val LAYER_NAMES = "physics.layers.names"
	const val LAYER_ABBREVIATIONS = "physics.layers.abbreviations"

	val FLAT = setOf(PROJECT, GAME, "assets")

	private const val MAX_TICK_RATE = "project.max_tick_rate"
	private val PAGE_OF_GROUP = mapOf("gameplay" to GAME)
	private val TITLES = mapOf(PROJECT to "Project", GAME to "Game", "ui" to "UI", "renderer" to "Rendering", EDITOR to "Editor")
	private val ACRONYMS = setOf("gi", "ui", "hdr", "ssr", "ssao", "taa", "fxaa", "rt", "ao", "lod", "fov", "ik", "hud", "vfx", "sdf", "pbr")

	fun pretty(name: String): String = if (name.lowercase() in ACRONYMS) name.uppercase(Locale.ROOT) else name.replace('_', ' ').replaceFirstChar { it.titlecase(Locale.ROOT) }

	private fun prettyPath(path: String) = path.split('.').filter { it.isNotEmpty() }.joinToString(" / ", transform = ::pretty)

	fun label(setting: Setting): String = setting.name.ifEmpty { pretty(setting.id.substringAfterLast('.')) }

	private fun page(key: String) = if (key == MAX_TICK_RATE) GAME else key.substringBefore('.').let { PAGE_OF_GROUP[it] ?: it }

	fun build(settings: List<Setting>, names: Map<String, String> = emptyMap()): List<SettingPage> {
		fun title(group: String) = names[group]?.takeIf { it.isNotBlank() } ?: pretty(group)
		val all = settings.filter { it.key != LAYER_NAMES && it.key != LAYER_ABBREVIATIONS && it.kind != SettingKind.HIDDEN }
		val groups = all.filter { it.kind != SettingKind.USER }.groupBy({ page(it.key) }, { it.group }).mapValues { it.value.toSet().size }
		val pages = LinkedHashMap<String, SettingPage>()
		for (setting in all) {
			val isPreference = setting.kind == SettingKind.USER
			val key = if (isPreference) EDITOR else page(setting.key)
			val page = pages.getOrPut(key) { SettingPage(key, TITLES[key] ?: title(key)) }
			val part = setting.id.substringBeforeLast('.', "")
			val isShared = (groups[key] ?: 0) > 1 || isPreference && setting.group != EDITOR
			val name = when {
				setting.key == MAX_TICK_RATE -> "Timing"
				part.isEmpty() -> if (isShared) title(setting.group) else "General"
				else -> if (isShared) "${title(setting.group)} / ${prettyPath(part)}" else prettyPath(part)
			}
			val cardKey = "${setting.group}/$part"
			val card = page.cards.find { it.key == cardKey } ?: SettingCard(cardKey, name).also { page.cards += it }
			when (setting.kind) {
				SettingKind.ADVANCED -> card.advanced
				SettingKind.DEBUG -> card.debug
				else -> card.normal
			} += setting
		}
		for (card in pages.values.flatMap { it.cards }) if (card.normal.isEmpty()) (card.advanced.ifEmpty { card.debug }).let {
			card.normal += it
			it.clear()
		}
		return pages.values.sortedBy { it.key == EDITOR }
	}
}
