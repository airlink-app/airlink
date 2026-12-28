package com.airlink.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager
import android.text.format.Formatter
import com.airlink.AirLinkApp
import com.airlink.people.Visibility
import com.airlink.transfer.Phase
import com.airlink.transfer.TransferController
import com.airlink.transfer.UiState
import com.airlink.ui.PanelActivity
import kotlinx.coroutines.*

/** Foreground service for running transfers and, when turned on, for staying discoverable. */
class TransferService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var watcher: Job? = null
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null
    private val bar by lazy {
        MiniBar(this) {
            startActivity(Intent(this, PanelActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    private fun updateBar(state: UiState) {
        val moving = state.phase in listOf(Phase.Preparing, Phase.AwaitingApproval, Phase.Transferring, Phase.Verifying)
        val linkedResult = state.phase == Phase.Connected && state.notice.isNotEmpty()
        val finished = (state.phase == Phase.Done || linkedResult) && bar.shown
        if (state.linking) return bar.hide()
        if (AirLinkApp.panelVisible || !(moving || finished)) return bar.hide()
        val percent = if (state.total > 0) (state.bytes * 100 / state.total).toInt() else 0
        if (finished) {
            val text = if (linkedResult) state.notice else if (state.success) "Transfer complete ✓" else state.message
            bar.show(text, if (state.success) 100 else percent)
        } else {
            val speed = state.speed?.let { " · ${Formatter.formatFileSize(this, it.current.toLong())}/s" } ?: ""
            bar.show("${if (state.sending) "Sending" else "Receiving"} $percent%$speed  ⌃", percent)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val controller = (application as AirLinkApp).controller
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Transfers", NotificationManager.IMPORTANCE_LOW))
        val started = runCatching {
            startForeground(1, notification(controller), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        }.isSuccess
        if (!started) {
            stopSelf()
            return START_NOT_STICKY
        }
        running = true
        when (intent?.action) {
            OFF -> controller.setVisibility(Visibility.Off)
        }
        watcher?.cancel()
        watcher = scope.launch { watch(controller, manager) }
        return if (controller.visibility.value == Visibility.Off) START_NOT_STICKY else START_STICKY
    }

    private suspend fun watch(controller: TransferController, manager: NotificationManager) {
        var unseen = 0
        while (true) {
            val phase = controller.state.value.phase
            val active = controller.busy
            if (!active && controller.visibility.value == Visibility.Off) break
            if (radiosOn()) controller.arm() else controller.disarm()
            holdLocks(active)
            updateBar(controller.state.value)
            // A finished request nobody looked at must not block the next one.
            unseen = if (phase == Phase.Done && !AirLinkApp.panelVisible) unseen + 1 else 0
            // Keep a sender's Resume button around for ten minutes.
            val last = controller.state.value
            if (unseen > (if (last.resumable && last.sending) 1200 else 20)) controller.reset()
            manager.notify(1, notification(controller))
            delay(500)
        }
        holdLocks(false)
        updateBar(controller.state.value)
        if (bar.shown) delay(5000)
        delay(1500) // let the final message leave before the process loses foreground priority
        stopSelf()
    }

    private fun radiosOn() = runCatching {
        getSystemService(BluetoothManager::class.java).adapter?.isEnabled == true
    }.getOrDefault(false)

    /** Stops the CPU and Wi-Fi from dozing in the middle of a transfer. */
    private fun holdLocks(hold: Boolean) {
        if (hold && wake == null) {
            wake = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "airlink:transfer")
                .apply { acquire(30 * 60_000L) }
            wifi = applicationContext.getSystemService(WifiManager::class.java)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "airlink:transfer")
                .apply { acquire() }
        } else if (!hold) {
            wake?.takeIf { it.isHeld }?.release()
            wifi?.takeIf { it.isHeld }?.release()
            wake = null
            wifi = null
        }
    }

    private fun action(name: String, code: Int) = PendingIntent.getService(
        this, code, Intent(this, TransferService::class.java).setAction(name), PendingIntent.FLAG_IMMUTABLE,
    )

    private fun notification(controller: TransferController): Notification {
        val state: UiState = controller.state.value
        val builder = Notification.Builder(this, CHANNEL)
            .setSmallIcon(com.airlink.R.drawable.ic_airlink)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setContentIntent(
                PendingIntent.getActivity(this, 1, Intent(this, PanelActivity::class.java), PendingIntent.FLAG_IMMUTABLE),
            )
        if (!controller.busy) {
            val who = if (controller.visibility.value == Visibility.Paired) "paired devices" else "everyone nearby"
            return builder.setContentTitle("AirLink is discoverable")
                .setContentText("Visible to $who")
                .addAction(Notification.Action.Builder(null, "Turn off", action(OFF, 1)).build())
                .build()
        }
        val percent = if (state.total > 0) (state.bytes * 100 / state.total).toInt() else 0
        val title = when {
            state.phase == Phase.Connected -> "AirLink connected"
            state.phase == Phase.Group -> "AirLink group"
            state.sending -> "Sending with AirLink"
            else -> "Receiving with AirLink"
        }
        return builder.setContentTitle(title)
            .setContentText(state.peerName)
            .setProgress(100, percent, state.total == 0L)
            .build()
    }

    override fun onDestroy() {
        running = false
        holdLocks(false)
        bar.hide()
        scope.cancel()
    }

    companion object {
        private const val CHANNEL = "transfers"
        private const val OFF = "com.airlink.OFF"
        var running = false
            private set
        fun start(context: Context) {
            context.startForegroundService(Intent(context, TransferService::class.java))
        }
    }
}
