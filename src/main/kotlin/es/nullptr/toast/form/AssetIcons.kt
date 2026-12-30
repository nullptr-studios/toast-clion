package es.nullptr.toast.form

import com.intellij.openapi.project.Project
import com.intellij.util.ui.ImageUtil
import com.intellij.util.ui.JBUI
import es.nullptr.toast.assets.Asset
import es.nullptr.toast.project.ToastProject
import es.nullptr.toast.view.FileIcons
import java.awt.Component
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Image
import java.awt.RenderingHints
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import javax.imageio.ImageIO
import javax.swing.Icon

internal object AssetIcons {
	private class Known(val modified: Long, val icon: Icon?)

	private val known = ConcurrentHashMap<String, Known>()

	fun of(project: Project, asset: Asset): Icon? = thumbnail(project, asset) ?: FileIcons.any(project, asset.file)

	private fun thumbnail(project: Project, asset: Asset): Icon? {
		val file = ToastProject.of(project).dir?.findFileByRelativePath(".toast/cache/thumbnails/${asset.uid}.png") ?: return null
		known[file.path]?.takeIf { it.modified == file.modificationStamp }?.let { return it.icon }
		val icon = try {
			file.inputStream.use(ImageIO::read)?.let { Thumbnail(ImageUtil.scaleImage(it, SIZE * 2, SIZE * 2)) }
		} catch (_: IOException) {
			null
		}
		if (known.size > 2000) known.clear()
		known[file.path] = Known(file.modificationStamp, icon)
		return icon
	}

	private const val SIZE = 16

	private class Thumbnail(private val image: Image) : Icon {
		override fun getIconWidth() = JBUI.scale(SIZE)
		override fun getIconHeight() = JBUI.scale(SIZE)
		override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
			val inner = g.create() as Graphics2D
			inner.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
			inner.drawImage(image, x, y, iconWidth, iconHeight, null)
			inner.dispose()
		}
	}
}
