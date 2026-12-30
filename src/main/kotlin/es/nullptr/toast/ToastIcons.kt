package es.nullptr.toast

import com.intellij.openapi.util.IconLoader
import javax.swing.Icon

object ToastIcons {
	@JvmField val Toast: Icon = IconLoader.getIcon("/icons/toast.svg", ToastIcons::class.java)
	@JvmField val Configuration: Icon = IconLoader.getIcon("/icons/toastConfiguration.svg", ToastIcons::class.java)
	@JvmField val ToastOn: Icon = IconLoader.getIcon("/icons/toastOn.svg", ToastIcons::class.java)
	@JvmField val ToastOff: Icon = IconLoader.getIcon("/icons/toastOff.svg", ToastIcons::class.java)
	@JvmField val Tnode: Icon = IconLoader.getIcon("/icons/tnode.svg", ToastIcons::class.java)
	@JvmField val CodeFolder: Icon = IconLoader.getIcon("/icons/codeFolder.svg", ToastIcons::class.java)
	@JvmField val EngineFolder: Icon = IconLoader.getIcon("/icons/engineFolder.svg", ToastIcons::class.java)
	@JvmField val Hierarchy: Icon = IconLoader.getIcon("/icons/hierarchy.svg", ToastIcons::class.java)
	@JvmField val Kenzo: Icon = IconLoader.getIcon("/icons/kenzo.svg", ToastIcons::class.java)
}
