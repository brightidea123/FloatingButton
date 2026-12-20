package com.example.floatingbutton

import android.app.AlarmManager
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import android.os.Build
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import kotlin.math.abs

/**
 * Fires the fail-proof "new order" alert:
 *  - looping alarm tone on the ALARM stream (audible even in silent mode)
 *  - alarm volume boosted to max while the alert is active, then restored
 *  - repeating heavy vibration
 *  - full-screen-intent notification so the screen wakes even when locked
 *  - full-screen AlertActivity with Open / Dismiss
 */
object OrderAlert {

    private const val TAG = "OrderAlert"
    private const val ALERT_NOTIFICATION_ID = 1001
    private const val DEBOUNCE_MS = 1500L
    private const val STOP_ACTION = "com.example.floatingbutton.ALERT_STOP"
    private const val RETRY_REQUEST_CODE = 4712
    private const val MAX_RETRIES = 3

    private var mediaPlayer: MediaPlayer? = null
    private var vibrator: Vibrator? = null
    private var savedAlarmVolume = -1
    private var lastTriggerAt = 0L
    private var toneGenerator: ToneGenerator? = null
    private var toneHandler: Handler? = null
    private var wakeLock: PowerManager.WakeLock? = null

    fun trigger(context: Context, title: String, text: String, sourcePackage: String = "") {
        val now = SystemClock.elapsedRealtime()
        if (abs(now - lastTriggerAt) < DEBOUNCE_MS) return
        lastTriggerAt = now

        Log.i(TAG, "trigger: title=$title text=${text.take(80)} pkg=$sourcePackage")
        ensureAlertChannel(context)
        armRetry(context, title, text, sourcePackage)
        postFullScreenNotification(context, title, text, sourcePackage)
        launchAlertTarget(context, title, text, sourcePackage)
        startAlarmSound(context)
        startVibration(context)
        acquireWakeLock(context)
    }

    fun notificationId(): Int = ALERT_NOTIFICATION_ID

    fun stop(context: Context) {
        Log.i(TAG, "stop: alert stopped")
        releaseSound()
        stopVibration()
        restoreAlarmVolume(context)
        releaseWakeLock()
        cancelRetry(context)
        (context.getSystemService(NotificationManager::class.java))
            .cancel(ALERT_NOTIFICATION_ID)
    }

    /**
     * Persists the alert and arms a visibility check: if the alert screen
     * has not reported itself visible within 5 seconds (suppressed
     * full-screen intent, frozen process, HyperOS background limits), the
     * alarm re-fires everything. State lives in prefs, so the retry
     * survives even a killed process.
     */
    private fun armRetry(context: Context, title: String, text: String, sourcePackage: String) {
        alertPrefs(context).edit()
            .putBoolean(FloatingButtonApp.KEY_ALERT_PENDING, true)
            .putBoolean(FloatingButtonApp.KEY_ALERT_VISIBLE, false)
            .putInt(FloatingButtonApp.KEY_ALERT_ATTEMPTS, 0)
            .putString(FloatingButtonApp.KEY_ALERT_TITLE, title)
            .putString(FloatingButtonApp.KEY_ALERT_TEXT, text)
            .putString(FloatingButtonApp.KEY_ALERT_PKG, sourcePackage)
            .apply()
        scheduleRetry(context, 5000)
    }

    /** Called by AlertActivity when it becomes visible: stands the ladder down. */
    fun markActivityShown(context: Context) {
        alertPrefs(context).edit()
            .putBoolean(FloatingButtonApp.KEY_ALERT_VISIBLE, true)
            .apply()
        cancelRetry(context)
    }

    /**
     * The visibility check fired and the alert never showed up: re-post
     * the notification, re-launch the activity, restart the looping alarm
     * and vibration, then schedule the next check. Wakes a fresh process
     * when the app was killed.
     */
    fun retry(context: Context) {
        val prefs = alertPrefs(context)
        if (!prefs.getBoolean(FloatingButtonApp.KEY_ALERT_PENDING, false)) return
        if (prefs.getBoolean(FloatingButtonApp.KEY_ALERT_VISIBLE, false)) {
            cancelRetry(context)
            return
        }
        val attempts = prefs.getInt(FloatingButtonApp.KEY_ALERT_ATTEMPTS, 0)
        if (attempts >= MAX_RETRIES) {
            Log.w(TAG, "retry: gave up after $attempts attempts")
            return
        }
        prefs.edit().putInt(FloatingButtonApp.KEY_ALERT_ATTEMPTS, attempts + 1).apply()
        val title = prefs.getString(FloatingButtonApp.KEY_ALERT_TITLE, "").orEmpty()
        val text = prefs.getString(FloatingButtonApp.KEY_ALERT_TEXT, "").orEmpty()
        val pkg = prefs.getString(FloatingButtonApp.KEY_ALERT_PKG, "").orEmpty()
        Log.i(TAG, "retry ${attempts + 1}: alert not confirmed visible, re-firing")
        postFullScreenNotification(context, title, text, pkg)
        launchAlertTarget(context, title, text, pkg)
        startAlarmSound(context)
        startVibration(context)
        acquireWakeLock(context)
        scheduleRetry(context, 6000)
    }

