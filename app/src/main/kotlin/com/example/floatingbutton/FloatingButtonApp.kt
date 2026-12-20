package com.example.floatingbutton

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import com.google.android.material.color.DynamicColors

class FloatingButtonApp : Application() {

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        // Material You: pick up the wallpaper palette on Android 12+.
        DynamicColors.applyToActivitiesIfAvailable(this)
        // Optional FCM keep-alive (dormant until Firebase credentials are set).
        FcmKeepAlive.init(this)
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            setSound(null, null)
            enableVibration(false)
            enableLights(false)
            description = getString(R.string.channel_description)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    companion object {
        const val CHANNEL_ID = "floating_button_channel"
        const val CHANNEL_ALERTS_ID = "dasher_alerts"
        const val PREFS_NAME = "tracker_prefs"
        const val KEY_TRACKED_PACKAGE = "tracked_package"
        const val KEY_TRACKED_PACKAGES = "tracked_packages"
        const val KEY_MONITORING_ON = "monitoring_on"
        const val KEY_ALERTS_ENABLED = "alerts_enabled"
        const val KEY_GLOVE_MODE = "glove_mode"
        const val KEY_MAX_ALARM_VOLUME = "max_alarm_volume"
        const val KEY_ALERT_PENDING = "alert_pending"
        const val KEY_ALERT_VISIBLE = "alert_visible"
        const val KEY_ALERT_ATTEMPTS = "alert_attempts"
        const val KEY_ALERT_TITLE = "alert_title"
        const val KEY_ALERT_TEXT = "alert_text"
        const val KEY_ALERT_PKG = "alert_pkg"
        const val KEY_LAST_USER_APP = "last_user_app"
        const val KEY_LAST_TRACKED_APP = "last_tracked_app"
        const val KEY_LAST_TRACKED_APP_AT = "last_tracked_app_at"
        const val KEY_PATTERN_HASH = "pattern_hash"
        // Legacy plaintext PIN key: kept only so SecurePinStore can wipe it
        // during migration. Never written anymore; the PIN lives encrypted
        // in the Android Keystore (see SecurePinStore).
        const val KEY_UNLOCK_PIN = "unlock_pin"
        const val KEY_BUTTON_X = "button_x"
        const val KEY_BUTTON_Y = "button_y"
        const val KEY_BUTTON_ALPHA = "button_alpha"
        const val DEFAULT_TARGET_PACKAGE = "com.doordash.driverapp"
    }
}
