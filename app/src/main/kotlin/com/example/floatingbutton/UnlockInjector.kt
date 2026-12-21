package com.example.floatingbutton

import android.app.KeyguardManager
import android.content.Context
import android.os.SystemClock
import android.util.Log
import rikka.shizuku.Shizuku

/**
 * After the pattern unlock, operates the Android keyguard through Shizuku
 * shell privileges: swipe up to the PIN pad, open the field, type the PIN
 * stored in prefs. Sequence proven on Xiaomi 15 / HyperOS.
 *
 * Runs on a background thread after [LockScreenActivity] finishes, because
 * the injected input must reach the keyguard window, not our own.
 *
 * Timing strategy: fixed sleeps only as bounded safety fallbacks. Every
 * wait between observable states (screen interactive, keyguard unlocked,
 * lock-screen entry focused) polls the actual state every 100 ms and moves
 * on as soon as it flips, so the common path runs well under a second.
 */
object UnlockInjector {

    private const val TAG = "UnlockInjector"

    /**
     * True while the keyguard injection owns the screen. The glove safety
     * net and screen-on fallback must stand down meanwhile: relaunching the
     * overlay after the pattern was accepted would steal focus from the
     * lock-screen entry the injection is typing into.
     */
    @Volatile
    var unlockInProgress = false
        private set

    private const val KEY_WAKE = "224"
    private const val MAX_ATTEMPTS = 3
    private const val FOCUS_DUMP_PATH = "/data/local/tmp/fb_focus.txt"

    // Polling interval while waiting for an observable state to flip.
    private const val POLL_MS = 100L

    // Focused-window cache refresh interval for the glove-screen watcher.
    private const val FOCUS_WATCH_INTERVAL_MS = 400L

    // Upper bounds for the state polls (safety fallbacks, not the norm).
    private const val KEYGUARD_SURFACE_TIMEOUT_MS = 2_000L   // pattern accepted -> keyguard surfaced
    private const val ENTRY_FOCUSED_TIMEOUT_MS = 1_500L      // swipe sent -> PIN pad focused
    private const val UNLOCK_TIMEOUT_MS = 6_000L             // PIN typed -> keyguard unlocked

    // Fixed waits that remain: one long-enough key swipe duration, and a
    // short settle after typing so a slow UI doesn't see the loop iterate.
    private const val SWIPE_DURATION_MS = 200L
    private const val POST_PIN_SETTLE_MS = 600L

    /**
     * Kick off the injection sequence; never blocks the caller. Without a
     * stored PIN (Keystore-backed, see [SecurePinStore]) the keyguard is
     * left alone — there is no built-in fallback PIN anymore.
     */
    fun run(context: Context, sourcePackage: String = "") {
        val appContext = context.applicationContext
        val pin = SecurePinStore.getPin(appContext)
        if (pin == null) {
            Log.w(TAG, "no unlock PIN stored; skipping keyguard injection")
            finishUp(appContext, sourcePackage)
            return
        }
        Thread { unlock(appContext, pin, sourcePackage) }.start()
    }

    /** Turn the screen on through the shell uid; no-op without Shizuku. */
    fun wakeScreen(context: Context) {
        val appContext = context.applicationContext
        Thread {
            runCatching {
                if (!Shizuku.pingBinder()) return@runCatching
                Log.i(TAG, "waking screen via shell keyevent")
                runCmd(listOf("input", "keyevent", KEY_WAKE))
            }
        }.start()
    }

    private fun unlock(context: Context, pin: String, sourcePackage: String) {
        unlockInProgress = true
        try {
            unlockInner(context, pin, sourcePackage)
        } finally {
            unlockInProgress = false
        }
    }

