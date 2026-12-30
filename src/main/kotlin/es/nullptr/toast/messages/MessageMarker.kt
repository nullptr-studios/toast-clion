package es.nullptr.toast.messages

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.editor.markup.GutterIconRenderer
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.fileEditor.impl.LoadTextUtil
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.ui.popup.ListSeparator
import com.intellij.openapi.ui.popup.PopupStep
import com.intellij.openapi.ui.popup.util.BaseListPopupStep
import com.intellij.openapi.util.IconLoader
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.awt.RelativePoint
import com.intellij.util.concurrency.AppExecutorUtil
import es.nullptr.toast.markers.EditorMarkers
import es.nullptr.toast.markers.LineMarker
import es.nullptr.toast.notify
import es.nullptr.toast.project.ToastProject
import java.awt.event.MouseEvent
import javax.swing.Icon

data class MessageMarker(val mention: Mention, val others: List<Place>, val isDeclaredHere: Boolean) {
	private fun of(vararg roles: MessageRole) = others.filter { it.mention.role in roles }
	private val senders get() = of(MessageRole.SENDS)
	private val listeners get() = of(MessageRole.LISTENS)
	private val isEvent get() = mention.kind == MessageKind.EVENT

	val ghost: String?
		get() = when (mention.role) {
			MessageRole.DECLARES -> listOf(count(senders, if (isEvent) "sent" else "fired"), count(listeners, "listened to")).joinToString(", ")
			MessageRole.SENDS -> if (listeners.isEmpty()) "no listeners in this project" else "→ " + names(listeners)
			MessageRole.LISTENS -> if (senders.isEmpty()) null else "← " + names(senders)
			MessageRole.HANDLES -> "← ${mention.name}" + if (senders.isEmpty()) "" else " from ${names(senders)}"
		}

	private fun count(places: List<Place>, what: String) = when (places.size) {
		0 -> "never $what"
		1 -> "$what once"
		else -> "$what in ${places.size} places"
	}

	private fun names(places: List<Place>): String {
		val files = places.map { it.file.name }.distinct()
		return files.take(SHOWN).joinToString() + if (files.size > SHOWN) " and ${files.size - SHOWN} more" else ""
	}

	companion object {
		private const val SHOWN = 2

		fun find(project: Project, file: VirtualFile, text: CharSequence): List<MessageMarker> {
			val mentions = MessageScanner.scan(file.extension, text)
			if (mentions.isEmpty()) return emptyList()
			val messages = Messages(project)
			return mentions.groupBy { it.kind to it.name }.flatMap { (key, here) ->
				val (kind, name) = key
				val isDeclaredHere = here.any { it.role == MessageRole.DECLARES }
				if (!isDeclaredHere && !messages.isKnown(kind, name)) return@flatMap emptyList()
				val all = messages.places(kind, name).filter { it.file != file } + here.map { Place(file, it) }
				here.map { mention -> MessageMarker(mention, all.filter { it.file != file || it.mention.offset != mention.offset || it.mention.role != mention.role }.sortedBy { it.mention.role }, isDeclaredHere) }
			}.sortedBy { it.mention.offset }
		}

		fun lines(project: Project, file: VirtualFile, text: CharSequence): List<LineMarker> =
			find(project, file, text).map { LineMarker(it.mention.offset, if (it.mention.role == MessageRole.HANDLES) it.mention.handler.length else it.mention.name.length, it.ghost, MessageIcon(project, it)) }
	}
}

private data class MessageIcon(private val project: Project, private val marker: MessageMarker) : GutterIconRenderer() {
	private val mention get() = marker.mention

	override fun getIcon(): Icon = ICONS.getValue(mention.kind to if (mention.role == MessageRole.HANDLES) MessageRole.LISTENS else mention.role)
	override fun getAlignment() = Alignment.LEFT
	override fun isNavigateAction() = true
	override fun getPopupMenuActions() = EditorMarkers.menu(project)

