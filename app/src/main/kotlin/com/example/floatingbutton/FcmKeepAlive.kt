package com.example.floatingbutton

import android.content.Context
import android.util.Log
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService

/**
 * Optional keep-alive hook: apps with an active Google Cloud Messaging (FCM)
 * connection are exempted from HyperOS's aggressive background kills.
 *
 * Stays dormant until real Firebase credentials are filled in below. When
 * enabled, the FCM connection keeps the process alive so the watchdog can
 * relaunch the tracked delivery apps overnight.
 */
object FcmKeepAlive {

    private const val TAG = "FcmKeepAlive"

    // Fill these from your Firebase console (project ID, Android app's API key
    // and application ID) to activate the FCM keep-alive. Left blank = disabled.
    const val PROJECT_ID = ""
    const val API_KEY = ""
    const val APP_ID = ""

    fun init(context: Context) {
        if (PROJECT_ID.isBlank() || API_KEY.isBlank() || APP_ID.isBlank()) {
            Log.i(TAG, "FCM keep-alive disabled (no Firebase credentials)")
            return
        }
        runCatching {
            if (FirebaseApp.getApps(context).isEmpty()) {
                val options = FirebaseOptions.Builder()
                    .setApplicationId(APP_ID)
                    .setApiKey(API_KEY)
                    .setProjectId(PROJECT_ID)
                    .build()
                FirebaseApp.initializeApp(context, options)
            }
            FirebaseMessaging.getInstance().token
                .addOnSuccessListener { Log.i(TAG, "FCM token: ${it.take(24)}...") }
                .addOnFailureListener { Log.w(TAG, "FCM token failed: ${it.message}") }
            Log.i(TAG, "FCM keep-alive initialized")
        }
    }
}

/** Receives FCM callbacks so the connection is a genuine, maintained one. */
class FcmService : FirebaseMessagingService() {

    override fun onNewToken(token: String) {
        Log.i("FcmKeepAlive", "FCM onNewToken: ${token.take(24)}...")
    }

    override fun onMessageReceived(message: com.google.firebase.messaging.RemoteMessage) {
        Log.i("FcmKeepAlive", "FCM message received: ${message.messageId}")
    }
}
