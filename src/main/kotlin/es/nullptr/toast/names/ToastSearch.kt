package es.nullptr.toast.names

import com.intellij.ide.actions.searcheverywhere.FoundItemDescriptor
import com.intellij.ide.actions.searcheverywhere.SearchEverywhereContributor
import com.intellij.ide.actions.searcheverywhere.SearchEverywhereContributorFactory
import com.intellij.ide.actions.searcheverywhere.WeightedSearchEverywhereContributor
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.IconLoader
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.codeStyle.NameUtil
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.util.Processor
import com.intellij.util.indexing.FileBasedIndex
import com.intellij.util.text.matching.MatchingMode
import es.nullptr.toast.assets.AssetIndex
import es.nullptr.toast.messages.MessageIndex
import es.nullptr.toast.messages.MessageKind
import es.nullptr.toast.messages.MessageRole
import es.nullptr.toast.messages.Messages
import es.nullptr.toast.project.ToastProject
import es.nullptr.toast.project.isGenerated
import es.nullptr.toast.view.NodeIcons
import es.nullptr.toast.view.FileIcons
import javax.swing.Icon
import javax.swing.JList
import javax.swing.ListCellRenderer

data class ToastItem(val name: String, val place: String, val kind: Kind, val type: String, val file: VirtualFile, val offset: Int) {
	enum class Kind { NODE, SIGNAL, EVENT, ASSET }

	fun icon(project: Project): Icon? = when (kind) {
		Kind.NODE -> NodeIcons.of(project, type)
		Kind.SIGNAL -> SIGNAL
		Kind.EVENT -> EVENT
		Kind.ASSET -> FileIcons.any(project, file)
	}

	companion object {
		private val SIGNAL = IconLoader.getIcon("/icons/gutter/signal_declares.svg", ToastItem::class.java)
		private val EVENT = IconLoader.getIcon("/icons/gutter/event_declares.svg", ToastItem::class.java)

		fun process(project: Project, pattern: String, use: (ToastItem, Int) -> Boolean) {
			if (pattern.isBlank() || DumbService.isDumb(project) || ToastProject.of(project).manifest == null) return
			val matcher = NameUtil.buildMatcher("*$pattern", MatchingMode.IGNORE_CASE)
			fun offer(item: ToastItem) = use(item, matcher.matchingDegree(item.name))
			for (asset in AssetIndex.of(project).all) {
				ProgressManager.checkCanceled()
				if ((matcher.matches(asset.name) || matcher.matches(asset.uri)) && !offer(ToastItem(asset.name, asset.uri, Kind.ASSET, asset.type, asset.file, 0))) return
			}
			val messages = Messages(project)
			for (key in FileBasedIndex.getInstance().getAllKeys(MessageIndex.NAME, project)) {
				ProgressManager.checkCanceled()
				val (kind, name) = key.split(' ', limit = 2).takeIf { it.size == 2 } ?: continue
				if (!matcher.matches(name)) continue
				for (place in messages.places(MessageKind.valueOf(kind), name)) {
					if (place.mention.role != MessageRole.DECLARES || isGenerated(project, place.file)) continue
					if (!offer(ToastItem(name, place.file.name, if (place.mention.kind == MessageKind.EVENT) Kind.EVENT else Kind.SIGNAL, "", place.file, place.mention.offset))) return
				}
			}
			OutlineIndex.process(project, OutlineIndex.NODES) { file, (name, type, offset) ->
				!matcher.matches(name) || offer(ToastItem(name, "${type.substringAfterLast("::")} in ${file.name}", Kind.NODE, type, file, offset.toInt()))
			}
		}
	}
}

class ToastSearch(private val project: Project) : WeightedSearchEverywhereContributor<ToastItem> {
	override fun getSearchProviderId() = ID
	override fun getGroupName() = "Toast"
	override fun getFullGroupName() = "Toast nodes, signals, events and assets"
	override fun getSortWeight() = 450
	override fun showInFindResults() = false
	override fun isShownInSeparateTab() = true
	override fun isDumbAware() = false

	override fun fetchWeightedElements(pattern: String, progress: ProgressIndicator, consumer: Processor<in FoundItemDescriptor<ToastItem>>) {
		val found = ReadAction.nonBlocking<List<FoundItemDescriptor<ToastItem>>> {
			val items = ArrayList<FoundItemDescriptor<ToastItem>>()
			ToastItem.process(project, pattern) { item, weight -> items.add(FoundItemDescriptor(item, weight)) }
			items.sortedByDescending { it.weight }.take(MOST)
		}.wrapProgress(progress).expireWith(ToastProject.of(project)).executeSynchronously().orEmpty()
		for (each in found) if (progress.isCanceled || !consumer.process(each)) return
	}

	override fun processSelectedItem(selected: ToastItem, modifiers: Int, searchText: String): Boolean {
		if (selected.file.isValid) OpenFileDescriptor(project, selected.file, selected.offset).navigate(true)
		return true
	}

	override fun getElementsRenderer(): ListCellRenderer<in ToastItem> = object : ColoredListCellRenderer<ToastItem>() {
		override fun customizeCellRenderer(list: JList<out ToastItem>, value: ToastItem, index: Int, selected: Boolean, hasFocus: Boolean) {
			icon = value.icon(project)
			append(value.name)
			append("  " + value.place, SimpleTextAttributes.GRAYED_ATTRIBUTES)
		}
	}

	class Factory : SearchEverywhereContributorFactory<ToastItem> {
		override fun isAvailable(project: Project) = ToastProject.of(project).manifest != null
		override fun createContributor(event: AnActionEvent): SearchEverywhereContributor<ToastItem> = ToastSearch(event.project!!)
	}

	companion object {
		const val ID = "es.nullptr.toast.search"
		private const val MOST = 500
	}
}
