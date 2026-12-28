package com.airlink.transfer

import android.app.KeyguardManager
import android.content.Context
import android.os.PowerManager
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import com.airlink.AirLinkApp
import com.airlink.proximity.BleProximity
import com.airlink.proximity.Haptics
import com.airlink.core.Msg
import com.airlink.core.Protocol
import com.airlink.core.ResumeStore
import com.airlink.core.TurboStream
import com.airlink.turbo.TurboInfo
import com.airlink.turbo.TurboLink
import com.airlink.core.Speed
import com.airlink.core.SpeedMeter
import com.airlink.core.deviceId
import com.airlink.core.handshakeData
import com.airlink.core.parseAdvert
import com.airlink.core.verifySignature
import com.airlink.people.Identity
import com.airlink.people.People
import com.airlink.people.Person
import com.airlink.people.Visibility
import com.airlink.files.FileStore
import com.airlink.files.Prepared
import com.airlink.files.SourceFile
import com.airlink.service.TransferService
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.*
import kotlinx.coroutines.*
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class Phase { Idle, Preparing, Discovering, Advertising, Connecting, Confirm, AwaitingApproval, Connected, Offered, Transferring, Verifying, Done }

const val TAP_DURATION_MS = 3000L

data class Peer(val id: String, val name: String, val tag: String, val version: Int)

data class UiState(
    val phase: Phase = Phase.Idle,
    val sending: Boolean = false,
    val selected: List<SourceFile> = emptyList(),
    val peers: List<Peer> = emptyList(),
    val peerName: String = "",
    val code: String = "",
    val incoming: List<Msg.Item> = emptyList(),
    val currentFile: String = "",
    val bytes: Long = 0,
    val total: Long = 0,
    val speed: Speed? = null,
    val verified: Int = 0,
    val message: String = "",
    val success: Boolean = false,
    val link: String = "",
    val peerVersion: Int = 0,
    val peerAvatar: ByteArray? = null,
    val startedAt: Long = 0,
    val elapsedMs: Long = 0,
    val fileCount: Int = 0,
    /** The phone being held close, while the pairing countdown runs. */
    val pairing: Peer? = null,
    val pairingStartedAt: Long = 0,
    /** This connection was started by holding the phones together. */
    val linking: Boolean = false,
    val peerId: String = "",
    /** Bytes that were already there from an interrupted attempt. */
    val resumed: Long = 0,
    /** The transfer was cut off and can be continued. */
    val resumable: Boolean = false,
    /** File data is going over AirLink's own Wi-Fi Direct link. */
    val turbo: Boolean = false,
)

/**
 * One transfer session at a time. All Nearby callbacks and state changes run on the main thread;
 * hashing and file copies run on Dispatchers.IO inside FileStore.
 *
 * Note: this MVP talks to Nearby directly. Extract a Transport interface before adding a second transport.
 */
class TransferController(private val context: Context) {
    private companion object {
        /** First version that understands tap pairing. */
        const val TAP_VERSION = 8
        const val TAP_MS = TAP_DURATION_MS
        /** First version that can continue an interrupted transfer. */
        const val RESUME_VERSION = 13
        /** First version with Turbo. */
        const val TURBO_VERSION = 14
        /** Smaller files are simply sent again. */
        const val STREAM_MIN = 20L * 1024 * 1024
    }

    private val client = Nearby.getConnectionsClient(context)
    private val store = FileStore(context)
    private val strategy = Strategy.P2P_POINT_TO_POINT
    private val serviceId = "com.airlink.transfer.v1"
    val identity = Identity()
    val people = People(context)
    @Suppress("DEPRECATION")
    val version = context.packageManager.getPackageInfo(context.packageName, 0).versionCode

    private val _visibility = MutableStateFlow(people.visibility)
    val visibility = _visibility.asStateFlow()
    /** True while advertising in the background for incoming requests. */
    private var armed = false
    private var fromStandby = false
    var onIncoming: () -> Unit = {}
    /** A phone was held close while the pop-up was closed. */
    var onTapDetected: () -> Unit = {}
    private var openRequestedAt = 0L
    private var scanStartedAt = 0L

    /** In paired-only mode the name is withheld and other phones hide us unless they saved us. */
    private fun advertisedName(): String {
        val pairedOnly = armed && _visibility.value == Visibility.Paired && !AirLinkApp.panelVisible
        val tag = "${identity.id.take(8)}~$version"
        return if (pairedOnly) "$tag~p|AirLink" else "$tag|${people.profile.value.name}"
    }

    private var token = ByteArray(0)
    private var peer: Person? = null
    private var peerKnowsMe: Boolean? = null
    private var iConfirmed = false
    private var peerConfirmed = false
    private var proceeded = false
    private val hashes = mutableMapOf<Int, String>()
    private val quality = MutableStateFlow(0)
    private var starting = false

    private val _state = MutableStateFlow(UiState())
    val state = _state.asStateFlow()

    private var scope = newScope()
    private var endpoint: String? = null
    private var prepared: List<Prepared> = emptyList()
    private var offer: Msg.Offer? = null
    private val items = mutableMapOf<Int, Msg.Item>()
    private val incomingFiles = mutableMapOf<Long, Payload>()
    private val incomingIndex = mutableMapOf<Long, Int>()
    private val arrived = mutableSetOf<Long>()
    private val outgoing = mutableMapOf<Long, Int>()
    private val descriptors = mutableMapOf<Long, ParcelFileDescriptor>()
    private val inFlight = mutableMapOf<Long, Long>()
    private var nextIndex = 0
    private var lastProgress = 0L
    private val saving = Mutex()
    private val ble = BleProximity(context)
    private var doneBytes = 0L
    private var meter: SpeedMeter? = null
    private var accepted = false

