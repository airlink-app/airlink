package com.airlink.tile

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.airlink.AirLinkApp
import com.airlink.people.Visibility
import com.airlink.ui.PanelActivity

/** Quick settings button that opens AirLink on the Send / Receive screen. */
class AirLinkTile : TileService() {
    override fun onStartListening() {
        val bluetooth = runCatching {
            getSystemService(BluetoothManager::class.java).adapter?.isEnabled == true
        }.getOrDefault(false)
        val visible = bluetooth && (application as AirLinkApp).controller.visibility.value != Visibility.Off
        qsTile?.apply { state = if (visible) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE; updateTile() }
    }

    override fun onClick() {
        if (isLocked) unlockAndRun(::open) else open()
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun open() {
        val intent = Intent(this, PanelActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE))
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }
}
