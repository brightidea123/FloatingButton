package com.example.floatingbutton

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/** QA helper: fires a fake order alert to test the pipeline without a real notification. */
class TestAlertReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Log.i(TAG, "test alert requested")
        OrderAlert.trigger(context, "New order", "Test order alert from QA receiver", "")
    }
    private companion object { const val TAG = "TestAlert" }
}