    private fun newScope() = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val phase get() = _state.value.phase
    private fun set(change: UiState.() -> UiState) = _state.update(change)

    val busy get() = phase !in listOf(Phase.Idle, Phase.Discovering, Phase.Advertising, Phase.Done)

    private val _nearest = MutableStateFlow<String?>(null)
    /** Tag of the phone that appears to be held close. */
    val nearest = _nearest.asStateFlow()

    private val haptics = Haptics(context)
    private var tapping = false
    private var searching = false
    private var armedPairedOnly = false
    private var lastAttempt = 0L
    private var skipTag: String? = null
    private var skipSeenAt = 0L
    private var lastTick = 0L
    private var offering: Job? = null
    private var tapAttempts = 0
    /** A paired device chosen in the Share menu: connect as soon as it shows up. */
    private var preferred: String? = null
    private val resumeStore = ResumeStore(File(context.filesDir, "resume"))
    private val offsets = mutableMapOf<Int, Long>()
    /** Receiver: files saved in an earlier attempt, with the hash they must still match. */
    private val alreadySaved = mutableMapOf<Int, String>()
    private val reading = mutableMapOf<Long, InputStream>()
    private val turbo = TurboLink(context)
    /** Set after Turbo fails, so the retry goes the normal way. */
    private var turboBlocked = false
    private var turboInfo: TurboInfo? = null
    private val turboArrived = mutableSetOf<Int>()
    private val turboBytes = AtomicLong()

    private val turboOn get() = people.turbo && !turboBlocked

    /** Turbo needs the Wi-Fi radio to itself, so Nearby must leave it alone. */
    private val connectionType
        get() = if (turboOn) ConnectionType.NON_DISRUPTIVE else ConnectionType.DISRUPTIVE

    fun setTurbo(on: Boolean) {
        people.turbo = on
        turboBlocked = false
        disarm()
    }
    private var dialedAt = 0L

    init {
        CoroutineScope(Dispatchers.IO).launch { resumeStore.prune(24 * 60 * 60_000L) }
        // Keeps advertising, discovery and the beacon matched to what the app is doing.
        CoroutineScope(Dispatchers.Main).launch {
            while (true) {
                val open = AirLinkApp.panelVisible
                if (ble.bluetoothOn) {
                    // Start searching as soon as a phone is around, so it's already known by the time they touch.
                    val prewarm = !open && phase == Phase.Idle && _visibility.value != Visibility.Off &&
                        inUse() && (ble.anyNearby() || _state.value.pairing != null)
                    tapMode(open && phase == Phase.Idle, prewarm)
                    ble.advertise(armed || phase == Phase.Advertising, identity.id.take(8))
                    // With Discovery on, keep listening from any screen while the phone is in use.
                    val background = !open && phase == Phase.Idle &&
                        _visibility.value != Visibility.Off && inUse()
                    val dialing = _state.value.linking && phase == Phase.Connecting
                    val looking = background || dialing ||
                        (open && (phase == Phase.Discovering || phase == Phase.Idle))
                    val now = SystemClock.elapsedRealtime()
                    // Android slows down very long scans, so start a fresh one now and then.
                    if (looking && now - scanStartedAt > 10 * 60_000L) {
                        ble.scan(false)
                        scanStartedAt = now
                    }
                    ble.scan(looking)
                    val close = if (looking) ble.closest() else null
                    _nearest.value = close
                    if (phase == Phase.Idle && (open || background)) watchForTap(close, open)
                    if (dialing) watchDial()
                } else {
                    ble.reset()
                    searching = false
                    _nearest.value = null
                }
                delay(if (open || _visibility.value != Visibility.Off) 200 else 1000)
            }
        }
    }

    /** With the pop-up open and nothing going on, be findable and look around. */
    private fun tapMode(on: Boolean, prewarm: Boolean) {
        val now = SystemClock.elapsedRealtime()
        val pairedOnly = _visibility.value == Visibility.Paired && !AirLinkApp.panelVisible
        // Never restart advertising mid-link: the other phone would be left dialling a dead address.
        if (armed && phase == Phase.Idle && _state.value.pairing == null &&
            (pairedOnly != armedPairedOnly || (!on && _visibility.value == Visibility.Off))
        ) {
            disarm()
        }
        if (on || prewarm) {
            if (now - lastAttempt >= 2500) {
                lastAttempt = now
                arm()
            }
            if (!searching) {
                searching = true
                client.startDiscovery(serviceId, discovery, DiscoveryOptions.Builder().setStrategy(strategy).build())
                    .addOnFailureListener { searching = false }
            }
        } else if (searching && phase != Phase.Discovering) {
            searching = false
            client.stopDiscovery()
        }
    }

    private fun inUse() =
        context.getSystemService(PowerManager::class.java).isInteractive &&
            !context.getSystemService(KeyguardManager::class.java).isKeyguardLocked

    private fun clearPairing() {
        openRequestedAt = 0
        if (_state.value.pairing != null) set { copy(pairing = null, pairingStartedAt = 0) }
    }

