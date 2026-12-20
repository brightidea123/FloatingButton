package com.example.floatingbutton

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import java.util.Locale

/**
 * Watches notifications posted by the tracked app (DoorDash Driver by default)
 * and fires the loud full-screen order alert.
 *
 * The system binds to this service directly, so it keeps working even when
 * the floating button service is not running.
 */
class DasherAlertListener : NotificationListenerService() {

    // Only these phrases in a tracked app's notification fire the loud alert.
    // Every notification from tracked apps is logged so the list can be
    // tuned from logcat (tag DasherAlert).
    private val ORDER_KEYWORDS = listOf(
        "new order", "new offer", "new delivery", "order available",
        "delivery available", "new trip", "trip opportunity",
        "new request", "offer available", "new dasher", "new job"
    )

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val pkg = sbn.packageName ?: return

        // Liveness tracking is independent of the alert toggle.
        if (TrackedApps.isTracked(this, pkg)) AppLiveness.onPosted(pkg)

        val prefs = getSharedPreferences(FloatingButtonApp.PREFS_NAME, MODE_PRIVATE)
        if (!prefs.getBoolean(FloatingButtonApp.KEY_ALERTS_ENABLED, true)) return

        if (pkg == packageName) return
        if (!TrackedApps.isTracked(this, pkg)) return

        val extras = sbn.notification?.extras
        val title = extras?.getString(Notification.EXTRA_TITLE).orEmpty()
        val text = extras?.getString(Notification.EXTRA_TEXT).orEmpty()
            ?: extras?.getString(Notification.EXTRA_SUB_TEXT).orEmpty()

        val haystack = "$title $text".lowercase(Locale.ROOT)
        val isOrder = ORDER_KEYWORDS.any { haystack.contains(it) }
        if (isOrder) {
            Log.i(TAG, "notification from $pkg: $title / $text -> ORDER ALERT")
            OrderAlert.trigger(this, title, text, pkg)
        } else {
            Log.i(TAG, "notification from $pkg: $title / $text -> ignored (not an order)")
        }
    }

    companion object {
        private const val TAG = "DasherAlert"
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        val pkg = sbn.packageName ?: return
        if (TrackedApps.isTracked(this, pkg)) AppLiveness.onRemoved(pkg)
    }
}