    private fun scheduleRetry(context: Context, delayMs: Long) {
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        runCatching {
            am.setExactAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                System.currentTimeMillis() + delayMs,
                retryPendingIntent(context)
            )
        }
    }

    private fun cancelRetry(context: Context) {
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        runCatching { am.cancel(retryPendingIntent(context)) }
        alertPrefs(context).edit()
            .putBoolean(FloatingButtonApp.KEY_ALERT_PENDING, false)
            .apply()
    }

    private fun retryPendingIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            RETRY_REQUEST_CODE,
            Intent(context, AlertRetryReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun alertPrefs(context: Context) =
        context.getSharedPreferences(FloatingButtonApp.PREFS_NAME, Context.MODE_PRIVATE)

    /** Keeps the CPU awake while the alarm is up so it cannot be frozen. */
    private fun acquireWakeLock(context: Context) {
        val pm = context.getSystemService(PowerManager::class.java) ?: return
        val lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "FloatingButton:OrderAlert")
        lock.setReferenceCounted(false)
        runCatching { lock.acquire(10 * 60 * 1000L) }
        wakeLock = lock
    }

    private fun releaseWakeLock() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
    }

    private fun ensureAlertChannel(context: Context) {
        val channel = NotificationChannel(
            FloatingButtonApp.CHANNEL_ALERTS_ID,
            context.getString(R.string.alerts_channel_name),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = context.getString(R.string.alerts_channel_description)
            enableVibration(false) // vibration is handled directly for a heavier pattern
            setBypassDnd(true)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun postFullScreenNotification(
        context: Context,
        title: String,
        text: String,
        sourcePackage: String
    ) {
        // Tap and full-screen both open the alert screen; never dismiss on show.
        val contentIntent = alertPendingIntent(context, "", sourcePackage)
        val deleteIntent = PendingIntent.getBroadcast(
            context,
            3,
            Intent(context, AlertStopReceiver::class.java).setAction(STOP_ACTION),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, FloatingButtonApp.CHANNEL_ALERTS_ID)
            .setSmallIcon(R.drawable.ic_floating_button)
            .setContentTitle(title.ifBlank { context.getString(R.string.alert_title_fallback) })
            .setContentText(text)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setAutoCancel(true)
            .setFullScreenIntent(contentIntent, true)
            .setContentIntent(contentIntent)
            .setDeleteIntent(deleteIntent)
            .addAction(
                R.drawable.ic_floating_button,
                context.getString(R.string.alert_action_open),
                PendingIntent.getBroadcast(
                    context,
                    4,
                    Intent(context, AlertStopReceiver::class.java)
                        .setAction(AlertStopReceiver.ACTION_OPEN_APP),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
            .build()

        context.getSystemService(NotificationManager::class.java)
            .notify(ALERT_NOTIFICATION_ID, notification)
    }

    private fun alertPendingIntent(
        context: Context,
        action: String,
        sourcePackage: String = ""
    ): PendingIntent {
        val intent = Intent(context, AlertActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            this.action = action
            putExtra(AlertActivity.EXTRA_PACKAGE, sourcePackage)
        }
        return PendingIntent.getActivity(
            context,
            if (action == AlertActivity.ACTION_DISMISS) 2 else 1,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun isKeyguardLocked(context: Context): Boolean =
        runCatching {
            context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true
        }.getOrDefault(false)

    /**
     * Picks the right alert screen: on a locked device the glove-mode
     * pattern screen takes over (it shows over the keyguard, unlocks the
     * device through Shizuku and jumps into the tracked app); otherwise
     * the plain Open/Dismiss alert screen. Wakes the screen first when it
     * is off, through Shizuku when available.
     */
    private fun launchAlertTarget(
        context: Context,
        title: String,
        text: String,
        sourcePackage: String
    ) {
        val pm = context.getSystemService(PowerManager::class.java)
        if (pm != null && !pm.isInteractive) UnlockInjector.wakeScreen(context)
        runCatching {
            val target = if (isKeyguardLocked(context)) {
                Intent(context, LockScreenActivity::class.java).apply {
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP
                    )
                    putExtra(LockScreenActivity.EXTRA_ORDER_ALERT, true)
                    putExtra(LockScreenActivity.EXTRA_SOURCE_PACKAGE, sourcePackage)
                }
            } else {
                Intent(context, AlertActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    putExtra(AlertActivity.EXTRA_TITLE, title)
                    putExtra(AlertActivity.EXTRA_TEXT, text)
                    putExtra(AlertActivity.EXTRA_PACKAGE, sourcePackage)
                }
            }
            context.startActivity(target)
        }
    }

    private fun startAlarmSound(context: Context) {
        releaseSound()
        boostAlarmVolume(context)

        // 1. Bundled emergency two-tone alarm — loud, always present, loops.
        val bundled = Uri.parse("android.resource://${context.packageName}/raw/order_alarm")
        val started = playAlarmUri(context, bundled, "bundled")
        if (started) return

        // 2. Fall back to the device's own alarm ringtone.
        val systemUri = RingtoneManager.getActualDefaultRingtoneUri(context, RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
        if (systemUri != null && playAlarmUri(context, systemUri, "system")) return

        // 3. Last resort: ToneGenerator beeps on the alarm stream.
        startToneLoop(context)
    }

    private fun playAlarmUri(context: Context, uri: Uri, label: String): Boolean {
        return runCatching {
            mediaPlayer = MediaPlayer(context).apply {
                setDataSource(context, uri)
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                isLooping = true
                prepare()
                start()
            }
            Log.i(TAG, "alarm sound: $label playing")
            true
        }.getOrElse {
            Log.w(TAG, "alarm sound: $label failed: ${it.message}")
            mediaPlayer = null
            false
        }
    }

    @Suppress("DEPRECATION")
    private fun startToneLoop(context: Context) {
        Log.i(TAG, "alarm sound: ToneGenerator loop")
        runCatching {
            val level = if (maxVolumeEnabled(context)) ToneGenerator.MAX_VOLUME else 60
            toneGenerator = ToneGenerator(AudioManager.STREAM_ALARM, level)
            toneHandler = Handler(Looper.getMainLooper())
            var generation = 0
            val loop = object : Runnable {
                override fun run() {
                    if (generation != toneGeneration) return
                    runCatching { toneGenerator?.startTone(ToneGenerator.TONE_PROP_BEEP2, 800) }
                    toneHandler?.postDelayed(this, 1200)
                }
            }
            loop.run()
        }
    }

    private var toneGeneration = 0

    private fun releaseSound() {
        toneGeneration++
        runCatching {
            toneHandler?.removeCallbacksAndMessages(null)
            toneGenerator?.release()
        }
        toneHandler = null
        toneGenerator = null
        runCatching {
            mediaPlayer?.stop()
            mediaPlayer?.release()
        }
        mediaPlayer = null
    }

    @Suppress("DEPRECATION")
    private fun startVibration(context: Context) {
        stopVibration()
        val vib = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (context.getSystemService(VibratorManager::class.java))?.defaultVibrator
        } else {
            context.getSystemService(Vibrator::class.java)
        } ?: return
        if (!vib.hasVibrator()) return

        vibrator = vib
        val pattern = longArrayOf(0, 600, 250, 600, 250, 600)
        vib.vibrate(VibrationEffect.createWaveform(pattern, 0))
    }

    private fun stopVibration() {
        runCatching { vibrator?.cancel() }
        vibrator = null
    }

    private fun maxVolumeEnabled(context: Context): Boolean =
        context.getSharedPreferences(FloatingButtonApp.PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(FloatingButtonApp.KEY_MAX_ALARM_VOLUME, true)

    private fun boostAlarmVolume(context: Context) {
        if (!maxVolumeEnabled(context)) return
        val am = context.getSystemService(android.media.AudioManager::class.java) ?: return
        val max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_ALARM)
        val current = am.getStreamVolume(android.media.AudioManager.STREAM_ALARM)
        if (savedAlarmVolume < 0) savedAlarmVolume = current
        if (current < max) {
            runCatching {
                am.setStreamVolume(android.media.AudioManager.STREAM_ALARM, max, 0)
            }
        }
    }

    fun restoreAlarmVolume(context: Context) {
        if (savedAlarmVolume < 0) return
        val am = context.getSystemService(android.media.AudioManager::class.java) ?: return
        runCatching {
            am.setStreamVolume(
                android.media.AudioManager.STREAM_ALARM,
                savedAlarmVolume.coerceIn(0, am.getStreamMaxVolume(android.media.AudioManager.STREAM_ALARM)),
                0
            )
        }
        savedAlarmVolume = -1
    }
}
