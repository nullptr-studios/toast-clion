package es.nullptr.toast.view

import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.IconLoader
import com.intellij.ui.JBColor
import com.intellij.util.ui.ImageUtil
import es.nullptr.toast.reflect.ReflectDatabase
import java.awt.AlphaComposite
import java.awt.Color
import java.awt.Component
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.image.BufferedImage
import java.util.concurrent.ConcurrentHashMap
import javax.swing.Icon

object NodeIcons {
	private val GRAY = JBColor(0x6C707E, 0xCED0D6)
	private val COLORS = mapOf(
		"Red" to JBColor(0xDB3B4B, 0xDB5C5C), "Green" to JBColor(0x208A3C, 0x5FAD65), "Blue" to JBColor(0x3574F0, 0x548AF7), "Magenta" to JBColor(0x834DF0, 0xA571E6),
		"Orange" to JBColor(0xE66D17, 0xE08855), "Yellow" to JBColor(0xC27D04, 0xD6AE58), "Cyan" to JBColor(0x238E82, 0x24A394), "Beige" to JBColor(0x8C7A5B, 0xBCAE8E))
	private val icons = ConcurrentHashMap<Pair<String, String>, Icon>()
	private val grays = ConcurrentHashMap<Icon, Icon>()

	fun of(project: Project, type: String): Icon {
		if ("://" in type) return FileTypeManager.getInstance().getFileTypeByFileName(type.substringAfterLast('/')).icon ?: get("Script", "")
		val chain = ReflectDatabase.of(project).known(type)
		fun attribute(name: String) = chain.firstNotNullOfOrNull { it.attributes[name]?.firstOrNull() }.orEmpty()
		return get(attribute("Icon"), attribute("Color"))
	}

	fun get(name: String, color: String): Icon = icons.computeIfAbsent(name to color) {
		val file = "/icons/nodes/$name.svg".takeIf { name.all(Char::isLetterOrDigit) && NodeIcons::class.java.getResource(it) != null } ?: "/icons/nodes/Circle.svg"
		Tinted(IconLoader.getIcon(file, NodeIcons::class.java), color(color))
	}

	internal fun color(name: String): Color = COLORS[name.removePrefix("Bright").removePrefix("Dark")] ?: GRAY

	fun disabled(icon: Icon): Icon = grays.computeIfAbsent(icon, IconLoader::getDisabledIcon)

	private class Tinted(private val source: Icon, private val color: Color) : Icon {
		override fun getIconWidth() = source.iconWidth
		override fun getIconHeight() = source.iconHeight

		override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
			val image = ImageUtil.createImage(g, iconWidth, iconHeight, BufferedImage.TYPE_INT_ARGB)
			val inner = image.createGraphics() as Graphics2D
			try {
				source.paintIcon(c, inner, 0, 0)
				inner.composite = AlphaComposite.SrcIn
				inner.color = color
				inner.fillRect(0, 0, iconWidth, iconHeight)
			} finally {
				inner.dispose()
			}
			com.intellij.util.ui.UIUtil.drawImage(g, image, x, y, null)
		}
	}
}