    private fun unlockInner(context: Context, pin: String, sourcePackage: String) {
        val keyguard = context.getSystemService(KeyguardManager::class.java)

        if (!Shizuku.pingBinder()) {
            Log.w(TAG, "Shizuku binder unavailable; skipping keyguard injection")
            finishUp(context, sourcePackage)
            return
        }

        // Wait for LockScreenActivity to finish and the keyguard window to
        // surface, instead of a fixed sleep: a fast device moves on
        // immediately, a slow one still gets its full budget.
        val surfaced = waitUntil(KEYGUARD_SURFACE_TIMEOUT_MS) { !isOwnOverlayForeground() }
        Log.i(TAG, "keyguard surfaced: $surfaced")

        val dm = context.resources.displayMetrics
        val swipeX = dm.widthPixels / 2
        val swipeFromY = (dm.heightPixels * 0.90f).toInt()
        val swipeToY = (dm.heightPixels * 0.35f).toInt()

        var attempt = 0
        while (keyguard.isKeyguardLocked && attempt < MAX_ATTEMPTS) {
            attempt++
            Log.i(TAG, "keyguard injection attempt $attempt")
            runCmd(listOf("input", "keyevent", KEY_WAKE))
            runCmd(
                listOf(
                    "input", "swipe",
                    swipeX.toString(), swipeFromY.toString(),
                    swipeX.toString(), swipeToY.toString(), SWIPE_DURATION_MS.toString()
                )
            )
            // Move on the moment the PIN pad window holds focus.
            val focused = waitUntil(ENTRY_FOCUSED_TIMEOUT_MS) { keyguardEntryFocused() }
            if (!focused) {
                // Focus is not the lock-screen entry screen: sending the
                // PIN could reach a foreground app, so skip this attempt
                // and retry instead of injecting blindly.
                Log.w(TAG, "lock-screen entry not focused; skipping input this attempt")
                sleep(500)
                continue
            }
            // No SPACE/ENTER keyevents: HyperOS accepts the PIN as typed and
            // submits on its own; sending SPACE/ENTER could reach the wrong
            // field or re-trigger the bouncer.
            runCmd(listOf("input", "text", pin))
            // Let the UI settle, then poll the real unlock state. HyperOS
            // keeps isKeyguardLocked=true through the unlock animation and
            // lags the bouncer's disappearance, so also treat "the keyguard
            // window is no longer the focused window" as unlocked; otherwise
            // the safety net would relaunch the glove overlay onto an
            // already-unlocked device.
            sleep(POST_PIN_SETTLE_MS)
            val unlocked = !waitUntil(UNLOCK_TIMEOUT_MS) {
                keyguard.isKeyguardLocked || keyguardWindowGone()
            }
            Log.i(TAG, "unlocked=$unlocked after attempt $attempt")
            if (unlocked) break
        }
        if (keyguard.isKeyguardLocked) {
            Log.w(TAG, "keyguard still locked after $attempt attempts")
        }
        finishUp(context, sourcePackage)
    }

    private fun finishUp(context: Context, sourcePackage: String) {
        // The device is open: any live order alert has done its job.
        runCatching { OrderAlert.stop(context) }
        maximizeBrightness(context)
        if (sourcePackage.isNotBlank() && TrackedApps.launch(context, sourcePackage)) return
        TrackedApps.launchBest(context)
    }

