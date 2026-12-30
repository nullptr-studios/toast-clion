package es.nullptr.toast

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.project.Project

fun notify(project: Project, title: String, text: String, type: NotificationType) =
	NotificationGroupManager.getInstance().getNotificationGroup("Toast Engine").createNotification(title, text, type).notify(project)