    /** A countdown the person can abandon just by pulling the phones apart. */
    private fun watchForTap(close: String?, open: Boolean) {
        val now = SystemClock.elapsedRealtime()
        skipTag?.let {
            if (close == it) skipSeenAt = now
            if (now - skipSeenAt > 3000) skipTag = null
        }
        if (close == null || close == skipTag) return clearPairing()
        val saved = people.paired.value.firstOrNull { it.id.startsWith(close) }
        if (!open && _visibility.value == Visibility.Paired && saved == null) return clearPairing()
        val found = _state.value.peers.firstOrNull { it.tag == close }
        if (found != null && found.version < TAP_VERSION) return clearPairing()

        val current = _state.value.pairing
        if (current?.tag != close) {
            // Start the moment the other phone is felt; its full details can arrive during the countdown.
            val shown = found ?: Peer("", saved?.name ?: "Nearby phone", close, TAP_VERSION)
            haptics.detected()
            openRequestedAt = 0
            set { copy(pairing = shown, pairingStartedAt = now) }
            return
        }
        if (!open) {
            if (openRequestedAt == 0L) {
                openRequestedAt = now
                onTapDetected()
            } else if (now - openRequestedAt > 4000) {
                // The phone didn't let the pop-up appear; the notification remains.
                skip(close)
                clearPairing()
            }
            return
        }
        if (found != null && current.id != found.id) set { copy(pairing = found) }
        val held = now - _state.value.pairingStartedAt
        if (held < TAP_MS && now - lastTick > 600) {
            lastTick = now
            haptics.tick()
        }
        // Dial while the animation plays. One side goes first; the other follows if nothing arrives.
        val wait = if (identity.id.take(8) < close) 500L else 2200L
        if (found != null && held >= wait) {
            tapConnect(found)
        } else if (held > 12_000) {
            skip(close)
            clearPairing()
        }
    }

    private fun tapConnect(peer: Peer) {
        skip(peer.tag)
        endpoint = peer.id
        tapping = true
        searching = false
        armed = false
        token = ByteArray(0)
        dialedAt = SystemClock.elapsedRealtime()
        client.stopDiscovery()
        client.stopAdvertising()
        set { copy(phase = Phase.Connecting, sending = true, peerName = peer.name, linking = true) }
        // The "t" tells the other phone this is a tap, so it plays the same animation.
        val name = "${identity.id.take(8)}~$version~t|${people.profile.value.name}"
        client.requestConnection(
            name, peer.id, lifecycle,
            ConnectionOptions.Builder().setConnectionType(connectionType).build(),
        ).addOnFailureListener {
            // If the other phone's call already came through, keep that one.
            if (phase == Phase.Connecting && token.isEmpty() && !retryTap()) {
                fail("Couldn't connect. Move apart and try again.", it)
            }
        }
    }

    /** Pulling away early abandons the link; a stuck attempt is retried. */
    private fun watchDial() {
        val tag = _state.value.pairing?.tag ?: return
        val now = SystemClock.elapsedRealtime()
        if (!proceeded && now - _state.value.pairingStartedAt < TAP_MS && ble.movedAway(tag)) {
            skip(tag)
            reset()
        } else if (!proceeded && tapping && now - dialedAt > 9000 && !retryTap()) {
            fail("Couldn't connect. Move apart and try again.")
        }
    }

    /** Quietly tries again, keeping the animation on screen. */
    private fun retryTap(): Boolean {
        val peer = _state.value.pairing ?: return false
        if (!_state.value.linking || proceeded || tapAttempts >= 2) return false
        val attempt = tapAttempts + 1
        reset()
        tapAttempts = attempt
        set { copy(pairing = peer.copy(id = ""), pairingStartedAt = SystemClock.elapsedRealtime()) }
        return true
    }

    private fun skip(tag: String) {
        skipTag = tag
        skipSeenAt = SystemClock.elapsedRealtime()
    }

    fun dismissPairing() {
        _state.value.pairing?.let { skip(it.tag) }
        if (phase == Phase.Idle) set { copy(pairing = null, pairingStartedAt = 0) } else reset()
    }

    private fun connectedByTap() {
        haptics.connected()
        set { copy(phase = Phase.Connected, sending = false, selected = emptyList(), total = 0) }
    }

    // ---- entry points from the UI ----

    fun select(uris: List<Uri>) {
        if (phase == Phase.Connected) return sendOverConnection(uris)
        if (busy) return set { copy(message = "Finish or cancel the current transfer first.") }
        reset()
        if (uris.isEmpty()) return set { copy(phase = Phase.Done, message = "No readable files were shared.") }
        if (uris.size > Protocol.MAX_FILES) {
            return set { copy(phase = Phase.Done, message = "Choose ${Protocol.MAX_FILES} files or fewer.") }
        }
        set { copy(phase = Phase.Preparing, sending = true) }
        scope.launch {
            val files = uris.distinct().map { store.describe(it) }
            set { copy(selected = files, total = files.sumOf { it.size ?: 0 }) }
            discover()
        }
    }

    /** Already connected by tap: offer the files without reconnecting. */
    private fun sendOverConnection(uris: List<Uri>) {
        if (uris.isEmpty() || uris.size > Protocol.MAX_FILES) return
        set { copy(phase = Phase.Preparing, sending = true) }
        offering = scope.launch {
            val files = uris.distinct().map { store.describe(it) }
            set { copy(selected = files, total = files.sumOf { it.size ?: 0 }) }
            offerFiles()
        }
    }

    fun prefer(deviceId: String) {
        preferred = deviceId
    }

    fun discover() {
        searching = false
        set { copy(phase = Phase.Discovering, sending = true, peers = emptyList(), message = "") }
        armed = false
        client.stopAdvertising()
        client.stopDiscovery()
        client.startDiscovery(serviceId, discovery, DiscoveryOptions.Builder().setStrategy(strategy).build())
            .addOnFailureListener { set { copy(message = "Couldn't search. Check Bluetooth, Wi-Fi and permissions.") } }
    }

    fun receive() {
        if (busy) return
        reset()
        set { copy(phase = Phase.Advertising, sending = false) }
        client.startAdvertising(advertisedName(), serviceId, lifecycle, AdvertisingOptions.Builder()
            .setStrategy(strategy).setConnectionType(connectionType).build())
            .addOnFailureListener { set { copy(message = "Check Bluetooth, Wi-Fi and permissions, then try again.") } }
    }

