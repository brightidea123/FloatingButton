package com.example.floatingbutton

import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity

/**
 * Full-screen alarm shown on a new order: wakes the screen (even when locked),
 * loops the alarm until the driver taps Open or Dismiss.
 */
class AlertActivity : AppCompatActivity() {

    private var wasShown = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Predictive back (targetSdk 37): Back must also stop the alarm;
        // the deprecated onBackPressed override is never invoked anymore.
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = dismiss()
        })

        // Locked device: hand over to the glove-mode pattern screen, which
        // shows over the keyguard, unlocks the device itself and then jumps
        // into the tracked app.
        if (getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true) {
            startActivity(
                Intent(this, LockScreenActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    putExtra(LockScreenActivity.EXTRA_ORDER_ALERT, true)
                    putExtra(
                        LockScreenActivity.EXTRA_SOURCE_PACKAGE,
                        intent?.getStringExtra(EXTRA_PACKAGE).orEmpty()
                    )
                }
            )
            finish()
            return
        }

        // Wake and keep the screen on while the alarm is up.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        enableEdgeToEdge()
        setContentView(R.layout.activity_alert)

        val titleText = findViewById<TextView>(R.id.alertTitle)
        val bodyText = findViewById<TextView>(R.id.alertBody)
        titleText.text = intent?.getStringExtra(EXTRA_TITLE)?.ifBlank {
            getString(R.string.alert_title_fallback)
        } ?: getString(R.string.alert_title_fallback)
        bodyText.text = intent?.getStringExtra(EXTRA_TEXT).orEmpty()

        findViewById<View>(R.id.alertOpenButton).setOnClickListener {
            launchTrackedApp()
            dismiss()
        }
        findViewById<View>(R.id.alertDismissButton).setOnClickListener { dismiss() }

        handleAction(intent?.action)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // Any volume key press stops the alarm while the alert screen is up.
        if (event.action == KeyEvent.ACTION_DOWN &&
            (event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || event.keyCode == KeyEvent.KEYCODE_VOLUME_UP)
        ) {
            dismiss()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onResume() {
        super.onResume()
        wasShown = true
        // The alert screen is up: stand down the OrderAlert retry ladder.
        OrderAlert.markActivityShown(applicationContext)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleAction(intent.action)
    }

    private fun handleAction(action: String?) {
        if (action == ACTION_DISMISS) dismiss()
    }

    private fun launchTrackedApp() {
        // Open the app whose notification triggered the alert when known.
        val source = intent?.getStringExtra(EXTRA_PACKAGE).orEmpty()
        if (source.isNotBlank() && TrackedApps.launch(this, source)) return
        TrackedApps.launchBest(this)
    }

    private fun dismiss() {
        OrderAlert.stop(this)
        getSystemService(NotificationManager::class.java).cancel(OrderAlert.notificationId())
        // Dealing with the notification lands straight in the delivery app.
        launchTrackedApp()
        finish()
    }

    override fun onDestroy() {
        // Only stop the alarm once this screen actually came up. A launch
        // that was suppressed or killed before resuming must leave the
        // alert (sound, retry ladder) running.
        if (wasShown && !isFinishing) {
            OrderAlert.stop(this)
            getSystemService(NotificationManager::class.java).cancel(OrderAlert.notificationId())
        }
        super.onDestroy()
    }

    companion object {
        const val ACTION_DISMISS = "com.example.floatingbutton.ALERT_DISMISS"
        const val EXTRA_TITLE = "alert_title"
        const val EXTRA_TEXT = "alert_text"
        const val EXTRA_PACKAGE = "alert_package"
    }
}
