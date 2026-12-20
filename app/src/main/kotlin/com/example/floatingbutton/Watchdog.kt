package com.example.floatingbutton

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.ComponentName
import android.service.notification.NotificationListenerService

/**
 * Guards the monitoring stack against accidental or system-induced kills
 * (HyperOS aggressively freezes/kills background apps):
 *  - a repeating ~15-minute alarm restarts the floating service if it died
 *  - a boot receiver re-arms the alarm and restarts everything after reboot
 *  - requestRebind() asks the system to rebind the notification listener
 *    when it has been detached
 * The watchdog stays quiet after the user deliberately exits from the menu.
 */
object Watchdog {

    private const val REQUEST_CODE = 4711
    private const val INTERVAL_MS = AlarmManager.INTERVAL_FIFTEEN_MINUTES

    fun schedule(context: Context) {
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        runCatching {
            am.setInexactRepeating(
                AlarmManager.RTC_WAKEUP,
                System.currentTimeMillis() + INTERVAL_MS,
                INTERVAL_MS,
                pendingIntent(context)
            )
        }
    }

    fun cancel(context: Context) {
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        runCatching { am.cancel(pendingIntent(context)) }
    }

    /** Restart the floating service and rebind the listener, unless exited. */
    fun ensureRunning(context: Context) {
        val prefs = context.getSharedPreferences(
            FloatingButtonApp.PREFS_NAME, Context.MODE_PRIVATE
        )
        if (!prefs.getBoolean(FloatingButtonApp.KEY_MONITORING_ON, true)) return

        runCatching {
            context.startForegroundService(Intent(context, FloatingService::class.java))
        }
        runCatching {
            NotificationListenerService.requestRebind(
                ComponentName(context, DasherAlertListener::class.java)
            )
        }
    }

    private fun pendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, WatchdogReceiver::class.java)
        return PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}