    fun setVisibility(value: Visibility) {
        people.visibility = value
        _visibility.value = value
        if (armed) {
            armed = false
            client.stopAdvertising()
        }
        arm()
    }

    /** Stays discoverable while idle, if the person turned that on. */
    fun arm() {
        val wanted = _visibility.value != Visibility.Off || AirLinkApp.panelVisible
        if (armed || phase != Phase.Idle || !wanted) return
        armed = true
        armedPairedOnly = _visibility.value == Visibility.Paired && !AirLinkApp.panelVisible
        client.startAdvertising(
            advertisedName(), serviceId, lifecycle,
            AdvertisingOptions.Builder().setStrategy(strategy).setConnectionType(connectionType).build(),
        ).addOnFailureListener {
            armed = false
            Log.w("AirLink", "Couldn't become discoverable", it)
        }
    }

    /** Radios went off: advertise again when they return. */
    fun disarm() {
        if (!armed) return
        armed = false
        client.stopAdvertising()
    }

    fun connect(peer: Peer) {
        if (phase != Phase.Discovering) return
        endpoint = peer.id
        set { copy(phase = Phase.Connecting, peerName = peer.name) }
        client.stopDiscovery()
        client.requestConnection(
            advertisedName(), peer.id, lifecycle,
            ConnectionOptions.Builder().setConnectionType(connectionType).build(),
        )
            .addOnFailureListener { fail("Couldn't connect. Try again.", it) }
    }

    /** First-time pairing: both people compare the code before any file information is exchanged. */
    fun confirmCode() {
        if (phase != Phase.Confirm) return
        set { copy(phase = Phase.Connecting) }
        confirmLocally()
    }

    private fun confirmLocally() {
        iConfirmed = true
        send(Msg.Confirm)
        proceedIfReady()
    }

    /** Skip the code only when BOTH devices already saved each other and the signatures check out. */
    private fun evaluateTrust() {
        val other = peer ?: return
        val knowsMe = peerKnowsMe ?: return
        if (iConfirmed || phase != Phase.Connecting) return
        if (knowsMe && people.isPaired(other.id)) confirmLocally() else set { copy(phase = Phase.Confirm) }
    }

    private fun proceedIfReady() {
        val other = peer ?: return
        if (!iConfirmed || !peerConfirmed || proceeded) return
        proceeded = true
        people.save(other)
        when {
            tapping -> { send(Msg.Tap); connectedByTap() }
            _state.value.sending -> offerFiles()
            else -> set { copy(phase = Phase.AwaitingApproval) }
        }
    }

    fun acceptOffer() {
        val request = offer ?: return
        if (phase != Phase.Offered) return
        // Each file exists twice for a moment: the Nearby payload and the published copy.
        val largest = items.values.maxOf { it.size }
        val already = offsets.values.sum()
        if (!store.hasSpaceFor(request.totalBytes - already + largest)) {
            send(Msg.Reject)
            return finish("Not enough free storage for these files.")
        }
        accepted = true
        startTransfer()
        doneBytes = already
        scope.launch {
            val info = if (turboOn && _state.value.peerVersion >= TURBO_VERSION) {
                turbo.host() ?: return@launch turboFailed(turbo.problem)
            } else {
                null
            }
            offsets.forEach { (index, offset) -> send(Msg.Resume(index, offset)) }
            if (info != null) {
                set { copy(turbo = true) }
                send(Msg.Turbo(info.network, info.passphrase, info.port, info.token))
                turboReceive(info)
            }
            send(Msg.Accept)
        }
    }

    /** [reason] is null when the other phone is the one that failed. */
    private fun turboFailed(reason: String?) {
        val tellPeer = reason != null
        turboBlocked = true
        if (tellPeer) send(Msg.TurboFailed)
        val what = if (reason != null) "Turbo: $reason." else "Turbo failed on the other phone; its screen says why."
        finish("$what Tap Resume to send the normal way.", resumable = true)
    }

    /** Copies the byte counter kept by the socket thread onto the screen. */
    private fun turboProgress() = scope.launch {
        val base = doneBytes
        turboBytes.set(0)
        while (true) {
            doneBytes = base + turboBytes.get()
            progress()
            delay(200)
        }
    }

