package es.nullptr.toast.actions

import com.intellij.openapi.actionSystem.DefaultActionGroup
import es.nullptr.toast.ToastIcons

class CodeMenu : DefaultActionGroup() {
	init {
		templatePresentation.isPopupGroup = true
		templatePresentation.isHideGroupIfEmpty = true
		templatePresentation.icon = ToastIcons.Toast
	}
}