    /**
     * Polls [condition] every [POLL_MS] for up to [timeoutMs]; returns as
     * soon as it holds (or true immediately if it already does).
     */
    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            sleep(POLL_MS)
        }
        return condition()
    }

    /**
     * True when the foreground window still belongs to our own lock-screen
     * overlay, i.e. [LockScreenActivity] has not finished yet. A failed
     * dumpsys counts as "not foreground" so the sequence proceeds.
     */
    private fun isOwnOverlayForeground(): Boolean {
        val line = focusedWindowLine() ?: return false
        return line.contains("com.example.floatingbutton")
    }

    /**
     * True when the window that will receive the PIN injection is the
     * Android lock-screen entry (the keyguard bouncer lives in the
     * SystemUI process). Focus is read through the shell because the app
     * itself cannot call dumpsys.
     */
    private fun keyguardEntryFocused(): Boolean {
        val line = focusedWindowLine() ?: return false
        // The keyguard/PIN pad windows belong to SystemUI; on HyperOS the
        // focused window often shows only its bare name (e.g.
        // "NotificationShade"), which is also the lock-screen surface
        // while the keyguard is locked. Anything else means input must
        // not be typed.
        val focused = line.contains("com.android.systemui") ||
            line.contains("NotificationShade") ||
            line.contains("com.android.keyguard") ||
            line.contains("Bouncer")
        return focused
    }

    /**
     * True once the SystemUI keyguard window no longer holds focus. On
     * HyperOS isKeyguardLocked stays true through the unlock animation,
     * so this window check is the faster (and more reliable) unlock signal;
     * a failed dump counts as "still up" so the poll falls back to
     * isKeyguardLocked alone.
     */
    private fun keyguardWindowGone(): Boolean {
        val line = focusedWindowLine() ?: return false
        return !keyguardFocusedWindow(line)
    }

    /**
     * True when the focused window still represents a locked state: the
     * SystemUI keyguard, or the glove overlay itself (it is show-when-locked
     * and holds focus while the screen waits for the pattern, so counting it
     * as "gone" would auto-unlock instantly).
     */
    private fun keyguardFocusedWindow(line: String): Boolean =
        line.contains("com.android.systemui") ||
            line.contains("NotificationShade") ||
            line.contains("com.android.keyguard") ||
            line.contains("Bouncer") ||
            line.contains("com.example.floatingbutton")

    /**
     * Cached focused-window line, refreshed on a background thread by the
     * glove lock screen's [startFocusWatch]. Reading it never blocks the
     * caller's thread (the dumpsys runs through the Shizuku binder and can
     * take hundreds of ms).
     */
    @Volatile
    private var lastFocusedWindowLine: String? = null

    private val focusWatchHandler = android.os.Handler(android.os.Looper.getMainLooper())

    @Volatile
    private var focusWatchRunning = false

    /**
     * Starts a background loop that refreshes the focused-window cache every
     * [FOCUS_WATCH_INTERVAL_MS]. Call once from the glove lock screen; the
     * loop stops itself when [stopFocusWatch] is called.
     */
    fun startFocusWatch() {
        if (focusWatchRunning) return
        focusWatchRunning = true
        // A cache line left over from a previous screen (or a transient
        // system window during the launch transition) must never dismiss
        // the fresh overlay: start with no data and require a real sample.
        lastFocusedWindowLine = null
        watchStartEpoch = SystemClock.elapsedRealtime()
        focusWatchHandler.postDelayed(focusWatchRunnable, FOCUS_WATCH_INTERVAL_MS)
    }

    /** Stops [startFocusWatch]; safe to call when not running. */
    fun stopFocusWatch() {
        focusWatchRunning = false
        focusWatchHandler.removeCallbacks(focusWatchRunnable)
    }

    private val focusWatchRunnable: Runnable = object : Runnable {
        override fun run() {
            if (!focusWatchRunning) return
            // Refresh on a worker thread; never block the main looper.
            Thread {
                val line = focusedWindowLine()
                if (line != null) lastFocusedWindowLine = line
                focusWatchHandler.postDelayed(focusWatchRunnable, FOCUS_WATCH_INTERVAL_MS)
            }.apply { isDaemon = true; name = "fb-focus-watch" }.start()
        }
    }

    /**
     * True once the SystemUI keyguard no longer holds focus, using the
     * cached window line (false while unknown). Used by the glove lock
     * screen to dismiss itself when a fingerprint unlock lands while
     * isKeyguardLocked still reports true (unlock animation in flight).
     *
     * Only samples taken at least FOCUS_GRACE_MS after [startFocusWatch]
     * count: during the launch transition the focused window can briefly
     * be a system surface, and treating that as "unlocked" made the
     * overlay flash away seconds into every lock cycle.
     */
    fun keyguardFocusGone(): Boolean {
        val line = lastFocusedWindowLine ?: return false
        if (SystemClock.elapsedRealtime() - watchStartEpoch < FOCUS_GRACE_MS) return false
        return !keyguardFocusedWindow(line)
    }

    /** Grace period after the overlay launches before focus can dismiss it. */
    private const val FOCUS_GRACE_MS = 3_000L

    /** elapsedRealtime when [startFocusWatch] last armed the watcher. */
    @Volatile
    private var watchStartEpoch = 0L

    /**
     * Reads the current focused window line via a single shell dumpsys,
     * written to a file the app can read back. Null when unavailable.
     */
    private fun focusedWindowLine(): String? {
        val focusFile = java.io.File(FOCUS_DUMP_PATH)
        focusFile.delete()
        val dumped = runCmd(listOf("sh", "-c", "dumpsys activity activities > $FOCUS_DUMP_PATH"))
        return runCatching {
            if (!dumped || !focusFile.exists()) {
                Log.w(TAG, "focus dump unavailable; cannot verify window state")
                return null
            }
            focusFile.readLines().firstOrNull { it.contains("mCurrentFocus=") }
                ?: focusFile.readLines().firstOrNull { it.contains("mFocusedApp=") }
        }.getOrElse {
            Log.w(TAG, "focus check failed", it)
            null
        }
    }

    /**
     * Runs a shell command as the shell uid through the Shizuku binder.
     * Used by the hung-order recovery to force-stop a blocking app.
     */
    fun runShellCommand(cmd: List<String>): Boolean = runCmd(cmd)

    /** Runs one command as the shell uid through the Shizuku binder. */
    private fun runCmd(cmd: List<String>): Boolean = runCatching {
        val binder = Shizuku.getBinder() ?: return false
        val service = moe.shizuku.server.IShizukuService.Stub.asInterface(binder)
            ?: return false
        val process = service.newProcess(cmd.toTypedArray(), emptyArray(), "/")
            ?: return false
        process.waitFor()
        true
    }.onFailure { Log.w(TAG, "command failed: $cmd", it) }.getOrDefault(false)

    /** Raises device brightness to max when WRITE_SETTINGS is granted. */
    private fun maximizeBrightness(context: Context) {
        runCatching {
            if (android.provider.Settings.System.canWrite(context)) {
                android.provider.Settings.System.putInt(
                    context.contentResolver,
                    android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE,
                    android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
                )
                android.provider.Settings.System.putInt(
                    context.contentResolver,
                    android.provider.Settings.System.SCREEN_BRIGHTNESS,
                    255
                )
            }
        }
    }

    private fun sleep(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
}