    private fun turboReceive(info: TurboInfo) = scope.launch {
        val ticker = turboProgress()
        try {
            val socket = turbo.accept()
            val input = DataInputStream(BufferedInputStream(socket.getInputStream(), 64 * 1024))
            withContext(Dispatchers.IO) { TurboStream.authenticate(input, info.token) }
            while (true) {
                val (index, offset) = withContext(Dispatchers.IO) { TurboStream.next(input) } ?: break
                val item = items[index] ?: throw IOException("Unexpected file")
                val key = resumeKey(index)
                withContext(Dispatchers.IO) {
                    if (offset == 0L) resumeStore.partial(key).delete()
                    if (resumeStore.partial(key).length() != offset) throw IOException("Resume point differs")
                    var last = offset
                    resumeStore.append(input, key, item.size) {
                        ensureActive()
                        val now = resumeStore.partial(key).length()
                        turboBytes.addAndGet(now - last)
                        last = now
                    }
                    turboBytes.addAndGet(item.size - last)
                }
                turboArrived += index
                publishTurbo(index)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("AirLink", "Turbo receive failed", e)
            turboFailed("receiving stopped (${e.message ?: e.javaClass.simpleName})")
        } finally {
            ticker.cancel()
        }
    }

    private fun turboSend(info: TurboInfo) = scope.launch {
        set { copy(turbo = true) }
        val socket = turbo.join(info) ?: return@launch turboFailed(turbo.problem)
        startTransfer()
        doneBytes = offsets.values.sum()
        set { copy(bytes = doneBytes, resumed = doneBytes) }
        val ticker = turboProgress()
        try {
            withContext(Dispatchers.IO) {
                val out = DataOutputStream(socket.getOutputStream())
                TurboStream.open(out, info.token)
                prepared.forEachIndexed { index, file ->
                    val offset = offsets[index] ?: 0L
                    if (offset < file.size || file.size == 0L) {
                        ParcelFileDescriptor.AutoCloseInputStream(store.openForSend(file)).use { data ->
                            data.channel.position(offset)
                            TurboStream.writeFile(
                                out, index, offset, file.size, data,
                                { turboBytes.addAndGet(it.toLong()) },
                            ) { ensureActive() }
                        }
                    }
                    val sha = store.hash(file)
                    withContext(Dispatchers.Main) { send(Msg.Hash(index, sha)) }
                }
                TurboStream.finish(out)
            }
            ticker.cancel()
            doneBytes = _state.value.total
            progress(force = true)
            set { copy(phase = Phase.Verifying) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("AirLink", "Turbo send failed", e)
            turboFailed("sending stopped (${e.message ?: e.javaClass.simpleName})")
        } finally {
            ticker.cancel()
        }
    }

    private val canResume get() = _state.value.peerVersion >= RESUME_VERSION

    private fun resumeKey(index: Int): String {
        val item = items.getValue(index)
        return resumeStore.key(peer!!.id, index, item.name, item.size)
    }

    /** Receiver: works out what an earlier, interrupted attempt already delivered. */
    private fun planResume() {
        offsets.clear()
        alreadySaved.clear()
        if (!canResume) return
        for ((index, item) in items) {
            val key = resumeKey(index)
            val saved = resumeStore.done(key)
            if (saved != null && store.exists(saved.location)) {
                alreadySaved[index] = saved.sha256
                offsets[index] = item.size
            } else if (item.size >= STREAM_MIN) {
                resumeStore.offset(key, item.size).takeIf { it > 0 }?.let { offsets[index] = it }
            }
        }
    }

    /** After an interruption: the sender reconnects to the same phone, the receiver becomes visible. */
    fun resumeTransfer() {
        val last = _state.value
        if (!last.resumable) return
        if (!last.sending) return receive()
        select(last.selected.map { it.uri })
        if (last.peerId.isNotEmpty()) prefer(last.peerId)
    }

    fun rejectOffer() {
        send(Msg.Reject)
        finish("You declined the files.")
    }

    fun cancel() {
        if (phase == Phase.Connected) return reset()
        if (endpoint != null && busy) {
            outgoing.keys.forEach { client.cancelPayload(it) }
            incomingFiles.keys.forEach { client.cancelPayload(it) }
            send(Msg.Cancel)
            finish("Transfer cancelled.")
        } else {
            reset()
        }
    }

    /** Called when the app leaves the screen: never stay visible or searching in the background. */
    fun pause() {
        if (phase == Phase.Advertising) {
            if (_visibility.value != Visibility.Off) reset() else client.stopAdvertising()
        }
        if (phase == Phase.Discovering) client.stopDiscovery()
    }

    fun resume() {
        if (phase == Phase.Advertising) receive()
        if (phase == Phase.Discovering) discover()
    }

    fun reset() {
        scope.cancel()
        scope = newScope()
        client.stopDiscovery()
        client.stopAdvertising()
        client.stopAllEndpoints()
        release()
        endpoint = null
        armed = false
        searching = false
        lastAttempt = 0
        _state.value = UiState()
        // Posted, so a caller that immediately starts something else wins.
        scope.launch(Dispatchers.Main) { arm() }
    }

    private fun release() {
        descriptors.values.forEach { runCatching { it.close() } }
        descriptors.clear()
        outgoing.clear()
        inFlight.clear()
        nextIndex = 0
        fromStandby = false
        tapping = false
        tapAttempts = 0
        preferred = null
        offering = null
        // Closing unblocks the readers; what they already wrote stays for next time.
        reading.values.forEach { runCatching { it.close() } }
        reading.clear()
        turbo.close()
        turboInfo = null
        turboArrived.clear()
        offsets.clear()
        alreadySaved.clear()
        incomingFiles.values.forEach { p -> p.asFile()?.asUri()?.let(store::discard) }
        incomingFiles.clear()
        incomingIndex.clear()
        arrived.clear()
        items.clear()
        prepared = emptyList()
        offer = null
        accepted = false
        doneBytes = 0
        meter = null
        store.clearStaging()
        token = ByteArray(0)
        peer = null
        peerKnowsMe = null
        iConfirmed = false
        peerConfirmed = false
        proceeded = false
        hashes.clear()
        quality.value = 0
        starting = false
    }

    /** Ends the session but keeps the result on screen. Disconnect is delayed so the last message is delivered. */
    private fun finish(message: String, success: Boolean = false, resumable: Boolean = false) {
        if (phase == Phase.Done) return
        val id = endpoint
        scope.cancel()
        scope = newScope()
        client.stopDiscovery()
        client.stopAdvertising()
        armed = false
        searching = false
        val cutOff = resumable || (!success && (phase == Phase.Transferring || phase == Phase.Verifying))
        if (success) turboBlocked = false
        release()
        val now = SystemClock.elapsedRealtime()
        set {
            copy(
                phase = Phase.Done, message = message, success = success, resumable = cutOff,
                elapsedMs = if (startedAt > 0) now - startedAt else 0,
            )
        }
        scope.launch {
            delay(1000)
            id?.let { client.disconnectFromEndpoint(it) }
            endpoint = null
        }
    }

    private fun fail(message: String, error: Throwable? = null) {
        if (error != null) Log.w("AirLink", message, error)
        finish(message)
    }

    private fun send(msg: Msg) {
        endpoint?.let { client.sendPayload(it, Payload.fromBytes(Protocol.encode(msg))) }
    }

    private fun startTransfer() {
        val now = SystemClock.elapsedRealtime()
        meter = SpeedMeter(now)
        set { copy(phase = Phase.Transferring, startedAt = now, currentFile = "") }
    }

    // ---- Nearby callbacks ----

    private val discovery = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(id: String, info: DiscoveredEndpointInfo) {
            set {
                val advert = parseAdvert(info.endpointName)
                val (tag, theirs) = advert
                val saved = people.paired.value.firstOrNull { tag.isNotEmpty() && it.id.startsWith(tag) }
                if (advert.pairedOnly && saved == null) return@set this
                val name = if (advert.pairedOnly) saved!!.name else advert.name
                // Replace an older entry from the same device so it isn't listed twice.
                copy(peers = peers.filterNot { it.id == id || (tag.isNotEmpty() && it.tag == tag) } + Peer(id, name, tag, theirs))
            }
            val wanted = preferred?.take(8) ?: return
            if (phase != Phase.Discovering) return
            _state.value.peers.firstOrNull { it.tag == wanted }?.let {
                preferred = null
                connect(it)
            }
        }

        override fun onEndpointLost(id: String) = set { copy(peers = peers.filterNot { it.id == id }) }
    }

    private val lifecycle = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(id: String, info: ConnectionInfo) {
            val standby = armed && phase == Phase.Idle
            val expected = standby || phase == Phase.Advertising || (phase == Phase.Connecting && id == endpoint)
            if (!expected) {
                client.rejectConnection(id)
                return
            }
            val advert = parseAdvert(info.endpointName)
            endpoint = id
            fromStandby = standby && !AirLinkApp.panelVisible
            if (standby) {
                searching = false
                client.stopDiscovery()
                skip(advert.tag)
            }
            // Play the animation on the phone being dialled, even if it didn't sense the tap itself.
            val known = people.paired.value.any { advert.tag.isNotEmpty() && it.id.startsWith(advert.tag) }
            val tapped = advert.tap && (_visibility.value != Visibility.Paired || known || AirLinkApp.panelVisible)
            if (standby && tapped) {
                if (_state.value.pairing?.tag != advert.tag) haptics.detected()
                set {
                    copy(
                        pairing = Peer(id, advert.name, advert.tag, advert.version),
                        pairingStartedAt = SystemClock.elapsedRealtime(), linking = true,
                    )
                }
            }
            armed = false
            client.stopAdvertising()
            token = info.rawAuthenticationToken
            set {
                copy(
                    phase = Phase.Connecting, peerName = advert.name, peerVersion = advert.version,
                    code = info.authenticationDigits,
                )
            }
            if (standby && tapped && !AirLinkApp.panelVisible) onTapDetected()
            // Encrypted channel only. Nothing about files is sent until identity is settled.
            client.acceptConnection(id, payloads).addOnFailureListener { fail("Couldn't connect. Try again.", it) }
        }

        override fun onConnectionResult(id: String, resolution: ConnectionResolution) {
            if (id != endpoint || phase == Phase.Done) return
            if (!resolution.status.isSuccess) {
                if (!retryTap()) fail("The connection was declined or failed.")
                return
            }
            runCatching { TransferService.start(context) }
                .onFailure { Log.w("AirLink", "Foreground service not started", it) }
            // In paired-only mode, say nothing about ourselves until the caller proves who they are.
            if (!(fromStandby && _visibility.value == Visibility.Paired)) sendHello()
        }

        override fun onBandwidthChanged(id: String, info: BandwidthInfo) {
            if (id != endpoint) return
            quality.value = info.quality
            val link = when (info.quality) {
                BandwidthInfo.Quality.HIGH -> "Fast Wi-Fi link"
                BandwidthInfo.Quality.MEDIUM -> "Medium speed link"
                else -> "Slow link. Check that Wi-Fi is on for both phones."
            }
            set { copy(link = link) }
        }

        override fun onDisconnected(id: String) {
            if (id != endpoint || phase == Phase.Done) return
            if (!retryTap()) fail("The connection was lost. Only complete, checked files were saved.")
        }
    }

