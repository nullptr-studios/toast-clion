package es.nullptr.toast.view

import com.intellij.util.ui.JBUI
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Component
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.geom.Path2D
import java.util.concurrent.ConcurrentHashMap
import javax.swing.Icon

object Lucide {
	private const val FILE = "/icons/lucide/icons.txt"

	private const val GRID = 24.0
	private val icons = ConcurrentHashMap<Pair<String, String>, Icon>()
	private val extensions = ConcurrentHashMap<Pair<String, String>, Icon>()

	fun get(name: String, color: String): Icon = icons.computeIfAbsent(plain(name) to color) { (name, color) ->
		Drawn(shape(name) ?: shape("file")!!, NodeIcons.color(color))
	}

	fun extension(name: String?, color: String?, isEnabled: Boolean = true): Icon {
		val shown = if (isEnabled) color.orEmpty().ifEmpty { "Blue" } else ""
		return extensions.computeIfAbsent(plain(name.orEmpty().ifEmpty { "puzzle" }) to shown) { (name, color) -> Drawn(shape(name) ?: shape("puzzle")!!, NodeIcons.color(color)) }
	}

	private fun plain(name: String) = name.replace("-", "").lowercase()

	internal fun shape(name: String): Path2D? {
		if (name.isEmpty()) return null
		val start = "$name "
		return Lucide::class.java.getResourceAsStream(FILE)!!.bufferedReader().useLines { lines -> lines.firstOrNull { it.startsWith(start) } }?.let { parse(it.substring(start.length)) }
	}

	private fun parse(text: String): Path2D {
		val path = Path2D.Double()
		for (command in COMMAND.findAll(text)) {
			val at = command.groupValues[2].split(' ').filter { it.isNotEmpty() }.map { it.toDouble() }
			when (command.groupValues[1]) {
				"M" -> path.moveTo(at[0], at[1])
				"L" -> path.lineTo(at[0], at[1])
				"Q" -> path.quadTo(at[0], at[1], at[2], at[3])
				"C" -> path.curveTo(at[0], at[1], at[2], at[3], at[4], at[5])
				"Z" -> path.closePath()
			}
		}
		return path
	}

	private val COMMAND = Regex("([MLQCZ])([-0-9. ]*)")

	private class Drawn(private val shape: Path2D, private val color: Color) : Icon {
		override fun getIconWidth() = JBUI.scale(16)
		override fun getIconHeight() = JBUI.scale(16)

		override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
			val inner = g.create() as Graphics2D
			try {
				inner.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
				inner.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
				inner.translate(x, y)
				inner.scale(iconWidth / GRID, iconHeight / GRID)
				inner.color = color
				inner.stroke = BasicStroke(2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
				inner.draw(shape)
			} finally {
				inner.dispose()
			}
		}
	}
}
