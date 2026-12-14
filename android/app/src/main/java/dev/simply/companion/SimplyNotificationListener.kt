package dev.simply.companion

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import org.json.JSONObject

/**
 * Mirrors phone notifications to the paired PC dashboard.
 * Only runs when the user explicitly grants "Notification access"
 * for simply in Android Settings (the app deep-links there).
 */
class SimplyNotificationListener : NotificationListenerService() {

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val extras = sbn.notification.extras
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
            ?: sbn.packageName
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: ""
        if (title.isBlank() && text.isBlank()) return
        RelayBus.send(
            JSONObject()
                .put("type", "notification")
                .put("pkg", sbn.packageName)
                .put("title", title)
                .put("text", text)
                .put("at", sbn.postTime)
        )
    }
}