	override fun getTooltipText(): String {
		val what = if (mention.kind == MessageKind.EVENT) "event" else "signal"
		return when (mention.role) {
			MessageRole.DECLARES -> "The $what ${mention.name}. Click to see who uses it"
			MessageRole.SENDS -> "${if (mention.kind == MessageKind.EVENT) "Sends" else "Fires"} the $what ${mention.name}. Click to see who listens"
			MessageRole.LISTENS -> "Listens to the $what ${mention.name}. Click to see where it comes from"
			MessageRole.HANDLES -> "Called for the $what ${mention.name}. Click to see where it comes from"
		}
	}

	override fun getClickAction(): AnAction = object : DumbAwareAction() {
		override fun actionPerformed(e: AnActionEvent) {
			val click = e.inputEvent as? MouseEvent
			ReadAction.nonBlocking<List<Target>> { targets() }.expireWith(ToastProject.of(project)).finishOnUiThread(ModalityState.nonModal()) { show(it, click) }
				.submit(AppExecutorUtil.getAppExecutorService())
		}
	}

	private class Target(val section: String, val text: String, val icon: Icon?, val place: OpenFileDescriptor)

	private fun targets(): List<Target> {
		val texts = HashMap<VirtualFile, CharSequence>()
		val found = marker.others.filter { it.file.isValid }.map { place ->
			val text = texts.getOrPut(place.file) { LoadTextUtil.loadText(place.file) }
			val at = place.mention.offset.coerceIn(0, text.length)
			val line = text.subSequence(0, at).count { it == '\n' } + 1
			val code = text.subSequence(text.lastIndexOf('\n', at - 1) + 1, text.indexOf('\n', at).let { if (it < 0) text.length else it }).trim()
			Target(SECTIONS.getValue(place.mention.role), "${place.file.name}:$line   ${code.take(80)}", place.file.fileType.icon, OpenFileDescriptor(project, place.file, at))
		}
		if (marker.isDeclaredHere || marker.others.any { it.mention.role == MessageRole.DECLARES }) return found
		val declaration = Messages(project).declaration(mention.kind, mention.name) ?: return found
		return listOf(Target(SECTIONS.getValue(MessageRole.DECLARES), declaration.file.name, declaration.file.fileType.icon, declaration)) + found
	}

	private fun show(targets: List<Target>, click: MouseEvent?) {
		if (targets.isEmpty()) return notify(project, "Nothing else uses ${mention.name}", "No other code or scene in this project does.", com.intellij.notification.NotificationType.INFORMATION)
		targets.singleOrNull()?.let { return it.place.navigate(true) }
		val popup = JBPopupFactory.getInstance().createListPopup(object : BaseListPopupStep<Target>(mention.name, targets) {
			override fun getTextFor(value: Target) = value.text
			override fun getIconFor(value: Target) = value.icon
			override fun isSpeedSearchEnabled() = true
			override fun getSeparatorAbove(value: Target): ListSeparator? = value.section.takeIf { targets.getOrNull(targets.indexOf(value) - 1)?.section != it }?.let { ListSeparator(it) }
			override fun onChosen(value: Target, finalChoice: Boolean): PopupStep<*>? = doFinalStep { value.place.navigate(true) }
		})
		if (click != null) popup.show(RelativePoint(click)) else popup.showInFocusCenter()
	}

	private companion object {
		val SECTIONS = mapOf(MessageRole.DECLARES to "Declared", MessageRole.SENDS to "Sent", MessageRole.LISTENS to "Listened To", MessageRole.HANDLES to "Handled")
		val ICONS = MessageKind.entries.flatMap { kind ->
			listOf(MessageRole.DECLARES, MessageRole.SENDS, MessageRole.LISTENS).map { role -> (kind to role) to IconLoader.getIcon("/icons/gutter/${kind.name.lowercase()}_${role.name.lowercase()}.svg", MessageIcon::class.java) }
		}.toMap()
	}
}
