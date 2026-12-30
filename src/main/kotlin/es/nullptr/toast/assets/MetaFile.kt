package es.nullptr.toast.assets

import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.command.CommandProcessor
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.newvfs.NewVirtualFile
import es.nullptr.toast.project.FlatToml
import java.io.IOException
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

data class Meta(val uid: String, val type: String, val source: String?)

object MetaFile {
	const val EXTENSION = "meta"
	private val STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSSSSS'Z'").withZone(ZoneOffset.UTC)

	fun isMeta(file: VirtualFile) = !file.isDirectory && file.extension == EXTENSION

	fun of(asset: VirtualFile): VirtualFile? = asset.parent?.findChild(asset.name + ".$EXTENSION")

	fun find(dir: VirtualFile, asset: String): VirtualFile? = "$asset.$EXTENSION".let { dir.findChild(it) ?: (dir as? NewVirtualFile)?.refreshAndFindChild(it) }

	private fun isOutdated(meta: VirtualFile): Boolean {
		val path = meta.fileSystem.getNioPath(meta) ?: return false
		if (Files.readAllBytes(path).contentEquals(meta.contentsToByteArray())) return false
		VfsUtil.markDirtyAndRefresh(true, false, false, meta)
		return true
	}

	fun parse(text: String): Meta? {
		val toml = FlatToml.parse(text) ?: return null
		val uid = toml.string("uid")?.takeIf(Uid::isValid) ?: return null
		return Meta(uid, toml.string("type")?.takeIf { it.isNotEmpty() } ?: return null, toml.string("source"))
	}

	fun read(meta: VirtualFile): Meta? = try {
		parse(VfsUtilCore.loadText(meta))
	} catch (_: IOException) {
		null
	}

	fun create(type: String): String = STAMP.format(Instant.now()).let { now -> "uid = \"${Uid.random()}\"\ntype = \"$type\"\ncreated_at = \"$now\"\nmodified_at = \"$now\"\n" }

	fun touch(meta: VirtualFile): Boolean = edit(meta, "modified_at", STAMP.format(Instant.now()))

	fun edit(meta: VirtualFile, key: String, value: String): Boolean = try {
		val documents = FileDocumentManager.getInstance()
		val open = documents.getCachedDocument(meta)
		val text = FlatToml.set(open?.text ?: VfsUtilCore.loadText(meta), key, value)
		if (text == null || !meta.isWritable || isOutdated(meta)) false
		else {
			WriteAction.run<IOException> {
				if (open == null) VfsUtil.saveText(meta, text)
				else {
					CommandProcessor.getInstance().runUndoTransparentAction { open.setText(text) }
					documents.saveDocument(open)
				}
			}
			true
		}
	} catch (_: IOException) {
		false
	}

}
