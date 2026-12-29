package com.airlink.transfer

import android.app.KeyguardManager
import android.content.Context
import android.text.format.Formatter
import android.os.PowerManager
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import com.airlink.AirLinkApp
import com.airlink.proximity.BleProximity
import com.airlink.proximity.Haptics
import com.airlink.proximity.Sounds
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
import com.airlink.people.Pending
import com.airlink.people.PendingStore
import com.airlink.people.People
import com.airlink.people.Person
import com.airlink.people.Visibility
import com.airlink.files.FileStore
import com.airlink.group.GroupHost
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
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import com.airlink.core.Diag
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class Phase { Group, Idle, Preparing, Discovering, Advertising, Connecting, Confirm, AwaitingApproval, Connected, Offered, Transferring, Verifying, Done }

/** The one-off animations. Both phones start each one from the same message. */
enum class FxKind(val millis: Long) { Link(1700), Launch(1100), Arrive(1400), Accept(1400), Decline(1200) }

class Fx(val kind: FxKind, val id: Long, val at: Long)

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
    /** Reconnecting by itself to use Wi-Fi or Turbo. */
    val refreshing: Boolean = false,
    /** A guest in someone's group: only the host sends. */
    val inGroup: Boolean = false,
    /** Linked underneath; waiting for both screens before the countdown. */
    val syncing: Boolean = false,
    val fx: Fx? = null,
    /** The sling is drawing back; [charge] runs from 0 to 1 as files are made ready. */
    val launching: Boolean = false,
    val charge: Float = 0f,
    /** The other side has accepted, so cancelling now needs the long press. */
    val committed: Boolean = false,
    /** What just happened, shown on the linked screen. */
    val notice: String = "",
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
        const val TAP_VERSION = 25
        /** The sling is shown at least this long, so it can be seen. */
        const val CHARGE_MS = 1700L
        /** First version that can move a linked pair into a group. */
        /** After unlinking or cancelling, phones still together wait this long before relinking. */
        const val RELINK_PAUSE_MS = 2500L
        /** First version that can continue an interrupted transfer. */
        const val RESUME_VERSION = 13
        /** First version with Turbo. */
        const val TURBO_VERSION = 14
        /** First version that can refresh a link and discard saved progress. */
        const val REFRESH_VERSION = 16
        /** A silent attempt that hasn't got anywhere by now is started over. */
        const val LINK_TIMEOUT_MS = 15_000L
        /** Smaller files are simply sent again. */
        const val STREAM_MIN = 20L * 1024 * 1024
    }

    private val client = Nearby.getConnectionsClient(context)
    private val store = FileStore(context)
    /** One-to-many, so any phone can host a group without a setting. */
    private val strategy = Strategy.P2P_STAR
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
    private var skipUntil = 0L
    private var aborting = false
    private var becomingHost = false
    private var preparingLink = false
    private var burstStarted = false
    private var animated = false
    private var fxId = 0L
    private val sounds = Sounds(context)
    private var offering: Job? = null
    private var approachTag: String? = null
    private var approachAt = 0L
    private var jitter = 0L
    private var linkTag = ""
    private var linkStartedAt = 0L
    private var peerReady = false
    private var sentReady = false
    private var connectedAt = 0L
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

    /** Turbo is switched off while linking and sending are being made dependable. */
    private val turboOn get() = false

    /** Turbo needs the Wi-Fi radio to itself, so Nearby must leave it alone. */
    private val connectionType
        get() = if (turboOn) ConnectionType.NON_DISRUPTIVE else ConnectionType.DISRUPTIVE

    /** Hosting a group. Guests use the ordinary one-to-one flow from their side. */
    val group by lazy { GroupHost(client, store, identity, people, version, serviceId, ::play) }

    private val _crowd = MutableStateFlow(false)
    /** Two or more other phones are around, so a group send makes sense. */
    val crowd = _crowd.asStateFlow()

    /** Whoever taps this hosts. A phone already linked is told to come along. */
    fun startGroup() {
        if (_state.value.inGroup || phase == Phase.Group) return
        if (phase != Phase.Connected) return enterGroup()
        becomingHost = true
        send(Msg.Regroup)
        set { copy(refreshing = true) }
        scope.launch {
            delay(600) // let the message reach the other phone
            enterGroup()
        }
    }

    private fun enterGroup() {
        reset()
        set { copy(phase = Phase.Group) }
        group.start()
    }

    fun stopGroup() {
        if (phase != Phase.Group) return
        group.goodbye()
        scope.launch {
            delay(300)
            reset()
        }
    }

    private val _turbo = MutableStateFlow(people.turbo)
    val turboChoice = _turbo.asStateFlow()

    /** Chosen on the linked screen. Both phones reconnect so the radios are set up for it. */
    fun toggleTurbo() {
        if (phase != Phase.Connected || _state.value.peerVersion < REFRESH_VERSION) return
        val on = !_turbo.value
        send(Msg.SetTurbo(on))
        applyTurbo(on)
        refreshBoth()
    }

    private fun applyTurbo(on: Boolean) {
        people.turbo = on
        _turbo.value = on
        turboBlocked = false
    }

    private val pendingStore = PendingStore(context)
    val pending = pendingStore.value
    private var refreshTag: String? = null
    private var finishedAt = 0L

    /** Wi-Fi came on after linking: reconnect behind the scenes. */
    fun refreshLink() {
        if (phase != Phase.Connected || _state.value.peerVersion < REFRESH_VERSION) return
        if (_state.value.link.startsWith("Fast")) return
        // A group guest just leaves and comes back; the host keeps running.
        if (_state.value.inGroup) return refreshBoth(dial = true)
        send(Msg.Refresh)
        refreshBoth()
    }

    private fun refreshBoth(dial: Boolean? = null) {
        val last = _state.value
        val tag = peer?.id?.take(8) ?: return
        // Replaces anything already pending, including this phone's own plan to host.
        scope.cancel()
        scope = newScope()
        set { copy(refreshing = true) }
        scope.launch {
            delay(600) // let the message reach the other phone
            reset()
            skip(tag)
            set {
                copy(refreshing = true, peerName = last.peerName, peerAvatar = last.peerAvatar, peerId = last.peerId)
            }
            // One side calls, chosen the same way on both.
            if (dial ?: (identity.id.take(8) < tag)) refreshTag = tag
            scope.launch {
                delay(15_000)
                if (_state.value.refreshing) finish("Couldn't refresh the link. Touch the phones together again.")
            }
        }
    }

    /** Returns false when Android no longer lets us read the files, so they must be picked again. */
    fun resumePending(): Boolean {
        val saved = pending.value ?: return false
        val readable = saved.files.all { file ->
            runCatching { context.contentResolver.openFileDescriptor(file.uri, "r")!!.close() }.isSuccess
        }
        if (readable) select(saved.files.map { it.uri }, sendNow = true)
        return readable
    }

    fun startNew() {
        val saved = pending.value ?: return
        if (phase == Phase.Connected && _state.value.peerId == saved.peerId) send(Msg.Discard)
        pendingStore.clear()
    }

    private fun rememberSend() {
        val other = peer ?: return
        pendingStore.save(
            Pending(
                other.id, other.name,
                prepared.map { Pending.File(it.source.uri, it.source.name, it.size) },
                System.currentTimeMillis(),
            ),
        )
    }

    private fun describe(state: UiState): String {
        var note = listOf(state.message, state.notice).filter { it.isNotEmpty() }.joinToString(" | ")
        if (state.peerName.isNotEmpty()) note = note.replace(state.peerName, "(peer)")
        val flags = listOfNotNull(
            "linking".takeIf { state.linking }, "refreshing".takeIf { state.refreshing },
            "inGroup".takeIf { state.inGroup }, "animating".takeIf { state.pairing != null },
            state.link.takeIf { it.isNotEmpty() },
        ).joinToString()
        return "state ${state.phase} [$flags] $note"
    }

    init {
        CoroutineScope(Dispatchers.Main).launch {
            _state.map(::describe).distinctUntilChanged().collect(Diag::log)
        }
        CoroutineScope(Dispatchers.IO).launch { resumeStore.prune(PendingStore.KEEP_MS) }
        // Keeps advertising, discovery and the beacon matched to what the app is doing.
        CoroutineScope(Dispatchers.Main).launch {
            while (true) {
                val open = AirLinkApp.panelVisible
                if (ble.bluetoothOn) {
                    // Start searching as soon as a phone is around, so it's already known by the time they touch.
                    val prewarm = !open && (phase == Phase.Idle || phase == Phase.Done) && _visibility.value != Visibility.Off &&
                        inUse()
                    val now = SystemClock.elapsedRealtime()
                    // A finished or dropped session must not stop the phones being touched again.
                    val free = phase == Phase.Idle || (phase == Phase.Done && now - finishedAt > 1500)
                    tapMode(open && free, prewarm)
                    // Kept steady: the other phone needs the beacon throughout, and Android
                    // silently throttles apps that keep restarting a scan.
                    val guest = _state.value.inGroup && phase == Phase.Connected
                    val live = open || guest || _state.value.linking ||
                        (_visibility.value != Visibility.Off && inUse())
                    // A guest beacons the host's tag: a friend who touches it joins the host.
                    val tag = peer?.id?.take(8)?.takeIf { guest } ?: identity.id.take(8)
                    ble.advertise(live || armed || phase == Phase.Advertising, tag)
                    if (live && now - scanStartedAt > 10 * 60_000L) {
                        ble.scan(false)
                        scanStartedAt = now
                    }
                    ble.scan(live)
                    val close = if (live) ble.closest() else null
                    _nearest.value = close
                    val linked = peer?.id?.take(8)?.takeIf { phase == Phase.Connected }
                    _crowd.value = live && (ble.tags() + setOfNotNull(linked) - identity.id.take(8)).size >= 2
                    if (free && live) watchForTap(close, open)
                    watchSilentLink()
                    refreshTag?.let { tag ->
                        val found = _state.value.peers.firstOrNull { it.tag == tag }
                        if (found != null && phase == Phase.Idle) {
                            refreshTag = null
                            tapConnect(found)
                        }
                    }
                } else {
                    ble.reset()
                    searching = false
                    _nearest.value = null
                }
                delay(if (open || _visibility.value != Visibility.Off) 100 else 1000)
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
                    .addOnFailureListener {
                        searching = false
                        Diag.error("search failed to start", it)
                    }
            }
        } else if (searching && phase != Phase.Discovering) {
            searching = false
            client.stopDiscovery()
        }
    }

    private fun inUse() =
        context.getSystemService(PowerManager::class.java).isInteractive &&
            !context.getSystemService(KeyguardManager::class.java).isKeyguardLocked

    /** Phones close together: connect without showing anything yet. */
    private fun watchForTap(close: String?, open: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (now >= skipUntil) skipTag = null
        if (close == null || close == skipTag) {
            approachTag = null
            return
        }
        if (!open && _visibility.value == Visibility.Paired && people.paired.value.none { it.id.startsWith(close) }) {
            return
        }
        if (approachTag != close) {
            approachTag = close
            Diag.log("close to $close")
            approachAt = now
            jitter = (0L..150L).random() // so two failed attempts don't collide again
        }
        val found = _state.value.peers.firstOrNull { it.tag == close } ?: return
        if (found.version < TAP_VERSION) return
        // One side calls first; the other only if nothing arrives.
        val wait = if (identity.id.take(8) < close) 0L else 600L
        if (now - approachAt >= wait + jitter) tapConnect(found)
    }

    private fun tapConnect(peer: Peer) {
        Diag.log("dialling ${peer.tag} v${peer.version}")
        if (phase == Phase.Done) newSession()
        skip(peer.tag)
        approachTag = null
        linkTag = peer.tag
        linkStartedAt = SystemClock.elapsedRealtime()
        endpoint = peer.id
        tapping = true
        searching = false
        armed = false
        token = ByteArray(0)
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
            if (phase == Phase.Connecting && token.isEmpty()) {
                Diag.error("dial failed", it)
                linkFailed()
            }
        }
    }

    /** The phone we were linked to is hosting: drop the pair link and join it, with no new touch. */
    private fun joinHost() {
        val tag = peer?.id?.take(8) ?: return
        // Both noticed a third phone at once: the lower ID keeps hosting.
        if (becomingHost && identity.id.take(8) < tag) return
        refreshBoth(dial = true)
    }

    /** While connecting out of sight: start over if it stalls. */
    private fun watchSilentLink() {
        val current = _state.value
        if (aborting || !current.linking || current.refreshing || current.pairing != null) return
        if (phase != Phase.Connecting) return
        if (SystemClock.elapsedRealtime() - linkStartedAt > LINK_TIMEOUT_MS) {
            Diag.log("link timed out")
            linkFailed()
        }
    }

    /** A silent retry: no error screen, and touching phones try again at once. */
    private fun linkFailed() {
        reset()
        skipTag = null
        approachTag = null // pick a new random delay, so two calls don't collide again
    }

    /** Ends linking on this phone, and on the other when [tell] is set. */
    private fun abortLink(tell: Boolean, again: Boolean) {
        if (aborting) return
        aborting = true
        val tag = linkTag
        if (tell) send(Msg.Abort(again))
        scope.cancel()
        scope = newScope()
        set { copy(pairing = null, pairingStartedAt = 0, syncing = false) }
        scope.launch {
            delay(250) // let the message leave before hanging up
            reset()
            if (again) skipTag = null else skip(tag)
        }
    }

    /** Identities are exchanged. Get both screens up, then play the link animation together. */
    private fun prepareLink() {
        if (preparingLink) return
        preparingLink = true
        linkStartedAt = SystemClock.elapsedRealtime()
        set { copy(syncing = true) }
        if (!AirLinkApp.panelVisible) onTapDetected()
        scope.launch {
            // A phone that can't show the pop-up still links; it just misses the animation.
            withTimeoutOrNull(3000) { while (!AirLinkApp.panelVisible) delay(30) }
            sentReady = true
            send(Msg.Ready)
            startIfBothReady()
        }
    }

    /** One phone, chosen the same way on both, gives the signal. */
    private fun leads() = identity.id < (peer?.id ?: "")

    private fun startIfBothReady() {
        if (aborting || burstStarted || !leads() || !sentReady || !peerReady) return
        send(Msg.Go)
        scope.launch {
            delay(60) // roughly the time the signal takes to arrive
            burst()
        }
    }

    private fun burst() {
        val other = peer ?: return
        if (aborting || burstStarted) return
        burstStarted = true
        set {
            copy(
                syncing = false, pairingStartedAt = SystemClock.elapsedRealtime(),
                pairing = Peer(endpoint.orEmpty(), other.name, other.id.take(8), peerVersion),
            )
        }
        play(FxKind.Link)
        scope.launch {
            delay(FxKind.Link.millis)
            animated = true
            set { copy(pairing = null) }
            evaluateTrust() // a new pairing now shows the code
        }
    }

    private fun play(kind: FxKind) {
        when (kind) {
            FxKind.Launch -> { haptics.release(); sounds.launch() }
            FxKind.Arrive -> { haptics.arrive(); sounds.land() }
            FxKind.Decline -> haptics.decline()
            else -> { haptics.link(); sounds.land() }
        }
        set { copy(fx = Fx(kind, ++fxId, SystemClock.elapsedRealtime())) }
    }

    private fun skip(tag: String) {
        skipTag = tag
        skipUntil = SystemClock.elapsedRealtime() + RELINK_PAUSE_MS
    }

    /** "Not now": stops on both phones. */
    fun dismissPairing() {
        if (_state.value.linking) abortLink(tell = true, again = false) else reset()
    }

    /** True while a link is being made out of sight, which any deliberate action may replace. */
    private val silent
        get() = _state.value.linking && _state.value.pairing == null &&
            (phase == Phase.Connecting || phase == Phase.AwaitingApproval)

    private fun connectedByTap() {
        if (!burstStarted) haptics.connected()
        connectedAt = SystemClock.elapsedRealtime()
        refreshTag = null
        // Linking is over: later screens must never fall back to the linking animation.
        set {
            copy(
                phase = Phase.Connected, sending = false, selected = emptyList(), total = 0,
                pairing = null, pairingStartedAt = 0, linking = false, refreshing = false, syncing = false,
            )
        }
    }

    // ---- entry points from the UI ----

    fun select(uris: List<Uri>, sendNow: Boolean = false) {
        if (phase == Phase.Group) return group.choose(uris)
        if (silent) reset()
        if (_state.value.inGroup && phase == Phase.Connected) {
            return set { copy(notice = "Only ${_state.value.peerName} can send in this group.") }
        }
        if (phase == Phase.Connected) return draft(uris, sendNow)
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

    /** Linked: show what was picked and wait for Send. */
    private fun draft(uris: List<Uri>, sendNow: Boolean) {
        if (uris.isEmpty()) return
        if (uris.size > Protocol.MAX_FILES) {
            return set { copy(notice = "Choose ${Protocol.MAX_FILES} files or fewer.") }
        }
        scope.launch {
            val files = uris.distinct().map { store.describe(it) }
            if (phase != Phase.Connected) return@launch
            set { copy(selected = files, total = files.sumOf { it.size ?: 0 }, notice = "") }
            if (sendNow) sendDraft()
        }
    }

    fun sendDraft() {
        if (phase != Phase.Connected || _state.value.selected.isEmpty()) return
        set { copy(sending = true) }
        offerFiles()
    }

    fun clearDraft() = set { copy(selected = emptyList(), total = 0) }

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
        if (silent) reset()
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
        val free = phase == Phase.Idle || (phase == Phase.Done && SystemClock.elapsedRealtime() - finishedAt > 1500)
        if (armed || !free || !wanted) return
        armed = true
        armedPairedOnly = _visibility.value == Visibility.Paired && !AirLinkApp.panelVisible
        client.startAdvertising(
            advertisedName(), serviceId, lifecycle,
            AdvertisingOptions.Builder().setStrategy(strategy).setConnectionType(connectionType).build(),
        ).addOnFailureListener {
            armed = false
            Diag.error("couldn't become discoverable", it)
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
        linkStartedAt = SystemClock.elapsedRealtime()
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
        if (_state.value.linking && !_state.value.refreshing && !animated) return prepareLink()
        if (knowsMe && people.isPaired(other.id)) {
            confirmLocally()
        } else {
            // Comparing codes takes as long as the people need.
            set { copy(phase = Phase.Confirm, refreshing = false) }
            // A first-time pairing needs the code on screen.
            if (_state.value.linking && !AirLinkApp.panelVisible) onTapDetected()
        }
    }

    private fun proceedIfReady() {
        val other = peer ?: return
        if (!iConfirmed || !peerConfirmed || proceeded) return
        proceeded = true
        people.save(other)
        when {
            _state.value.linking || _state.value.refreshing -> connectedByTap()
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
            return backToLinked("Not enough free storage for these files.")
        }
        accepted = true
        startTransfer()
        doneBytes = already
        haptics.draw()
        set { copy(launching = true, committed = true, charge = 1f) }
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
            delay(45_000)
            releaseHeld() // never stay held if the sender's signal is missed
        }
    }

    /** Receiver: the first data is on its way, so the held light lands. */
    private fun releaseHeld() {
        if (!_state.value.launching || _state.value.sending) return
        startTransfer()
        set { copy(launching = false, bytes = doneBytes) }
        play(FxKind.Arrive)
    }

    /** [reason] is null when the other phone is the one that failed. */
    private fun turboFailed(reason: String?) {
        val tellPeer = reason != null
        applyTurbo(false)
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
        // Which of the identically named and sized files this is, so picking order doesn't matter.
        val twin = items.count { (i, other) -> i < index && other.name == item.name && other.size == item.size }
        return resumeStore.key(peer!!.id, twin, item.name, item.size)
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
        if (phase != Phase.Offered) return
        send(Msg.Reject)
        backToLinked("You declined the files.")
        play(FxKind.Decline)
    }

    fun cancel() {
        if (phase == Phase.Connected) {
            // Say so first, or the other phone would treat it as a drop and relink.
            send(Msg.Cancel)
            scope.launch {
                delay(300)
                reset()
                skipUntil = SystemClock.elapsedRealtime() + RELINK_PAUSE_MS
            }
            return
        }
        if (phase == Phase.Offered) return rejectOffer()
        // Before the other person has said yes, cancelling keeps the link.
        if (proceeded && _state.value.sending && !starting &&
            (phase == Phase.Preparing || phase == Phase.AwaitingApproval)
        ) {
            if (phase == Phase.AwaitingApproval) send(Msg.Cancel)
            backToLinked("Send cancelled.")
            play(FxKind.Decline)
            return
        }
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

    /** Clears a finished session without touching the radios or a call that is arriving. */
    private fun newSession() {
        scope.cancel()
        scope = newScope()
        release()
        endpoint = null
        _state.value = UiState(peers = _state.value.peers)
    }

    fun reset() {
        if (phase == Phase.Group) group.clear()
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

    /** Forgets one transfer; the connection stays. */
    private fun clearTransfer() {
        haptics.stop()
        descriptors.values.forEach { runCatching { it.close() } }
        descriptors.clear()
        outgoing.clear()
        inFlight.clear()
        nextIndex = 0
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
        hashes.clear()
        starting = false
    }

    private fun release() {
        clearTransfer()
        fromStandby = false
        tapping = false
        peerReady = false
        sentReady = false
        aborting = false
        becomingHost = false
        preparingLink = false
        burstStarted = false
        animated = false
        preferred = null
        refreshTag = null
        token = ByteArray(0)
        peer = null
        peerKnowsMe = null
        iConfirmed = false
        peerConfirmed = false
        proceeded = false
        quality.value = 0
    }

    /** After a send, a decline or a cancel, both phones stay linked. */
    private fun backToLinked(notice: String) {
        val last = _state.value
        scope.cancel()
        scope = newScope()
        clearTransfer()
        connectedAt = 0
        _state.value = UiState(
            phase = Phase.Connected, peerName = last.peerName, peerAvatar = last.peerAvatar,
            peerId = last.peerId, peerVersion = last.peerVersion, link = last.link, notice = notice,
            inGroup = last.inGroup,
        )
    }

    private fun summary(what: String): String {
        val last = _state.value
        val seconds = (SystemClock.elapsedRealtime() - last.startedAt) / 1000
        val speed = last.speed?.average?.takeIf { it > 0 }
            ?.let { " · ${Formatter.formatFileSize(context, it.toLong())}/s" }.orEmpty()
        return "$what · %d:%02d".format(seconds / 60, seconds % 60) + speed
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
        finishedAt = SystemClock.elapsedRealtime()
        skipUntil = finishedAt + RELINK_PAUSE_MS
        val cutOff = resumable || (!success && (phase == Phase.Transferring || phase == Phase.Verifying))
        if (success) turboBlocked = false
        release()
        val now = SystemClock.elapsedRealtime()
        set {
            copy(
                phase = Phase.Done, message = message, success = success, resumable = cutOff,
                launching = false, committed = false,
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
        if (error != null) Diag.error(message, error)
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
                if (peers.none { it.id == id }) Diag.log("found $tag v$theirs")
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
            val standby = armed && (phase == Phase.Idle || phase == Phase.Done)
            val expected = standby || phase == Phase.Advertising || (phase == Phase.Connecting && id == endpoint)
            Diag.log("call from ${parseAdvert(info.endpointName).tag}, accepted=$expected, incoming=${info.isIncomingConnection}")
            if (!expected) {
                client.rejectConnection(id)
                return
            }
            val advert = parseAdvert(info.endpointName)
            if (standby && phase == Phase.Done) newSession()
            endpoint = id
            fromStandby = standby && !AirLinkApp.panelVisible
            if (standby) {
                searching = false
                client.stopDiscovery()
                skip(advert.tag)
            }
            // A call started by touching: link quietly; the animation waits until both are ready.
            val known = people.paired.value.any { advert.tag.isNotEmpty() && it.id.startsWith(advert.tag) }
            val tapped = advert.tap && (_visibility.value != Visibility.Paired || known || AirLinkApp.panelVisible)
            if (standby && tapped && !_state.value.refreshing) {
                linkTag = advert.tag
                linkStartedAt = SystemClock.elapsedRealtime()
                approachTag = null
                set { copy(linking = true) }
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
            // Encrypted channel only. Nothing about files is sent until identity is settled.
            client.acceptConnection(id, payloads).addOnFailureListener { fail("Couldn't connect. Try again.", it) }
        }

        override fun onConnectionResult(id: String, resolution: ConnectionResolution) {
            if (id != endpoint || phase == Phase.Done) return
            Diag.log("connect result ${resolution.status.statusCode} ${resolution.status.statusMessage.orEmpty()}")
            if (!resolution.status.isSuccess) {
                if (_state.value.linking) return linkFailed()
                return fail("The connection was declined or failed.")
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
            Diag.log("disconnected in $phase")
            // During a refresh the other phone may hang up first; that is expected.
            if (_state.value.refreshing && phase == Phase.Connected) return
            if (aborting) return
            // A drop while still linking is retried without bothering anyone.
            if (_state.value.linking && phase != Phase.Connected) return linkFailed()
            val wasLinked = phase == Phase.Connected
            fail(
                if (wasLinked) "The link dropped. Touch the phones together to link again."
                else "The connection was lost. Touch the phones together to link again, then resume.",
            )
            skipTag = null // touching phones relink straight away
        }
    }

    private fun sendHello() {
        val me = people.profile.value
        val signature = identity.sign(handshakeData(token, _state.value.sending))
        send(Msg.Hello(me.name, identity.publicKey, signature, me.avatar ?: ByteArray(0)))
    }

    private fun offerFiles() {
        set { copy(phase = Phase.Preparing, launching = true, charge = 0f, notice = "") }
        haptics.draw()
        offering = scope.launch {
            val begun = SystemClock.elapsedRealtime()
            try {
                val files = _state.value.selected
                prepared = files.mapIndexed { i, it ->
                    set { copy(currentFile = it.name) }
                    store.prepare(it).also { set { copy(charge = (i + 1f) / files.size) } }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                send(Msg.Cancel)
                return@launch fail("A file couldn't be read. Share it again.", e)
            }
            val total = prepared.sumOf { it.size }
            delay((CHARGE_MS - (SystemClock.elapsedRealtime() - begun)).coerceAtLeast(0))
            play(FxKind.Launch)
            // The other phone is told only once the light has left this one.
            delay(FxKind.Launch.millis)
            set { copy(phase = Phase.AwaitingApproval, launching = false, total = total, fileCount = prepared.size) }
            // Sending something different to the same phone is a new session.
            val old = pending.value
            if (old != null && old.peerId == peer?.id && !old.matches(prepared.map { it.source.name to it.size })) {
                send(Msg.Discard)
                pendingStore.clear()
            }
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
        if (accepted && (msg is Msg.Sending || msg is Msg.Hash)) releaseHeld()
        when {
            msg is Msg.Unknown -> Unit
            msg is Msg.Cancel && proceeded && !accepted && !starting &&
                (phase == Phase.Offered || phase == Phase.AwaitingApproval) -> {
                backToLinked("${_state.value.peerName} cancelled.")
                play(FxKind.Decline)
            }
            msg is Msg.Cancel -> finish(if (_state.value.inGroup) "The group ended." else "The other device cancelled.")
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
                if (!_state.value.sending && !_state.value.linking) haptics.detected()
                send(Msg.Trust(people.isPaired(other.id)))
                evaluateTrust()
            }
            msg is Msg.Trust -> { peerKnowsMe = msg.known; evaluateTrust() }
            msg is Msg.Confirm -> { peerConfirmed = true; proceedIfReady() }
            msg is Msg.Ready && _state.value.linking -> {
                peerReady = true
                startIfBothReady()
            }
            msg is Msg.Go && _state.value.linking && !leads() -> burst()
            // Also honoured just after finishing, in case the two crossed.
            msg is Msg.Abort && (_state.value.linking ||
                (phase == Phase.Connected && SystemClock.elapsedRealtime() - connectedAt < 1500)) ->
                abortLink(tell = false, again = msg.again)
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
                set { copy(phase = Phase.AwaitingApproval, launching = false, sending = false, selected = emptyList()) }
            }
            !sending && msg is Msg.Item && phase == Phase.AwaitingApproval -> addItem(msg)
            !sending && msg is Msg.Sending && accepted && msg.index in items -> {
                incomingIndex[msg.payloadId] = msg.index
                readStream(msg.payloadId)
                verify(msg.payloadId)
            }
            sending && msg is Msg.Accept && phase == Phase.AwaitingApproval && prepared.isNotEmpty() && !starting -> {
                starting = true
                rememberSend()
                haptics.draw()
                set { copy(launching = true, committed = true, charge = 1f) }
                val held = SystemClock.elapsedRealtime()
                scope.launch {
                    // Give the Wi-Fi upgrade a moment so the first file doesn't crawl over Bluetooth.
                    if (turboInfo == null) {
                        withTimeoutOrNull(12_000) { quality.first { it == BandwidthInfo.Quality.HIGH } }
                    }
                    delay((CHARGE_MS - (SystemClock.elapsedRealtime() - held)).coerceAtLeast(0))
                    play(FxKind.Launch)
                    set { copy(launching = false) }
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
            msg is Msg.Refresh && proceeded && phase == Phase.Connected -> refreshBoth()
            msg is Msg.Regroup && proceeded && phase == Phase.Connected -> joinHost()
            msg is Msg.Grouped && proceeded -> {
                set { copy(inGroup = true) }
                if (!AirLinkApp.panelVisible) onTapDetected()
            }
            msg is Msg.SetTurbo && proceeded && phase == Phase.Connected -> {
                applyTurbo(msg.on)
                refreshBoth()
            }
            msg is Msg.Discard && proceeded && !accepted -> peer?.let { resumeStore.forgetSender(it.id) }
            !sending && msg is Msg.Hash && accepted && msg.index in alreadySaved -> confirmSaved(msg.index, msg.sha256)
            !sending && msg is Msg.Hash && accepted && msg.index in items -> {
                hashes[msg.index] = msg.sha256
                incomingIndex.filterValues { it == msg.index }.keys.toList().forEach(::verify)
                publishTurbo(msg.index)
            }
            sending && msg is Msg.Reject && phase == Phase.AwaitingApproval -> {
                backToLinked("${_state.value.peerName} declined, or doesn't have enough space.")
                play(FxKind.Decline)
            }
            sending && msg is Msg.Result && starting && msg.index in prepared.indices -> {
                if (!msg.ok) return fail("Verification failed on the receiver. That file was not saved.")
                set { copy(verified = verified + 1) }
                if (_state.value.verified == prepared.size) {
                    pendingStore.clear()
                    haptics.connected()
                    backToLinked(summary("Sent ${prepared.size} file(s)"))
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
                selected = emptyList(), notice = "",
            )
        }
        play(FxKind.Arrive)
        if (!AirLinkApp.panelVisible) onIncoming()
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
        haptics.connected()
        backToLinked(summary("Saved ${items.size} file(s) to Downloads/AirLink"))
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
                Diag.error("save failed", e)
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
