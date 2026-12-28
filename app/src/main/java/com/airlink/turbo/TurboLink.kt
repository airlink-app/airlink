package com.airlink.turbo

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Looper
import com.airlink.core.TurboStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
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
    private val app = context.applicationContext

    /** The step that last failed, in words the user can pass on. */
    var problem = ""
        private set

    /** Returns null on success, otherwise Android's reason for refusing. */
    private suspend fun p2p(action: (WifiP2pManager, WifiP2pManager.Channel, WifiP2pManager.ActionListener) -> Unit): String? {
        val m = manager ?: return "no Wi-Fi Direct"
        val c = channel ?: return "no Wi-Fi Direct"
        return withTimeoutOrNull(5000) {
            suspendCancellableCoroutine<String> { done ->
                val listener = object : WifiP2pManager.ActionListener {
                    override fun onSuccess() { if (done.isActive) done.resume("") }
                    override fun onFailure(reason: Int) {
                        if (done.isActive) done.resume(
                            when (reason) {
                                WifiP2pManager.BUSY -> "busy"
                                WifiP2pManager.P2P_UNSUPPORTED -> "not supported"
                                else -> "error $reason"
                            },
                        )
                    }
                }
                runCatching { action(m, c, listener) }
                    .onFailure { if (done.isActive) done.resume(it.javaClass.simpleName) }
            }
        }.let { if (it == null) "no answer" else it.ifEmpty { null } }
    }

    /** Reasons this phone can't start at all. */
    private fun blocker(): String? = when {
        manager == null || channel == null ||
            !app.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT) -> "this phone has no Wi-Fi Direct"
        !app.getSystemService(WifiManager::class.java).isWifiEnabled -> "Wi-Fi is off"
        Build.VERSION.SDK_INT <= 32 && !app.getSystemService(LocationManager::class.java).isLocationEnabled ->
            "Location is off"
        else -> null
    }

    /** Leftover groups, invitations and scans all make Android answer "busy". */
    private suspend fun clear() {
        p2p { m, c, l -> m.stopPeerDiscovery(c, l) }
        p2p { m, c, l -> m.cancelConnect(c, l) }
        p2p { m, c, l -> m.removeGroup(c, l) }
        delay(600)
    }

    private fun config(network: String, passphrase: String, band: Int) = WifiP2pConfig.Builder()
        .setNetworkName(network)
        .setPassphrase(passphrase)
        .setGroupOperatingBand(band)
        .build()

    private suspend fun groupInfo(): WifiP2pGroup? {
        val m = manager ?: return null
        val c = channel ?: return null
        repeat(10) {
            val group = withTimeoutOrNull(1000) {
                suspendCancellableCoroutine<WifiP2pGroup?> { done ->
                    runCatching { m.requestGroupInfo(c) { if (done.isActive) done.resume(it) } }
                        .onFailure { if (done.isActive) done.resume(null) }
                }
            }
            if (group?.passphrase != null) return group
            delay(500)
        }
        return null
    }

    /** Receiver: create the group and listen. Returns null if this phone can't; see [problem]. */
    suspend fun host(): TurboInfo? {
        blocker()?.let { problem = it; return null }
        val random = SecureRandom()
        fun text(length: Int) = (1..length).joinToString("") { "abcdefghjkmnpqrstuvwxyz23456789"[random.nextInt(31)].toString() }
        var network = "DIRECT-al-AirLink-${text(5)}"
        var passphrase = text(16)
        active = true
        var reason = ""
        var created = false
        // 5 GHz first, then any band, then a group Android names itself, which more phones accept.
        for (band in listOf(WifiP2pConfig.GROUP_OWNER_BAND_5GHZ, WifiP2pConfig.GROUP_OWNER_BAND_AUTO, null)) {
            clear()
            val refused = p2p { m, c, l ->
                if (band == null) m.createGroup(c, l) else m.createGroup(c, config(network, passphrase, band), l)
            }
            if (refused != null) {
                reason = refused
                continue
            }
            val group = groupInfo()
            if (group == null) {
                reason = "it never started"
                continue
            }
            network = group.networkName
            passphrase = group.passphrase
            created = true
            break
        }
        if (!created) {
            problem = "couldn't create the direct network ($reason). Turn off hotspot and screen casting"
            return null
        }
        val listening = withContext(Dispatchers.IO) { ServerSocket(0).apply { soTimeout = 60_000 } }
        server = listening
        return TurboInfo(network, passphrase, listening.localPort, ByteArray(TurboStream.TOKEN_SIZE).also(random::nextBytes))
    }

    /** Receiver: wait for the sender. */
    suspend fun accept(): Socket = withContext(Dispatchers.IO) {
        val listening = server ?: throw IOException("Turbo closed")
        listening.accept().also {
            it.soTimeout = 20_000
            socket = it
        }
    }

    /** This phone's address on a Wi-Fi Direct group, once it has joined one. */
    private fun localAddress(prefix: String): InetAddress? = runCatching {
        NetworkInterface.getNetworkInterfaces().asSequence()
            .flatMap { it.inetAddresses.asSequence() }
            .firstOrNull { it is Inet4Address && it.hostAddress?.startsWith(prefix) == true }
    }.getOrNull()

    /** Sender: join the group and open the socket. Returns null if it can't; see [problem]. */
    suspend fun join(info: TurboInfo): Socket? {
        blocker()?.let { problem = it; return null }
        active = true
        var reason = "network not found"
        val result = withTimeoutOrNull(45_000) {
            var found: Socket? = null
            while (found == null) {
                clear()
                val refused = p2p { m, c, l ->
                    m.connect(c, config(info.network, info.passphrase, WifiP2pConfig.GROUP_OWNER_BAND_AUTO), l)
                }
                if (refused != null) {
                    reason = refused
                    delay(1500)
                    continue
                }
                // A request can be accepted and still go nowhere, so ask again after a while.
                var tries = 0
                while (found == null && tries++ < 20) {
                    val local = localAddress("192.168.49.")
                    if (local != null) {
                        reason = "joined, but the phones couldn't reach each other. Turn off any VPN"
                        found = withContext(Dispatchers.IO) { open(local, info.port) }
                    }
                    if (found == null) delay(500)
                }
            }
            found
        }
        if (result == null) problem = "couldn't join the direct network ($reason)"
        socket = result
        return result
    }

    private fun open(local: InetAddress, port: Int): Socket? {
        val attempt = Socket()
        return runCatching {
            attempt.bind(InetSocketAddress(local, 0))
            // A Wi-Fi Direct group owner always has this address.
            attempt.connect(InetSocketAddress("192.168.49.1", port), 1000)
            attempt.sendBufferSize = 1024 * 1024
            attempt
        }.getOrElse { attempt.close(); null }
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
