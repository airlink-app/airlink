package com.airlink

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.provider.Settings
import com.airlink.transfer.TransferController
import com.airlink.ui.PanelActivity

class AirLinkApp : Application() {
    val controller by lazy { TransferController(this).also { it.onIncoming = ::showRequest } }

    /** Pops the panel over the current screen, or falls back to a notification. */
    private fun showRequest() {
        if (panelVisible) return
        val panel = Intent(this, PanelActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        // Some phones block the pop-up silently, so a notification is posted as well.
        if (Settings.canDrawOverlays(this)) runCatching { startActivity(panel) }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel("requests", "Incoming requests", NotificationManager.IMPORTANCE_HIGH),
        )
        manager.notify(
            2,
            Notification.Builder(this, "requests")
                .setSmallIcon(R.drawable.ic_airlink)
                .setContentTitle("${controller.state.value.peerName} wants to share")
                .setContentText("Tap to respond")
                .setAutoCancel(true)
                .setTimeoutAfter(60_000)
                .setContentIntent(PendingIntent.getActivity(this, 2, panel, PendingIntent.FLAG_IMMUTABLE))
                .build(),
        )
    }

    companion object {
        var panelVisible = false
    }
}