    private fun sendHello() {
        val me = people.profile.value
        val signature = identity.sign(handshakeData(token, _state.value.sending))
        send(Msg.Hello(me.name, identity.publicKey, signature, me.avatar ?: ByteArray(0)))
    }

    private fun offerFiles() {
        set { copy(phase = Phase.Preparing) }
        offering = scope.launch {
            try {
                prepared = _state.value.selected.map {
                    set { copy(currentFile = it.name) }
                    store.prepare(it)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                send(Msg.Cancel)
                return@launch fail("A file couldn't be read. Share it again.", e)
            }
            val total = prepared.sumOf { it.size }
            set { copy(phase = Phase.AwaitingApproval, total = total, fileCount = prepared.size) }
            send(Msg.Offer(prepared.size, total))
            prepared.forEachIndexed { i, p ->
                send(Msg.Item(i, p.source.name, p.source.mime, p.size))
            }
        }
    }

    /** Keeps the next file queued behind the current one, without waiting for the receiver to save it. */
    private fun sendQueued() {
        while (phase != Phase.Done && nextIndex < prepared.size && outgoing.size < 2) sendFile(nextIndex++)
    }

    private fun sendFile(index: Int) {
        val file = prepared[index]
        try {
            val offset = offsets[index] ?: 0L
            // The receiver has the whole file already: only its hash is needed to confirm that.
            if (offset < file.size || file.size == 0L) {
                val descriptor = store.openForSend(file)
                // Large files go as a stream, which can start partway through.
                val payload = if (canResume && file.size >= STREAM_MIN) {
                    val input = ParcelFileDescriptor.AutoCloseInputStream(descriptor)
                    input.channel.position(offset)
                    Payload.fromStream(input)
                } else {
                    Payload.fromFile(descriptor)
                }
                descriptors[payload.id] = descriptor
                outgoing[payload.id] = index
                send(Msg.Sending(index, payload.id))
                client.sendPayload(endpoint!!, payload).addOnFailureListener { fail("Couldn't send the file.", it) }
            }
            scope.launch {
                try {
                    send(Msg.Hash(index, store.hash(file)))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    send(Msg.Cancel)
                    fail("A file couldn't be read. Share it again.", e)
                }
            }
        } catch (e: Exception) {
            send(Msg.Cancel)
            fail("A file couldn't be read. Share it again.", e)
        }
    }

    private val payloads = object : PayloadCallback() {
        override fun onPayloadReceived(id: String, payload: Payload) {
            if (id != endpoint) return
            when (payload.type) {
                Payload.Type.BYTES -> payload.asBytes()?.let(Protocol::decode)?.let(::handle)
                    ?: fail("These AirLink versions can't work together. Update both phones.")
                Payload.Type.FILE, Payload.Type.STREAM -> {
                    // Files are only allowed after the person has accepted the offer.
                    if (accepted) {
                        incomingFiles[payload.id] = payload
                        readStream(payload.id)
                    } else {
                        client.cancelPayload(payload.id)
                    }
                }
                else -> client.cancelPayload(payload.id)
            }
        }

        override fun onPayloadTransferUpdate(id: String, update: PayloadTransferUpdate) {
            val pid = update.payloadId
            val mine = pid in outgoing
            if (id != endpoint || phase == Phase.Done || (!mine && pid !in incomingFiles)) return
            when (update.status) {
                PayloadTransferUpdate.Status.IN_PROGRESS -> {
                    inFlight[pid] = update.bytesTransferred
                    progress()
                }
                PayloadTransferUpdate.Status.SUCCESS -> {
                    if (mine) {
                        val index = outgoing.remove(pid)!!
                        runCatching { descriptors.remove(pid)?.close() }
                        inFlight.remove(pid)
                        doneBytes += prepared[index].size - (offsets[index] ?: 0)
                        progress(force = true)
                        sendQueued()
                        if (outgoing.isEmpty() && phase == Phase.Transferring) set { copy(phase = Phase.Verifying) }
                    } else if (incomingFiles[pid]?.type == Payload.Type.FILE && arrived.add(pid)) {
                        inFlight.remove(pid)
                        doneBytes += update.totalBytes.coerceAtLeast(0)
                        progress(force = true)
                        verify(pid)
                    }
                }
                else -> fail("The file transfer was interrupted.")
            }
        }
    }

    /** One overall figure for the whole batch, refreshed a few times a second to keep the screen smooth. */
    private fun progress(force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastProgress < 200) return
        lastProgress = now
        val bytes = (doneBytes + inFlight.values.sum()).coerceAtMost(_state.value.total)
        // Speed counts only what travelled this time, never bytes kept from before.
        val resumed = offsets.values.sum()
        val speed = meter?.sample((bytes - resumed).coerceAtLeast(0), _state.value.total - resumed, now)
        set { copy(bytes = bytes, speed = speed) }
    }

