package es.nullptr.toast.assets

import com.intellij.notification.NotificationType
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.command.undo.UndoManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.newvfs.events.VFileCopyEvent
import com.intellij.openapi.vfs.newvfs.events.VFileCreateEvent
import com.intellij.openapi.util.Key
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileContentChangeEvent
import com.intellij.openapi.vfs.newvfs.events.VFileDeleteEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.vfs.newvfs.events.VFileMoveEvent
import com.intellij.openapi.vfs.newvfs.events.VFilePropertyChangeEvent
import es.nullptr.toast.editor.EditorConnection
import es.nullptr.toast.notify
import es.nullptr.toast.project.ToastProject
import java.io.IOException

class MetaSync(private val project: Project) : BulkFileListener {
	private fun isOurs(event: VFileEvent) = !event.isFromRefresh && event.requestor != this && event.requestor != null && !UndoManager.getInstance(project).isUndoOrRedoInProgress

	private fun isInProject(file: VirtualFile): Boolean {
		val dir = ToastProject.of(project).dir ?: return false
		return VfsUtilCore.isAncestor(dir, file, true)
	}

	override fun before(events: List<VFileEvent>) {
		if (project.isDisposed) return
		for (event in events) {
			if (event !is VFileDeleteEvent || !isOurs(event) || event.file.isDirectory || MetaFile.isMeta(event.file) || !isInProject(event.file)) continue
			event.file.putUserData(DELETED, event.file.parent)
		}
	}

	override fun after(events: List<VFileEvent>) {
		if (project.isDisposed) return
		for (event in events) {
			if (!isOurs(event)) continue
			when (event) {
				is VFileDeleteEvent -> event.file.getUserData(DELETED)?.takeIf { it.isValid }?.let { MetaFile.find(it, event.file.name) }?.let { meta -> change("deleted", event.file.name) { meta.delete(this) } }
				is VFileCopyEvent, is VFileCreateEvent -> event.file?.takeIf { MetaFile.isMeta(it) && isInProject(it) }?.let(::copied)
				is VFileContentChangeEvent -> if (event.isFromSave && !MetaFile.isMeta(event.file) && isInProject(event.file)) MetaFile.of(event.file)?.let(MetaFile::touch)
				is VFileMoveEvent -> moved(event)
				is VFilePropertyChangeEvent -> if (event.isRename) renamed(event)
			}
		}
		if (events.any(::changesAssets)) EditorConnection.of(project).assetsChanged()
	}

	private fun changesAssets(event: VFileEvent): Boolean {
		if (event is VFileContentChangeEvent || event is VFilePropertyChangeEvent && !event.isRename) return false
		val file = event.file ?: return false
		val asset = if (event is VFileDeleteEvent) file.parent ?: return false else file
		return !event.isFromRefresh && ToastProject.of(project).roots.any { VfsUtilCore.isAncestor(it.dir, asset, false) }
	}

	private fun moved(event: VFileMoveEvent) {
		val file = event.file
		if (file.isDirectory || MetaFile.isMeta(file) || !isInProject(event.oldParent)) return
		val meta = MetaFile.find(event.oldParent, file.name) ?: return
		if (change("moved", file.name) {
				requireFree(event.newParent, meta.name)
				meta.move(this, event.newParent)
			}) return
		change("moved back", file.name) { file.move(this, event.oldParent) }
	}

	private fun renamed(event: VFilePropertyChangeEvent) {
		val file = event.file
		val old = event.oldValue as String
		if (file.isDirectory || MetaFile.isMeta(file) || !isInProject(file)) return
		val meta = MetaFile.find(file.parent, old) ?: return
		val name = "${file.name}.${MetaFile.EXTENSION}"
		if (change("renamed", old) {
				requireFree(file.parent, name)
				meta.rename(this, name)
			}) return
		change("renamed back", file.name) { file.rename(this, old) }
	}

	private fun copied(meta: VirtualFile) = DumbService.getInstance(project).smartInvokeLater {
		if (!meta.isValid) return@smartInvokeLater
		val uid = MetaFile.read(meta)?.uid ?: return@smartInvokeLater
		if (AssetIndex.of(project).allWith(uid).any { it.meta != meta }) MetaFile.edit(meta, "uid", Uid.random())
	}

	private fun requireFree(dir: VirtualFile, name: String) {
		if (dir.findChild(name) != null) throw IOException("There's a $name in ${dir.name} already. Delete it if nothing uses it")
	}

	private fun change(what: String, name: String, work: () -> Unit): Boolean = try {
		WriteAction.run<IOException> { work() }
		true
	} catch (e: IOException) {
		notify(project, "The .meta of $name couldn't be $what", e.localizedMessage.orEmpty(), NotificationType.ERROR)
		false
	}

	private companion object {
		val DELETED = Key.create<VirtualFile>("es.nullptr.toast.meta.deleted")
	}
}
