package com.airlink.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import com.airlink.AirLinkApp
import com.airlink.transfer.Phase
import com.airlink.transfer.UiState
import com.airlink.ui.PanelActivity
import kotlinx.coroutines.*

/** Keeps the process in the foreground while a connected session is running. */
class TransferService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var watcher: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val controller = (application as AirLinkApp).controller
        if (intent?.action == CANCEL) {
            controller.cancel()
            stopSelf()
            return START_NOT_STICKY
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Transfers", NotificationManager.IMPORTANCE_LOW))
        startForeground(1, notification(controller.state.value), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        watcher?.cancel()
        watcher = scope.launch {
            while (controller.state.value.phase !in listOf(Phase.Done, Phase.Idle)) {
                manager.notify(1, notification(controller.state.value))
                delay(1000)
            }
            delay(1500) // let the final message leave before the process loses foreground priority
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun notification(state: UiState): Notification {
        val percent = if (state.total > 0) (state.bytes * 100 / state.total).toInt() else 0
        val cancel = PendingIntent.getService(
            this, 0, Intent(this, TransferService::class.java).setAction(CANCEL), PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle(if (state.sending) "Sending with AirLink" else "Receiving with AirLink")
            .setContentText(state.currentFile.ifEmpty { state.peerName })
            .setProgress(100, percent, state.total == 0L)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setContentIntent(
                PendingIntent.getActivity(this, 1, Intent(this, PanelActivity::class.java), PendingIntent.FLAG_IMMUTABLE),
            )
            .addAction(Notification.Action.Builder(null, "Cancel", cancel).build())
            .build()
    }

    override fun onDestroy() {
        scope.cancel()
    }

    companion object {
        private const val CHANNEL = "transfers"
        private const val CANCEL = "com.airlink.CANCEL"
        fun start(context: Context) {
            context.startForegroundService(Intent(context, TransferService::class.java))
        }
    }
}
