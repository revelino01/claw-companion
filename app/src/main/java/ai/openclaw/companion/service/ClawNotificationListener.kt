package ai.openclaw.companion.service

import android.content.Intent
import android.os.Build
import android.content.ComponentName
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import java.util.concurrent.ConcurrentLinkedQueue

class ClawNotificationListener : NotificationListenerService() {

    companion object {
        @Volatile
        var instance: ClawNotificationListener? = null
            private set

        val recentNotifications = ConcurrentLinkedQueue<Map<String, Any?>>()
        private const val MAX_NOTIFICATIONS = 100

        fun isEnabled(context: android.content.Context): Boolean {
            val cn = ComponentName(context, ClawNotificationListener::class.java)
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners"
            ) ?: return false
            return enabled.contains(cn.flattenToString())
        }
    }

    override fun onListenerConnected() {
        instance = this
    }

    override fun onListenerDisconnected() {
        instance = null
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        try {
            val extras = sbn.notification.extras
            val title = extras.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString() ?: ""
            val text = extras.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString() ?: ""
            val bigText = extras.getCharSequence(android.app.Notification.EXTRA_BIG_TEXT)?.toString() ?: text

            val entry = mapOf<String, Any?>(
                "key" to sbn.key,
                "package" to sbn.packageName,
                "postTime" to sbn.postTime,
                "category" to (sbn.notification.category ?: ""),
                "isOngoing" to sbn.isOngoing,
                "isClearable" to sbn.isClearable,
                "title" to title,
                "text" to text,
                "bigText" to bigText
            )

            // Replace prior entry with the same key so progress-bar updates do not fill the queue
            sbn.key?.let { k -> recentNotifications.removeIf { it["key"] == k } }
            recentNotifications.add(entry)
            while (recentNotifications.size > MAX_NOTIFICATIONS) {
                recentNotifications.poll()
            }
        } catch (_: Exception) {}
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        sbn ?: return
        val key = sbn.key ?: return
        recentNotifications.removeIf { it["key"] == key }
    }

    fun dismissNotification(key: String): Boolean {
        return try {
            cancelNotification(key)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun dismissAll(): Boolean {
        return try {
            cancelAllNotifications()
            true
        } catch (_: Exception) {
            false
        }
    }
}