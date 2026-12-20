package com.example.floatingbutton

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Visibility check for the order alert: fires ~5s after the alert was
 * triggered (and again ~6s after each failed check). If the alert screen
 * never showed up — suppressed full-screen intent, frozen or killed
 * process — OrderAlert.retry() re-fires the full alarm. The exact alarm
 * wakes a fresh process, so this also rescues the alert after the app
 * was killed by the system.
 */
class AlertRetryReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        OrderAlert.retry(context)
    }
}
