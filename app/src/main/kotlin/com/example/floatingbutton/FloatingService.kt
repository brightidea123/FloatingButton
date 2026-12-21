package com.example.floatingbutton

import android.app.Activity
import android.os.Bundle
import android.app.Application
import android.app.KeyguardManager
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.PowerManager
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.util.Log
import android.widget.ImageButton
import kotlin.math.abs

class FloatingService : Service() {

    private lateinit var checkAppHandler: Handler
    private lateinit var checkAppRunnable: Runnable
    private lateinit var floatingButton: ImageButton
    private lateinit var windowManager: WindowManager
    private lateinit var layoutParams: WindowManager.LayoutParams

    private val longPressHandler = Handler(Looper.getMainLooper())
    private val screenReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != Intent.ACTION_SCREEN_ON) return
            val glove = getSharedPreferences(FloatingButtonApp.PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(FloatingButtonApp.KEY_GLOVE_MODE, false)
            if (!glove) return
            if (!isKeyguardLocked()) {
                // Already unlocked (fingerprint raced the wake): no glove screen.
                Log.i(TAG, "screen on: already unlocked, skipping glove lock screen")
                return
            }
            Log.i(TAG, "screen on: showing glove lock screen")
            showGloveOverlay()
        }
    }
    private var lastKeepAliveAt = 0L
    private var wasScreenInteractive = true
    private var lastGloveOverlayLaunchAt = 0L

    /**
     * True once the screen has gone off since the last glove overlay launch.
     * The overlay belongs to a fresh lock cycle (screen off -> screen on
     * while locked) only: without this gate the safety net re-shows it
     * mid-unlock or while an app is launching, because HyperOS briefly
     * re-locks during those transitions.
     */
    private var screenOffSeenSinceLastOverlay = true

    /** Class name of the currently resumed activity, or null when paused. */
    @Volatile
    private var resumedActivityName: String? = null
    private var lastKnownTopPackage: String? = null

    /**
     * The last app the user was in that was not one of ours or a tracked
     * driver app. Persisted so a service restart (watchdog/boot) can still
     * return focus there after keep-alive relaunches the driver apps.
     */
    private val lastUserApp: String?
        get() = getSharedPreferences(FloatingButtonApp.PREFS_NAME, Context.MODE_PRIVATE)
            .getString(FloatingButtonApp.KEY_LAST_USER_APP, null)
    private val lastRelaunchAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val visibilityRecheckHandler = Handler(Looper.getMainLooper())
    private var isLongPressTriggered = false
    private var hasDragged = false
    private var initialX = 0
    private var initialY = 0
    private var initialTouchX = 0f
    private var initialTouchY = 0f

    override fun onCreate() {
        super.onCreate()
        runningInstance = this

        // A process killed mid-alert can leave the alarm volume stuck at max;
        // restore it whenever the service (re)starts.
        OrderAlert.restoreAlarmVolume(this)

        runCatching {
            registerReceiver(
                screenReceiver,
                android.content.IntentFilter(Intent.ACTION_SCREEN_ON),
                Context.RECEIVER_NOT_EXPORTED
            )
        }.onFailure {
            Log.w(TAG, "screen receiver registration failed: ${it.message}")
        }
        wasScreenInteractive = getSystemService(PowerManager::class.java).isInteractive

        startForeground(
            NOTIFICATION_ID,
            buildNotification(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        )

        floatingButton = ImageButton(this).apply {
            setImageResource(R.drawable.ic_floating_button)
            setBackgroundColor(Color.TRANSPARENT)
            contentDescription = getString(R.string.floating_button_description)
            // User-tunable transparency: lower values let content underneath
            // show through. The touch listener still restores full opacity
            // while pressed.
            alpha = buttonAlpha()
        }

        layoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = dpToPx(120)
        }

        restoreButtonPosition()

        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        windowManager.addView(floatingButton, layoutParams)

        setupTouchListener()
        startForegroundAppMonitor()
        (applicationContext as? Application)?.registerActivityLifecycleCallbacks(activityCallbacks)

        // Bring the watched driver apps up whenever the floating service
        // starts: covers boot, system kills, reinstall and manual exit+reopen.
        Handler(Looper.getMainLooper()).postDelayed({
            launchAllTrackedApps()
        }, 2000)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Restart automatically after the system kills the process, and keep
        // the watchdog alarm armed so HyperOS terminations self-heal.
        Watchdog.schedule(this)
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        // HyperOS often kills the process when the app task is swiped away;
        // ask the watchdog to bring everything back right away.
        Watchdog.ensureRunning(this)
    }

    private fun buildNotification(): Notification {
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return Notification.Builder(this, FloatingButtonApp.CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(R.string.notification_text))
            .setSmallIcon(R.drawable.ic_floating_button)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .build()
    }

    private fun setupTouchListener() {
        val clickThresholdPx = dpToPx(10)

        floatingButton.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    isLongPressTriggered = false
                    hasDragged = false
                    initialX = layoutParams.x
                    initialY = layoutParams.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    // Press feedback: slightly more opaque than the user's
                    // setting so the press is visible, but never fully opaque.
                    floatingButton.alpha = minOf(1f, buttonAlpha() + 0.1f)

                    longPressHandler.postDelayed({
                        isLongPressTriggered = true
                        floatingButton.alpha = buttonAlpha()
                        openControlMenu()
                    }, LONG_PRESS_MS)
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val deltaX = event.rawX - initialTouchX
                    val deltaY = event.rawY - initialTouchY

                    if (abs(deltaX) > clickThresholdPx || abs(deltaY) > clickThresholdPx) {
                        longPressHandler.removeCallbacksAndMessages(null)
                        floatingButton.alpha = buttonAlpha()
                        hasDragged = true
                        layoutParams.x = clampX(initialX + deltaX.toInt())
                        layoutParams.y = clampY(initialY + deltaY.toInt())
                        windowManager.updateViewLayout(floatingButton, layoutParams)
                    }
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    longPressHandler.removeCallbacksAndMessages(null)
                    // Return to the user's chosen transparency, not opaque.
                    floatingButton.alpha = buttonAlpha()

                    if (hasDragged) {
                        saveButtonPosition()
                    }
                    if (!isLongPressTriggered && event.actionMasked == MotionEvent.ACTION_UP) {
                        val deltaX = event.rawX - initialTouchX
                        val deltaY = event.rawY - initialTouchY
                        if (abs(deltaX) < clickThresholdPx && abs(deltaY) < clickThresholdPx) {
                            launchTrackedApp()
                        }
                    }
                    true
                }

                else -> false
            }
        }
    }

    /**
     * The button never leaves the screen and never loses its spot: the last
     * dragged position is persisted and restored on every service restart,
     * and drags are clamped inside the display bounds.
     */
    private fun restoreButtonPosition() {
        val prefs = getSharedPreferences(FloatingButtonApp.PREFS_NAME, Context.MODE_PRIVATE)
        val savedX = prefs.getInt(FloatingButtonApp.KEY_BUTTON_X, -1)
        val savedY = prefs.getInt(FloatingButtonApp.KEY_BUTTON_Y, -1)
        if (savedX >= 0) layoutParams.x = savedX
        if (savedY >= 0) layoutParams.y = savedY
        layoutParams.x = clampX(layoutParams.x)
        layoutParams.y = clampY(layoutParams.y)
    }

    /**
     * The user-tunable transparency of the floating button (0.2–1.0):
     * lower values let text underneath show through while the button
     * covers it. Persisted across restarts; the touch listener briefly
     * restores full opacity while the button is pressed.
     */
    private fun buttonAlpha(): Float =
        getSharedPreferences(FloatingButtonApp.PREFS_NAME, Context.MODE_PRIVATE)
            .getFloat(FloatingButtonApp.KEY_BUTTON_ALPHA, 1f)



    private fun saveButtonPosition() {
        getSharedPreferences(FloatingButtonApp.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(FloatingButtonApp.KEY_BUTTON_X, layoutParams.x)
            .putInt(FloatingButtonApp.KEY_BUTTON_Y, layoutParams.y)
            .apply()
        Log.d(TAG, "button position saved: x=${layoutParams.x} y=${layoutParams.y}")
    }

    private fun buttonWidthPx(): Int =
        if (floatingButton.width > 0) floatingButton.width else dpToPx(56)

    private fun buttonHeightPx(): Int =
        if (floatingButton.height > 0) floatingButton.height else dpToPx(56)

    private fun clampX(x: Int): Int {
        val metrics = resources.displayMetrics
        return x.coerceIn(0, maxOf(0, metrics.widthPixels - buttonWidthPx()))
    }

    private fun clampY(y: Int): Int {
        val metrics = resources.displayMetrics
        return y.coerceIn(0, maxOf(0, metrics.heightPixels - buttonHeightPx()))
    }

    private fun launchTrackedApp() {
        val candidates = TrackedApps.installedTracked(this)
        if (candidates.isEmpty()) {
            setFloatingButtonVisible(true)
        } else {
            // Priority order: highest-priority installed tracked app (Dasher first).
            launchPackage(candidates.first().first, hideButton = true)
        }
    }

    private fun launchPackage(pkg: String, hideButton: Boolean = false) {
        Log.i(TAG, "launchPackage: $pkg hideButton=$hideButton")
        val intent = packageManager.getLaunchIntentForPackage(pkg)
        if (intent != null) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val r = runCatching { startActivity(intent) }
            Log.i(TAG, "launchPackage: startActivity ${if (r.isSuccess) "ok" else "failed: " + r.exceptionOrNull()}")
            if (r.isSuccess) {
                AppLiveness.onLaunched(pkg)
                // hideButton only hides while the app is expected to come to
                // the front; the top-package poll restores visibility if the
                // user is somewhere else (e.g. the launcher) when it opens.
                if (hideButton) setFloatingButtonVisible(false)
            } else {
                if (hideButton) setFloatingButtonVisible(true)
            }
        } else {
            if (hideButton) setFloatingButtonVisible(true)
        }
    }

    private fun launchAllTrackedApps() {
        val launched = TrackedApps.installedTracked(this)
        for ((pkg, _) in launched) {
            launchPackage(pkg)
        }
        val restore = lastUserApp
        if (restore != null) {
            // Service restart while the user was in another app: hand focus
            // back there once the relaunched driver apps have settled.
            restoreFocusAfterRelaunch(launched.map { it.first }.toSet())
        } else {
            val primary = launched.firstOrNull()?.first
            if (primary != null) launchPackage(primary, hideButton = true)
        }
        // Do not derive visibility from the usage-stats poll here: right
        // after start it still reports the previous top app, which could
        // hide the button for no reason. The fast poll re-evaluates every
        // CHECK_INTERVAL_MS once real focus data arrives.
        setFloatingButtonVisible(true)
    }

    /**
     * Instant hide/show for our own screens (menu, app selector, order alert):
     * hide on resume, re-check shortly after pause so in-app transitions do
     * not flash the button. Tracked apps are covered by the fast poll below.
     */
    private val activityCallbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityResumed(activity: Activity) {
            resumedActivityName = activity.javaClass.name
            visibilityRecheckHandler.removeCallbacks(visibilityRecheck)
            // Hide immediately only for the control menu, where the native
            // screen replaces the button. For LockScreenActivity and other
            // transient screens the fast top-package poll decides; hiding on
            // every resume left the button gone whenever a recheck was lost.
            if (activity.javaClass.name == MainActivity::class.java.name) {
                setFloatingButtonVisible(false)
            }
        }

        override fun onActivityPaused(activity: Activity) {
            if (resumedActivityName == activity.javaClass.name) {
                resumedActivityName = null
            }
            visibilityRecheckHandler.postDelayed(visibilityRecheck, 250)
        }

        override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    }

    private val visibilityRecheck = Runnable {
        updateButtonVisibility(queryTopPackage())
    }

    private fun openControlMenu() {
        // Background activity starts are allowed while holding SYSTEM_ALERT_WINDOW.
        startActivity(
            Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(MainActivity.EXTRA_MENU_MODE, true)
            }
        )
    }

    /**
     * Shows the glove-mode lock screen after the device wakes, mirroring the
     * ACTION_SCREEN_ON receiver path. Skipped when the receiver already
     * launched the overlay (top package is ours).
     */
    private fun onScreenOnFallback() {
        val prefs = getSharedPreferences(FloatingButtonApp.PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(FloatingButtonApp.KEY_GLOVE_MODE, false)) return
        if (resumedActivityName == LockScreenActivity::class.java.name) return
        if (!isKeyguardLocked()) {
            Log.i(TAG, "screen on (poll fallback): already unlocked, skipping glove lock screen")
            return
        }
        Log.i(TAG, "screen on (poll fallback): showing glove lock screen")
        showGloveOverlay()
    }

    private fun isKeyguardLocked(): Boolean =
        getSystemService(KeyguardManager::class.java).isKeyguardLocked

    /**
     * Safety net for the glove lock screen: while the device is awake but
     * keyguard-locked and our overlay is not on top, show it. Covers missed
     * ACTION_SCREEN_ON broadcasts and missed off->on transitions; the
     * cooldown prevents relaunch loops while the injector is working.
     */
    private fun gloveOverlaySafetyNet(interactive: Boolean) {
        if (!interactive) return
        val prefs = getSharedPreferences(FloatingButtonApp.PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(FloatingButtonApp.KEY_GLOVE_MODE, false)) return
        val keyguard = getSystemService(KeyguardManager::class.java) ?: return
        if (!keyguard.isKeyguardLocked) return
        if (resumedActivityName == LockScreenActivity::class.java.name) return
        // The pattern was accepted and the injector is driving the keyguard
        // open: relaunching the overlay now would steal its input focus.
        if (UnlockInjector.unlockInProgress) return
        // A user-initiated unlock (swipe, notification shade) is underway on
        // the real keyguard: the launcher will land on whatever app the user
        // picked. Never cover it with the glove overlay.
        if (resumedActivityName != null && resumedActivityName != packageName) return
        // The overlay belongs to a fresh lock cycle only: it appears when
        // the screen turns on while locked, and never mid-unlock or while
        // an app is being launched (HyperOS briefly re-locks during the
        // transition, which used to re-trigger it and show the lock screen
        // over the tracked app).
        if (System.currentTimeMillis() - lastGloveOverlayLaunchAt < GLOVE_OVERLAY_COOLDOWN_MS) return
        if (!screenOffSeenSinceLastOverlay) return
        Log.i(TAG, "glove safety net: locked screen visible without overlay")
        showGloveOverlay()
    }

    private fun showGloveOverlay() {
        // Last-chance guard: fingerprint unlocks can land between the caller's
        // keyguard check and this launch (HyperOS keeps isKeyguardLocked true
        // briefly through the unlock animation). Re-check via both signals
        // before starting.
        val keyguard = getSystemService(KeyguardManager::class.java)
        if (keyguard != null && !keyguard.isKeyguardLocked) {
            Log.i(TAG, "glove overlay: unlocked before launch, skipping")
            return
        }
        lastGloveOverlayLaunchAt = System.currentTimeMillis()
        // The overlay is now up: it may not fire again until the screen
        // goes off and comes back on (a fresh lock cycle).
        screenOffSeenSinceLastOverlay = false
        runCatching {
            startActivity(
                Intent(this, LockScreenActivity::class.java).apply {
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP
                    )
                    // The safety net only fires for the plain keyguard; the
                    // glove overlay is not an order-alert screen.
                    putExtra(LockScreenActivity.EXTRA_ORDER_ALERT, false)
                }
            )
        }.onFailure { Log.w(TAG, "lock screen launch failed: ${it.message}") }
    }

    private fun startForegroundAppMonitor() {
        checkAppHandler = Handler(Looper.getMainLooper())
        checkAppRunnable = object : Runnable {
            override fun run() {
                val topPackage = queryTopPackage()
                updateButtonVisibility(topPackage)
                if (topPackage.isNotEmpty() && TrackedApps.isTracked(this@FloatingService, topPackage)) {
                    // Seen in the foreground: keep-alive now owns this app.
                    AppLiveness.onForeground(topPackage)
                }
                rememberUserApp(topPackage)
                val now = System.currentTimeMillis()
                if (now - lastKeepAliveAt >= KEEP_ALIVE_INTERVAL_MS) {
                    lastKeepAliveAt = now
                    checkAppsAlive(topPackage)
                }
                // Fallback: some builds never deliver ACTION_SCREEN_ON to the
                // receiver, so detect the off->on transition here too.
                val interactive = getSystemService(PowerManager::class.java).isInteractive
                if (!wasScreenInteractive && interactive) {
                    Log.i(TAG, "screen on: poll saw off->on transition")
                    onScreenOnFallback()
                }
                // Screen off arms the next lock cycle: the glove overlay may
                // show again once the screen comes back on while locked.
                if (wasScreenInteractive && !interactive) {
                    screenOffSeenSinceLastOverlay = true
                }
                wasScreenInteractive = interactive
                gloveOverlaySafetyNet(interactive)
                hungOrderRecovery(interactive)
                checkAppHandler.postDelayed(this, CHECK_INTERVAL_MS)
            }
        }
        checkAppHandler.post(checkAppRunnable)
    }

    // ------------------------------------------------------------------
    // Hung order-accept recovery: a driver app (Uber Driver) can show an
    // interactive order-accept screen OVER the keyguard while the phone is
    // locked. If that flow hangs, it blocks all input and the phone looks
    // dead. This monitor force-stops the offender through Shizuku once it
    // has been stuck on top of the lock screen for too long, restoring the
    // keyguard so the user can unlock again.
    // ------------------------------------------------------------------

    /** Package currently observed stuck on top of the keyguard. */
    private var hungOrderPkg: String? = null

    /** When [hungOrderPkg] was first seen on top of the keyguard. */
    private var hungOrderSince = 0L

    /** Last time a force-stop was attempted (rate-limit guard). */
    private var lastHungKillAt = 0L

    private fun hungOrderRecovery(interactive: Boolean) {
        // Only relevant while the device is awake and locked: that is when
        // a third-party app can sit on top of the keyguard and block input.
        if (!interactive || !isKeyguardLocked()) {
            hungOrderPkg = null
            hungOrderSince = 0L
            return
        }
        val top = queryTopPackage()
        // Only foreign apps can cause this; our own overlay and the system
        // are excluded. The keyguard itself resolves to an empty/system top.
        if (top.isEmpty() || top == packageName || top == "android" ||
            top == "com.android.systemui"
        ) {
            hungOrderPkg = null
            hungOrderSince = 0L
            return
        }
        val now = System.currentTimeMillis()
        if (top != hungOrderPkg) {
            hungOrderPkg = top
            hungOrderSince = now
            Log.i(TAG, "hungOrder: $top is on top of the keyguard")
            return
        }
        val stuckMs = now - hungOrderSince
        if (stuckMs < HUNG_ORDER_KILL_AFTER_MS) return
        // Rate-limit: at most one kill attempt per cooldown window.
        if (now - lastHungKillAt < HUNG_ORDER_KILL_COOLDOWN_MS) return
        lastHungKillAt = now
        Log.w(TAG, "hungOrder: $top stuck on keyguard for ${stuckMs}ms, force-stopping")
        val killed = UnlockInjector.runShellCommand(listOf("am", "force-stop", top))
        Log.i(TAG, "hungOrder: force-stop $top -> ${if (killed) "ok" else "failed"}")
        hungOrderPkg = null
        hungOrderSince = 0L
    }

    /**
     * Remembers what the user was doing so keep-alive relaunches of driver
     * apps can hand focus back afterwards. Our own screens and tracked
     * driver apps are skipped.
     */
    private fun rememberUserApp(topPackage: String) {
        if (topPackage.isEmpty()) return
        if (topPackage == applicationContext.packageName) return
        val prefs = getSharedPreferences(FloatingButtonApp.PREFS_NAME, Context.MODE_PRIVATE)
        if (TrackedApps.isTracked(this, topPackage)) {
            // Remembered separately: the tracked app the user was actually in.
            if (prefs.getString(FloatingButtonApp.KEY_LAST_TRACKED_APP, null) != topPackage) {
                prefs.edit()
                    .putString(FloatingButtonApp.KEY_LAST_TRACKED_APP, topPackage)
                    .putLong(FloatingButtonApp.KEY_LAST_TRACKED_APP_AT, System.currentTimeMillis())
                    .apply()
            }
            return
        }
        if (prefs.getString(FloatingButtonApp.KEY_LAST_USER_APP, null) != topPackage) {
            prefs.edit().putString(FloatingButtonApp.KEY_LAST_USER_APP, topPackage).apply()
        }
    }

    private val lastTrackedApp: String?
        get() = getSharedPreferences(FloatingButtonApp.PREFS_NAME, Context.MODE_PRIVATE)
            .getString(FloatingButtonApp.KEY_LAST_TRACKED_APP, null)

    /**
     * The app that was genuinely in front before the keep-alive relaunch,
     * read live from the usage-event history. This is the authoritative
     * "focus was here" signal: a driver app counts as the user's context
     * (they were looking at DoorDash), so restoring focus anywhere else
     * would pull them away. Null when the history is unavailable.
     */
    @Suppress("DEPRECATION") // MOVE_TO_FOREGROUND is the only usage-event signal for the foreground app
    private fun queryTopPackageLive(): String? = runCatching {
        val usageStatsManager =
            getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
        val endTime = System.currentTimeMillis()
        // Usage events land seconds behind real time; a window this wide is
        // the only way to still see the app the user was in before a
        // keep-alive relaunch pulled focus away.
        val beginTime = endTime - 30_000L
        val events = usageStatsManager.queryEvents(beginTime, endTime)
        val event = UsageEvents.Event()
        var last: String? = null
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            if (event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND) {
                last = event.packageName
            }
        }
        last
    }.getOrNull()

    /**
     * A keep-alive relaunch briefly puts a driver app in front; return focus
     * to the app the user was in before it so the restart never pulls them
     * away from what they were doing.
     */
    private fun restoreFocusAfterRelaunch(restartedPkgs: Set<String>) {
        // The relaunched app WAS what the user was in: it should keep focus.
        // Restoring to any other app would pull them away from it — never do.
        val lastTracked = lastTrackedApp
        if (lastTracked != null && lastTracked in restartedPkgs) {
            Log.i(TAG, "focus: $lastTracked was the user's app before relaunch, keeping focus there")
            return
        }
        // Resolve the restore target: the remembered user app (a non-driver
        // app the user was actually in — e.g. Remotix), the live usage-event
        // history as a secondary signal (it lags seconds behind, so it can
        // miss the pre-relaunch app), or nothing.
        val target = lastUserApp
            ?.takeIf { it.isNotEmpty() && it !in restartedPkgs }
            ?: queryTopPackageLive()?.takeIf { it.isNotEmpty() && it !in restartedPkgs }
            ?: run {
                Log.i(TAG, "focus: no pre-relaunch app known, leaving focus alone")
                return
            }
        Log.i(TAG, "focus: will restore $target after relaunch")
        // Cold starts can take a few seconds and the relaunched app may come
        // to the front late; retry for a while, but only while the relaunched
        // app actually holds focus — never fight the user if they moved on.
        for (delayMs in RESTORE_ATTEMPT_DELAYS_MS) {
            Handler(Looper.getMainLooper()).postDelayed({
                val top = queryTopPackage()
                // A relaunched app holding focus is exactly the situation
                // being fixed: hand focus back to the user's app. Only a
                // *different* tracked app (or our own screens) means the
                // user moved on and must be left alone.
                if (top == applicationContext.packageName) return@postDelayed
                if (top != target && TrackedApps.isTracked(this, top)) {
                    Log.i(TAG, "focus: $top took focus meanwhile, leaving it")
                    return@postDelayed
                }
                if (top == target) return@postDelayed // already restored
                Log.i(TAG, "focus: $top holds focus after relaunch, restoring $target")
                launchPackage(target)
            }, delayMs)
        }
    }

    private fun updateButtonVisibility(topPackage: String) {
        // Hide only for our own screens and the primary tracked app (the one
        // the floating button launches). Other tracked apps in front — e.g.
        // Uber Driver — keep the button visible.
        val primary = TrackedApps.installedTracked(this).firstOrNull()?.first
        val shouldHide = topPackage == applicationContext.packageName ||
            topPackage == primary
        setFloatingButtonVisible(!shouldHide)
        // A hide driven by a launch that never took focus (or a stale usage
        // snapshot) would otherwise latch the button away forever: after a
        // short settle time, re-evaluate and restore visibility when the
        // user is somewhere else.
        visibilityRecheckHandler.removeCallbacks(visibilityRecheck)
        if (shouldHide) {
            visibilityRecheckHandler.postDelayed(visibilityRecheck, VISIBILITY_RECHECK_MS)
        }
    }

    private fun setFloatingButtonVisible(visible: Boolean) {
        floatingButton.visibility = if (visible) View.VISIBLE else View.GONE
    }

    /**
     * Relaunches a watched app whose notifications all disappeared after it
     * had been active — i.e. it was killed, force-stopped or swiped away.
     * Per-app backoff prevents relaunch loops when an app cannot stay up.
     */
    private fun checkAppsAlive(topPackage: String) {
        // While the keyguard is locked the user is (or is about to be) on the
        // lockscreen: relaunching driver apps behind it steals focus when the
        // unlock lands. Keep-alive resumes after the device is open.
        if (isKeyguardLocked()) {
            Log.d(TAG, "keepAlive: keyguard locked, skip")
            return
        }
        val now = System.currentTimeMillis()
        val relaunched = mutableSetOf<String>()
        for ((pkg, _) in TrackedApps.installedTracked(this)) {
            if (pkg == topPackage) {
                Log.d(TAG, "keepAlive: $pkg is top, skip")
                continue
            }
            // Alive while its notifications are up (online/driving state).
            if (AppLiveness.activeCount(pkg) > 0) {
                Log.d(TAG, "keepAlive: $pkg alive (notifications), skip")
                continue
            }
            // Only restart apps we have seen running, foregrounded or
            // launched this session — never apps the user has not opened.
            if (!AppLiveness.everSeen(pkg) && !AppLiveness.wasEverActive(pkg)) {
                Log.d(TAG, "keepAlive: $pkg not managed (never seen), skip")
                continue
            }
            if (now - (lastRelaunchAt[pkg] ?: 0L) < RELAUNCH_BACKOFF_MS) {
                Log.d(TAG, "keepAlive: $pkg backoff active, skip")
                continue
            }
            Log.i(TAG, "keepAlive: relaunching $pkg")
            lastRelaunchAt[pkg] = now
            launchPackage(pkg)
            relaunched += pkg
        }
        // The relaunch stole focus from whatever the user was doing (that is
        // topPackage right now); hand it back once the driver app has settled.
        if (relaunched.isNotEmpty()) {
            restoreFocusAfterRelaunch(relaunched)
        }
    }


    @Suppress("DEPRECATION") // MOVE_TO_FOREGROUND is the only usage-event signal for foreground app
    private fun queryTopPackage(): String {
        val usageStatsManager =
            getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
        val endTime = System.currentTimeMillis()
        val beginTime = endTime - (CHECK_INTERVAL_MS * 2)

        val events = usageStatsManager.queryEvents(beginTime, endTime)
        val event = UsageEvents.Event()
        var lastApp: String? = null

        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            if (event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND) {
                lastApp = event.packageName
            }
        }
        if (lastApp != null) lastKnownTopPackage = lastApp
        // No switch happened inside the window: the remembered app is still
        // on top, so keep reporting it instead of flashing the button.
        return lastApp ?: lastKnownTopPackage.orEmpty()
    }

    private fun dpToPx(dp: Int): Int =
        (dp * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        super.onDestroy()
        runningInstance = null
        runCatching { unregisterReceiver(screenReceiver) }
        if (::checkAppHandler.isInitialized) {
            checkAppHandler.removeCallbacksAndMessages(null)
        }
        longPressHandler.removeCallbacksAndMessages(null)
        visibilityRecheckHandler.removeCallbacksAndMessages(null)
        runCatching {
            (applicationContext as? Application)
                ?.unregisterActivityLifecycleCallbacks(activityCallbacks)
        }
        if (::windowManager.isInitialized && ::floatingButton.isInitialized) {
            runCatching { windowManager.removeView(floatingButton) }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        /**
         * The live service instance, so the menu can apply transparency
         * changes immediately without restarting the service. Null when the
         * service is not running.
         */
        @Volatile
        private var runningInstance: FloatingService? = null

        /**
         * Applies a transparency change to the live overlay button, so the
         * menu slider takes effect immediately. No-op when the service is
         * not running.
         */
        fun applyButtonAlpha(alpha: Float) {
            runningInstance?.floatingButton?.alpha = alpha.coerceIn(0.2f, 1f)
        }

        /** Deliberate exit: turn the monitoring off for good until the app is reopened. */
        fun exit(context: Context) {
            // Stop any live alert (sound, vibration, full-screen notification) first.
            OrderAlert.stop(context)
            context.getSharedPreferences(FloatingButtonApp.PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(FloatingButtonApp.KEY_MONITORING_ON, false)
                .apply()
            Watchdog.cancel(context)
            context.stopService(Intent(context, FloatingService::class.java))
        }

        private const val TAG = "FBService"
        private const val NOTIFICATION_ID = 1
        private const val CHECK_INTERVAL_MS = 500L
        private const val GLOVE_OVERLAY_COOLDOWN_MS = 5_000L
        // Cold starts of big driver apps can take several seconds; the
        // ladder must outlast them or the restore gives up too early.
        private val RESTORE_ATTEMPT_DELAYS_MS = longArrayOf(1500L, 4000L, 7000L, 11000L, 16000L)
        private const val LONG_PRESS_MS = 2_500L
        private const val KEEP_ALIVE_INTERVAL_MS = 60_000L
        private const val RELAUNCH_BACKOFF_MS = 5 * 60_000L
        private const val VISIBILITY_RECHECK_MS = 3_000L

        /**
         * How long a foreign app may sit on top of the keyguard before it is
         * considered a hung order-accept flow and force-stopped. Generous so
         * a legitimately interactive lock-screen notification is never killed.
         */
        private const val HUNG_ORDER_KILL_AFTER_MS = 20_000L

        /** Minimum gap between two hung-order force-stop attempts. */
        private const val HUNG_ORDER_KILL_COOLDOWN_MS = 30_000L
    }
}
