package com.example.floatingbutton

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity

/**
 * Glove-mode lock screen: shown over the keyguard every time the screen
 * wakes (including power-button lock). When an unlock pattern is set, the
 * first screen is the glove-proof 3x3 pattern entry; on the correct
 * pattern the keyguard is then operated through Shizuku shell privileges
 * (swipe up, SPACE, PIN, ENTER — see [UnlockInjector]). Without a
 * pattern, falls back to the original four-dot drag unlock.
 */
class LockScreenActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "LockScreen"
        private const val LOCK_DIM_BRIGHTNESS = 0.1f
        private const val UNLOCK_POLL_MS = 150L
        const val EXTRA_ORDER_ALERT = "order_alert"
        const val EXTRA_SOURCE_PACKAGE = "source_package"
    }

    private lateinit var hintText: TextView
    private var orderAlertMode = false
    private var sourcePackage: String = ""
    private var hasPattern = false
    private var storedHash: String? = null
    private var patternView: PatternLockView? = null
    private var dotView: DotLockView? = null
    private var launchedLocked = false
    private var unlockHandled = false
    private val unlockWatcherHandler = Handler(Looper.getMainLooper())

    /** Screen off means the lock cycle restarts: wipe any partial entry. */
    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_OFF) resetPatternProgress()
        }
    }

    /**
     * Polls the keyguard while the glove screen waits: the user may unlock
     * with fingerprint/face right through the overlay, in which case the
     * screen is dismissed instead of asking for the pattern.
     */
    private val unlockWatcher = object : Runnable {
        override fun run() {
            if (unlockHandled) return
            if (!isKeyguardLocked()) {
                Log.i(TAG, "unlocked while showing (fingerprint/face); skipping pattern entry")
                unlockHandled = true
                dismissUnlocked()
                return
            }
            if (UnlockInjector.keyguardFocusGone()) {
                Log.i(TAG, "keyguard focus gone while showing; dismissing")
                unlockHandled = true
                dismissUnlocked()
                return
            }
            unlockWatcherHandler.postDelayed(this, UNLOCK_POLL_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        // showWhenLocked/turnScreenOn come from the manifest attributes.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        // Dim the display while the glove lock screen is on.
        window.attributes = window.attributes.apply { screenBrightness = LOCK_DIM_BRIGHTNESS }

        enableEdgeToEdge()
        setContentView(R.layout.activity_lock)

        hintText = findViewById(R.id.lockHintText)

        orderAlertMode = intent?.getBooleanExtra(EXTRA_ORDER_ALERT, false) ?: false
        sourcePackage = intent?.getStringExtra(EXTRA_SOURCE_PACKAGE).orEmpty()
        if (orderAlertMode) {
            // The order alert is live: mark this screen visible so the
            // retry ladder stands down, and let volume keys stop the alarm.
            OrderAlert.markActivityShown(applicationContext)
        }

        val prefs = getSharedPreferences(FloatingButtonApp.PREFS_NAME, Context.MODE_PRIVATE)
        storedHash = prefs.getString(FloatingButtonApp.KEY_PATTERN_HASH, null)
        hasPattern = !storedHash.isNullOrEmpty()

        val pattern = findViewById<PatternLockView>(R.id.patternLockView)
        val dot = findViewById<DotLockView>(R.id.dotLockView)
        patternView = pattern
        dotView = dot

        if (hasPattern) {
            patternView?.visibility = View.VISIBLE
            dotView?.visibility = View.GONE
            hintText.setText(R.string.lock_pattern_hint)
            patternView?.onPattern = { indices ->
                if (storedHash != null && PatternLockView.hash(indices) == storedHash) {
                    unlock()
                } else {
                    patternView?.flashError()
                    hintText.setText(R.string.lock_pattern_wrong)
                }
            }
        } else {
            patternView?.visibility = View.GONE
            dotView?.visibility = View.VISIBLE
            dotView?.onUnlock = { unlock() }
        }

        registerReceiver(
            screenOffReceiver,
            IntentFilter(Intent.ACTION_SCREEN_OFF),
            Context.RECEIVER_NOT_EXPORTED
        )

        launchedLocked = isKeyguardLocked()
        if (orderAlertMode && !launchedLocked) {
            // The device was unlocked before this screen appeared (race
            // between alert routing and launch): never force the pattern.
            Log.i(TAG, "already unlocked at alert launch; skipping pattern entry")
            unlockHandled = true
            unlock()
            return
        }
        hideSystemBars()
        if (launchedLocked) {
            // Seed the focus cache immediately, then let the background
            // watcher keep it fresh for the unlockWatcher's check.
            UnlockInjector.startFocusWatch()
            unlockWatcherHandler.post(unlockWatcher)
        }
    }

    override fun onResume() {
        super.onResume()
        if (!unlockHandled && launchedLocked && !isKeyguardLocked()) {
            // Unlocked by other means (fingerprint, real keyguard) while
            // this screen waited: no need to make the user redo the pattern.
            Log.i(TAG, "unlocked without pattern; skipping pattern entry")
            unlockHandled = true
            dismissUnlocked()
        } else if (!unlockHandled && launchedLocked) {
            // Keep watching: a fingerprint unlock can land any time while
            // the glove screen is up.
            unlockWatcherHandler.removeCallbacks(unlockWatcher)
            unlockWatcherHandler.post(unlockWatcher)
        }
    }

    private fun isKeyguardLocked(): Boolean =
        getSystemService(KeyguardManager::class.java).isKeyguardLocked

    private fun resetPatternProgress() {
        patternView?.reset()
        dotView?.resetProgress()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        orderAlertMode = intent.getBooleanExtra(EXTRA_ORDER_ALERT, false)
        sourcePackage = intent.getStringExtra(EXTRA_SOURCE_PACKAGE).orEmpty()
        if (orderAlertMode) OrderAlert.markActivityShown(applicationContext)
        unlockHandled = false
        launchedLocked = isKeyguardLocked()
        if (orderAlertMode && !launchedLocked) {
            Log.i(TAG, "already unlocked at alert intent; skipping pattern entry")
            unlockHandled = true
            dismissUnlocked()
        } else if (launchedLocked) {
            unlockWatcherHandler.removeCallbacks(unlockWatcher)
            unlockWatcherHandler.post(unlockWatcher)
        }
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (orderAlertMode && event.action == android.view.KeyEvent.ACTION_DOWN &&
            (event.keyCode == android.view.KeyEvent.KEYCODE_VOLUME_DOWN ||
                event.keyCode == android.view.KeyEvent.KEYCODE_VOLUME_UP)
        ) {
            // Same escape hatch as the plain alert screen: volume stops it.
            OrderAlert.stop(applicationContext)
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    /**
     * Pattern accepted: close the overlay, brighten the screen and drive
     * the Android keyguard open through Shizuku, then jump into the
     * tracked app. The injector maximizes brightness itself and falls
     * back to the old launch-only behavior when Shizuku is unavailable.
     */
    private fun unlock() {
        hintText.setText(R.string.lock_unlocked)
        val appContext = applicationContext
        UnlockInjector.stopFocusWatch()
        finish()
        UnlockInjector.run(appContext, sourcePackage)
    }

    /**
     * The device was already unlocked by other means (fingerprint/face
     * while the overlay waited): just close the overlay. No injection —
     * driving the keyguard open would waste attempts on an open device
     * and could steal focus from whatever the unlock landed on.
     */
    private fun dismissUnlocked() {
        val appContext = applicationContext
        UnlockInjector.stopFocusWatch()
        runCatching { OrderAlert.stop(appContext) }
        finish()
        // An order alert waiting on this screen still wants its app.
        if (orderAlertMode && sourcePackage.isNotBlank()) {
            runCatching { TrackedApps.launch(appContext, sourcePackage) }
                .onFailure { TrackedApps.launchBest(appContext) }
        }
    }

    override fun onDestroy() {
        unlockWatcherHandler.removeCallbacks(unlockWatcher)
        UnlockInjector.stopFocusWatch()
        runCatching { unregisterReceiver(screenOffReceiver) }
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun hideSystemBars() {
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
            )
    }
}
