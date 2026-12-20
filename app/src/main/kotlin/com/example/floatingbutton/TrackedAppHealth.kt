package com.example.floatingbutton

import android.app.AppOpsManager
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.util.Log

/**
 * Keeps the tracked driver apps healthy for navigation: the classic failure
 * on HyperOS is GPS/navigation stalling while the app still looks alive —
 * the OEM battery manager freezes the background app's location/network
 * consumption. What this can and cannot do:
 *
 *  - CAN: open the system's per-app battery screen for a driver app so the
 *    user can whitelist it from battery optimization once (the setting that
 *    actually keeps Dasher's navigation updates flowing in the background).
 *  - CAN: report whether a driver app has been used recently (a stalled
 *    app that stopped posting notifications is flagged by keep-alive).
 *  - CANNOT: inject GPS into another app or override OEM throttling from
 *    an unprivileged app — that would need Shizuku-level privileges or the
 *    driver app itself.
 */
object TrackedAppHealth {

    private const val TAG = "TrackedAppHealth"

    /**
     * Opens the system battery-optimization screen for [pkg] so the user can
     * set it to "Unrestricted". Returns false when no matching screen exists.
     */
    fun openBatterySettings(context: Context, pkg: String): Boolean {
        // Per-app battery optimization screen (API 23+): the direct
        // ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS only works for our own
        // package, so route through the app's battery settings instead.
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:$pkg")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(intent)
            Log.i(TAG, "opened battery/app settings for $pkg")
            true
        }.getOrElse {
            Log.w(TAG, "battery settings launch failed for $pkg: ${it.message}")
            false
        }
    }

    /**
     * True when the device is in battery saver mode — the state in which
     * HyperOS freezes background location the hardest.
     */
    fun isBatterySaverOn(context: Context): Boolean = runCatching {
        val pm = context.getSystemService(android.os.PowerManager::class.java)
        pm != null && pm.isPowerSaveMode
    }.getOrDefault(false)

    /**
     * Last time [pkg] was in the foreground, per the usage-event history.
     * Null when unavailable. A driver app that has been silent for a long
     * time while its notifications are gone is a freeze/kill candidate.
     */
    @Suppress("DEPRECATION") // MOVE_TO_FOREGROUND is the only usage-event signal for the foreground app
    fun lastForegroundAt(context: Context, pkg: String): Long? = runCatching {
        val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
            ?: return null
        val end = System.currentTimeMillis()
        val begin = end - 24 * 60 * 60 * 1000L
        val events = usm.queryEvents(begin, end)
        val event = android.app.usage.UsageEvents.Event()
        var last = 0L
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            if (event.eventType == android.app.usage.UsageEvents.Event.MOVE_TO_FOREGROUND &&
                event.packageName == pkg
            ) {
                last = maxOf(last, event.timeStamp)
            }
        }
        if (last == 0L) null else last
    }.getOrNull()
}