    private fun handle(msg: Msg) {
        val sending = _state.value.sending
        when {
            msg is Msg.Unknown -> Unit
            msg is Msg.Cancel -> finish("The other device cancelled.")
            msg is Msg.Hello && peer == null -> {
                if (!verifySignature(msg.publicKey, handshakeData(token, !sending), msg.signature)) {
                    return fail("Couldn't verify the other device.")
                }
                val other = Person(deviceId(msg.publicKey), msg.name, msg.avatar.takeIf { it.isNotEmpty() })
                if (fromStandby && _visibility.value == Visibility.Paired) {
                    if (!people.isPaired(other.id)) return reset()
                    sendHello()
                }
                peer = other
                set { copy(peerName = other.name, peerAvatar = other.avatar, peerId = other.id) }
                if (fromStandby && !_state.value.linking) onIncoming()
                if (!_state.value.sending && _state.value.pairing == null) haptics.detected()
                send(Msg.Trust(people.isPaired(other.id)))
                evaluateTrust()
            }
            msg is Msg.Trust -> { peerKnowsMe = msg.known; evaluateTrust() }
            msg is Msg.Confirm -> { peerConfirmed = true; proceedIfReady() }
            msg is Msg.Tap && !sending && proceeded && phase == Phase.AwaitingApproval -> connectedByTap()
            !sending && msg is Msg.Offer && offer == null &&
                (phase == Phase.AwaitingApproval || phase == Phase.Connected) -> {
                offer = msg
                set { copy(phase = Phase.AwaitingApproval) }
            }
            // Both chose files at once: the phone that dialled goes first.
            sending && msg is Msg.Offer && offer == null && !tapping && proceeded && !starting &&
                (phase == Phase.Preparing || phase == Phase.AwaitingApproval) -> {
                offering?.cancel()
                prepared = emptyList()
                offer = msg
                set { copy(phase = Phase.AwaitingApproval, sending = false, selected = emptyList()) }
            }
            !sending && msg is Msg.Item && phase == Phase.AwaitingApproval -> addItem(msg)
            !sending && msg is Msg.Sending && accepted && msg.index in items -> {
                incomingIndex[msg.payloadId] = msg.index
                readStream(msg.payloadId)
                verify(msg.payloadId)
            }
            sending && msg is Msg.Accept && phase == Phase.AwaitingApproval && prepared.isNotEmpty() && !starting -> {
                starting = true
                scope.launch {
                    // Give the Wi-Fi upgrade a moment so the first file doesn't crawl over Bluetooth.
                    if (turboInfo == null) {
                        withTimeoutOrNull(12_000) { quality.first { it == BandwidthInfo.Quality.HIGH } }
                    }
                    val info = turboInfo
                    if (info != null) {
                        turboSend(info)
                    } else {
                        startTransfer()
                        doneBytes = offsets.values.sum()
                        set { copy(bytes = doneBytes, resumed = doneBytes) }
                        sendQueued()
                    }
                }
            }
            sending && msg is Msg.Resume && !starting && msg.index in prepared.indices &&
                msg.offset <= prepared[msg.index].size -> offsets[msg.index] = msg.offset
            sending && msg is Msg.Turbo && !starting && _state.value.peerVersion >= TURBO_VERSION ->
                turboInfo = TurboInfo(msg.network, msg.passphrase, msg.port, msg.token)
            msg is Msg.TurboFailed && proceeded -> turboFailed(null)
            !sending && msg is Msg.Hash && accepted && msg.index in alreadySaved -> confirmSaved(msg.index, msg.sha256)
            !sending && msg is Msg.Hash && accepted && msg.index in items -> {
                hashes[msg.index] = msg.sha256
                incomingIndex.filterValues { it == msg.index }.keys.toList().forEach(::verify)
                publishTurbo(msg.index)
            }
            sending && msg is Msg.Reject -> finish("The receiver declined, or doesn't have enough space.")
            sending && msg is Msg.Result && starting && msg.index in prepared.indices -> {
                if (!msg.ok) return fail("Verification failed on the receiver. That file was not saved.")
                set { copy(verified = verified + 1) }
                if (_state.value.verified == prepared.size) {
                    finish("Sent ${prepared.size} file(s)", success = true)
                }
            }
        }
    }

