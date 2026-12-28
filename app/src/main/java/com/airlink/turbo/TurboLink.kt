package com.airlink.turbo

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import android.os.Looper
import com.airlink.core.TurboStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import kotlin.coroutines.resume

/** What the sender needs to join. It only ever travels over the encrypted Nearby connection. */
class TurboInfo(val network: String, val passphrase: String, val port: Int, val token: ByteArray)

/**
 * A private Wi-Fi Direct group owned by the receiver, with one TCP socket for file data.
 * No internet or router is involved.
 */
@SuppressLint("MissingPermission") // Callers hold the Nearby Wi-Fi or location permission; failures return false.
class TurboLink(context: Context) {
    private val manager = context.getSystemService(WifiP2pManager::class.java)
    private val channel = manager?.initialize(context, Looper.getMainLooper(), null)
    private var server: ServerSocket? = null
    private var socket: Socket? = null
    private var active = false

    private suspend fun p2p(action: (WifiP2pManager, WifiP2pManager.Channel, WifiP2pManager.ActionListener) -> Unit): Boolean {
        val m = manager ?: return false
        val c = channel ?: return false
        return suspendCancellableCoroutine { done ->
            val listener = object : WifiP2pManager.ActionListener {
                override fun onSuccess() { if (done.isActive) done.resume(true) }
                override fun onFailure(reason: Int) { if (done.isActive) done.resume(false) }
            }
            runCatching { action(m, c, listener) }.onFailure { if (done.isActive) done.resume(false) }
        }
    }

    private fun config(network: String, passphrase: String, band: Int) = WifiP2pConfig.Builder()
        .setNetworkName(network)
        .setPassphrase(passphrase)
        .setGroupOperatingBand(band)
        .build()

    /** Receiver: create the group and listen. Returns null if this phone can't. */
    suspend fun host(): TurboInfo? = withTimeoutOrNull(8000) {
        val random = SecureRandom()
        fun text(length: Int) = (1..length).joinToString("") { "abcdefghjkmnpqrstuvwxyz23456789"[random.nextInt(31)].toString() }
        val network = "DIRECT-al-AirLink-${text(5)}"
        val passphrase = text(16)
        p2p { m, c, l -> m.removeGroup(c, l) } // clear a group left over from before
        active = true
        // 5 GHz is much faster; some phones can't while joined to a 2.4 GHz network.
        val created = listOf(WifiP2pConfig.GROUP_OWNER_BAND_5GHZ, WifiP2pConfig.GROUP_OWNER_BAND_AUTO).any { band ->
            p2p { m, c, l -> m.createGroup(c, config(network, passphrase, band), l) }
        }
        if (!created) return@withTimeoutOrNull null
        val listening = withContext(Dispatchers.IO) { ServerSocket(0).apply { soTimeout = 30_000 } }
        server = listening
        TurboInfo(network, passphrase, listening.localPort, ByteArray(TurboStream.TOKEN_SIZE).also(random::nextBytes))
    }

    /** Receiver: wait for the sender. */
    suspend fun accept(): Socket = withContext(Dispatchers.IO) {
        val listening = server ?: throw IOException("Turbo closed")
        listening.accept().also {
            it.soTimeout = 20_000
            socket = it
        }
    }

    /** Sender: join the group and open the socket. Returns null if it can't within the time allowed. */
    suspend fun join(info: TurboInfo): Socket? = withTimeoutOrNull(20_000) {
        active = true
        val joined = p2p { m, c, l ->
            m.connect(c, config(info.network, info.passphrase, WifiP2pConfig.GROUP_OWNER_BAND_AUTO), l)
        }
        if (!joined) return@withTimeoutOrNull null
        var result: Socket? = null
        while (result == null) {
            result = withContext(Dispatchers.IO) {
                val attempt = Socket()
                runCatching {
                    // A Wi-Fi Direct group owner always has this address.
                    attempt.connect(InetSocketAddress("192.168.49.1", info.port), 1000)
                    attempt.sendBufferSize = 1024 * 1024
                    attempt
                }.getOrElse { attempt.close(); null }
            }
            if (result == null) delay(500)
        }
        socket = result
        result
    }

    fun close() {
        runCatching { socket?.close() }
        runCatching { server?.close() }
        socket = null
        server = null
        if (!active) return
        active = false
        val m = manager ?: return
        val c = channel ?: return
        runCatching { m.cancelConnect(c, null) }
        runCatching { m.removeGroup(c, null) }
    }
}
