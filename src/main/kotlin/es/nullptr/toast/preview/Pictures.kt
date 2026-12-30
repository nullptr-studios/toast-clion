package es.nullptr.toast.preview

import com.intellij.openapi.util.text.HtmlChunk
import com.intellij.util.ui.ImageUtil
import java.awt.Dimension
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.Base64
import javax.imageio.ImageIO
import javax.swing.Icon

class Picture(val image: BufferedImage, val size: Dimension)

object Pictures {
	const val MAX = 240

	fun read(stream: InputStream): Picture? = try {
		ImageIO.createImageInputStream(stream)?.use { input ->
			val reader = ImageIO.getImageReaders(input).asSequence().firstOrNull() ?: return null
			try {
				reader.input = input
				val size = Dimension(reader.getWidth(0), reader.getHeight(0))
				val parameters = reader.defaultReadParam
				val step = maxOf(1, maxOf(size.width, size.height) / (MAX * 2))
				parameters.setSourceSubsampling(step, step, 0, 0)
				Picture(shrink(reader.read(0, parameters)), size)
			} finally {
				reader.dispose()
			}
		}
	} catch (_: IOException) {
		null
	} catch (_: RuntimeException) {
		null
	}

	fun of(icon: Icon): BufferedImage {
		val image = ImageUtil.createImage(icon.iconWidth * 2, icon.iconHeight * 2, BufferedImage.TYPE_INT_ARGB)
		val graphics = image.createGraphics()
		graphics.scale(2.0, 2.0)
		icon.paintIcon(null, graphics, 0, 0)
		graphics.dispose()
		return image
	}

	fun html(image: BufferedImage, width: Int, height: Int): HtmlChunk.Element {
		val png = ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
		return HtmlChunk.tag("img").attr("src", "data:image/png;base64," + Base64.getEncoder().encodeToString(png)).attr("width", width).attr("height", height)
	}

	private fun shrink(image: BufferedImage): BufferedImage {
		val scale = MAX.toDouble() / maxOf(image.width, image.height)
		if (scale >= 1) return image
		return ImageUtil.toBufferedImage(ImageUtil.scaleImage(image, maxOf(1, (image.width * scale).toInt()), maxOf(1, (image.height * scale).toInt())))
	}
}
