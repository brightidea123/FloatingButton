package com.example.floatingbutton

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Stops the loud alert when its notification is dismissed or swiped away
 * (wired as the notification's delete intent).
 */
class AlertStopReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        Log.i(TAG, "alert broadcast received: ${intent.action}")
        if (intent.action == ACTION_OPEN_APP) {
            // Notification action button: jump straight into the tracked app.
            val prefs = context.getSharedPreferences(
                FloatingButtonApp.PREFS_NAME, Context.MODE_PRIVATE
            )
            val pkg = prefs.getString(FloatingButtonApp.KEY_ALERT_PKG, "").orEmpty()
            if (pkg.isBlank() || !TrackedApps.launch(context, pkg)) {
                TrackedApps.launchBest(context)
            }
        }
        OrderAlert.stop(context)
    }

    companion object {
        private const val TAG = "AlertStop"
        const val ACTION_OPEN_APP = "com.example.floatingbutton.ALERT_OPEN"
    }
}
