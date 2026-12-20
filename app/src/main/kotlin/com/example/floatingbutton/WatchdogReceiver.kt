package com.example.floatingbutton

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Fires on the repeating watchdog alarm, after boot, and after app updates. */
class WatchdogReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Watchdog.schedule(context)
        Watchdog.ensureRunning(context)
    }
}
