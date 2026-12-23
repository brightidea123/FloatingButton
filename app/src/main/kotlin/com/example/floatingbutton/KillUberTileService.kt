package com.example.floatingbutton

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * Quick Settings tile that force-stops Uber Driver on demand.
 *
 * Uber Driver can hang while showing its order-accept screen over the
 * keyguard, blocking all input on the lock screen. Rather than killing
 * suspect apps automatically, this tile lets the user pull down the
 * control center and tap to kill Uber Driver manually when the GUI is
 * inaccessible. The kill runs through Shizuku shell privileges so it
 * works even when the app's own process is constrained.
 */
class KillUberTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        qsTile.label = getString(R.string.qs_kill_uber_label)
        qsTile.contentDescription = getString(R.string.qs_kill_uber_desc)
        qsTile.state = Tile.STATE_INACTIVE
        qsTile.updateTile()
    }

    override fun onClick() {
        super.onClick()
        // Fire-and-forget: the tile collapses the panel, and the kill runs
        // on a background thread so a slow Shizuku call never blocks UI.
        Thread {
            val ok = UnlockInjector.runShellCommand(
                listOf("am", "force-stop", UBER_DRIVER_PKG)
            )
            android.util.Log.i(TAG, "QS tile kill $UBER_DRIVER_PKG -> ${if (ok) "ok" else "failed"}")
        }.apply { isDaemon = true; name = "fb-qs-kill" }.start()
    }

    companion object {
        private const val TAG = "KillUberTile"
        private const val UBER_DRIVER_PKG = "com.ubercab.driver"
    }
}