    private fun addItem(item: Msg.Item) {
        val request = offer ?: return
        if (item.index >= request.count) return
        items[item.index] = item
        if (items.size < request.count) return
        if (items.values.sumOf { it.size } != request.totalBytes) return fail("The file list was inconsistent.")
        planResume()
        set {
            copy(
                phase = Phase.Offered, incoming = items.toSortedMap().values.toList(),
                total = request.totalBytes, fileCount = request.count, resumed = offsets.values.sum(),
            )
        }
    }

    private fun confirmSaved(index: Int, sha256: String) {
        val ok = alreadySaved.remove(index) == sha256
        send(Msg.Result(index, ok))
        if (!ok) {
            resumeStore.forget(resumeKey(index))
            return fail("A file changed since last time. Send it again.")
        }
        fileSaved()
    }

    private fun fileSaved() {
        set { copy(verified = verified + 1) }
        if (_state.value.verified < items.size) return
        items.keys.forEach { resumeStore.forget(resumeKey(it)) }
        finish("Saved ${items.size} file(s) to Downloads/AirLink", success = true)
    }

    /** Writes an incoming stream into its partial file, once both the stream and its index are known. */
    private fun readStream(pid: Long) {
        val index = incomingIndex[pid] ?: return
        val payload = incomingFiles[pid]?.takeIf { it.type == Payload.Type.STREAM } ?: return
        if (pid in reading) return
        val input = payload.asStream()?.asInputStream() ?: return fail("The received file was missing.")
        reading[pid] = input
        val size = items.getValue(index).size
        val key = resumeKey(index)
        scope.launch {
            try {
                withContext(Dispatchers.IO) { resumeStore.append(input, key, size) { ensureActive() } }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@launch fail("The file transfer was interrupted.", e)
            }
            runCatching { input.close() }
            inFlight.remove(pid)
            doneBytes += size - (offsets[index] ?: 0)
            progress(force = true)
            arrived += pid
            verify(pid)
        }
    }

    /** Runs once both the payload and its Sending message are in, whichever comes first. */
    private fun verify(pid: Long) {
        val index = incomingIndex[pid] ?: return
        if (pid !in arrived) return
        val sha = hashes[index] ?: return
        val payload = incomingFiles.remove(pid) ?: return
        val key = resumeKey(index)
        val partial = if (payload.type == Payload.Type.STREAM) resumeStore.partial(key) else null
        val uri = partial?.let(Uri::fromFile) ?: payload.asFile()?.asUri()
            ?: return fail("The received file was missing.")
        incomingIndex.remove(pid)
        arrived.remove(pid)
        reading.remove(pid)
        publish(index, uri, partial, sha, key)
    }

    private fun publishTurbo(index: Int) {
        if (index !in turboArrived) return
        val sha = hashes[index] ?: return
        turboArrived -= index
        val key = resumeKey(index)
        val partial = resumeStore.partial(key)
        publish(index, Uri.fromFile(partial), partial, sha, key)
    }

    private fun publish(index: Int, uri: Uri, partial: File?, sha: String, key: String) {
        val item = items.getValue(index)
        if (doneBytes >= _state.value.total) set { copy(phase = Phase.Verifying) }
        scope.launch {
            val saved = try {
                saving.withLock { store.verifyAndPublish(uri, item, sha) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("AirLink", "Save failed", e)
                null
            }
            partial?.delete()
            send(Msg.Result(index, saved != null))
            if (saved == null) return@launch fail("A file failed verification or couldn't be saved. It was discarded.")
            if (canResume) resumeStore.markDone(key, sha, saved.toString())
            fileSaved()
        }
    }
}
