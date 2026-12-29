package com.airlink.group

import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import com.airlink.core.Diag
import com.airlink.core.Msg
import com.airlink.core.Protocol
import com.airlink.core.deviceId
import com.airlink.core.handshakeData
import com.airlink.core.parseAdvert
import com.airlink.core.verifySignature
import com.airlink.files.FileStore
import com.airlink.files.Prepared
import com.airlink.files.SourceFile
import com.airlink.people.Identity
import com.airlink.people.People
import com.airlink.people.Person
import com.airlink.transfer.FxKind
import com.google.android.gms.nearby.connection.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class MemberStatus { Linking, Confirm, Ready, Asked, Waiting, Sending, Done, Declined, Failed }

data class Member(
    val endpoint: String, val name: String, val avatar: ByteArray? = null, val code: String = "",
    val status: MemberStatus = MemberStatus.Linking, val bytes: Long = 0,
)

enum class Stage { Gathering, Preparing, Asking, Sending, Finished }

data class GroupState(
    val members: List<Member> = emptyList(),
    val files: List<SourceFile> = emptyList(),
    val total: Long = 0,
    val stage: Stage = Stage.Gathering,
    val message: String = "",
)

/**
 * The host of a group: up to [MAX] phones join, and each gets the same files at the same time.
 * Every guest talks to it exactly as it would to a single sender. Runs on the main thread.
 */
class GroupHost(
    private val client: ConnectionsClient,
    private val store: FileStore,
    private val identity: Identity,
    private val people: People,
    private val version: Int,
    private val serviceId: String,
    private val fx: (FxKind) -> Unit,
) {
    companion object {
        const val MAX = 3
        private const val ANSWER_MS = 30_000L
        private const val STREAM_MIN = 20L * 1024 * 1024
    }

    private class Guest(val endpoint: String, val token: ByteArray, val version: Int) {
        var person: Person? = null
        var knowsMe: Boolean? = null
        var mine = false
        var theirs = false
        val offsets = mutableMapOf<Int, Long>()
        val outgoing = mutableMapOf<Long, Int>()
        val inFlight = mutableMapOf<Long, Long>()
        val descriptors = mutableMapOf<Long, ParcelFileDescriptor>()
        var next = 0
        var done = 0L
        var verified = 0

        fun clearTransfer() {
            descriptors.values.forEach { runCatching { it.close() } }
            descriptors.clear()
            offsets.clear()
            outgoing.clear()
            inFlight.clear()
            next = 0
            done = 0
            verified = 0
        }
    }

    private val guests = mutableMapOf<String, Guest>()
    private val _state = MutableStateFlow(GroupState())
    val state = _state.asStateFlow()
    private var scope = newScope()
    private var prepared: List<Prepared> = emptyList()
    private var hashes: List<Deferred<String>> = emptyList()
    private var lastProgress = 0L

    private fun newScope() = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val stage get() = _state.value.stage
    private val open get() = stage == Stage.Gathering || stage == Stage.Finished

    private fun member(endpoint: String) = _state.value.members.firstOrNull { it.endpoint == endpoint }

    private fun change(endpoint: String, edit: Member.() -> Member) = _state.update { s ->
        s.copy(members = s.members.map { if (it.endpoint == endpoint) it.edit() else it })
    }

    private fun send(guest: Guest, msg: Msg) {
        client.sendPayload(guest.endpoint, Payload.fromBytes(Protocol.encode(msg)))
    }

    fun start() {
        Diag.log("group: start")
        val options = AdvertisingOptions.Builder()
            .setStrategy(Strategy.P2P_STAR).setConnectionType(ConnectionType.DISRUPTIVE).build()
        val name = "${identity.id.take(8)}~$version|${people.profile.value.name}"
        client.startAdvertising(name, serviceId, lifecycle, options).addOnFailureListener {
            // The previous advertisement may still be shutting down.
            scope.launch {
                delay(700)
                client.stopAdvertising()
                client.startAdvertising(name, serviceId, lifecycle, options).addOnFailureListener { error ->
                    Diag.error("group: couldn't start", error)
                    _state.update { s -> s.copy(message = "Couldn't start. Check Bluetooth and Wi-Fi, then try again.") }
                }
            }
        }
    }

    /** Tells the guests before the connections are dropped. */
    fun goodbye() = guests.values.forEach { send(it, Msg.Cancel) }

    fun clear() {
        scope.cancel()
        scope = newScope()
        guests.values.forEach { it.clearTransfer() }
        guests.clear()
        prepared = emptyList()
        hashes = emptyList()
        store.clearStaging()
        _state.value = GroupState()
    }

    fun confirm(endpoint: String) {
        val guest = guests[endpoint] ?: return
        if (member(endpoint)?.status != MemberStatus.Confirm) return
        confirmLocally(guest)
    }

    fun choose(uris: List<Uri>) {
        if (!open || uris.isEmpty()) return
        if (uris.size > Protocol.MAX_FILES) {
            return _state.update { it.copy(message = "Choose ${Protocol.MAX_FILES} files or fewer.") }
        }
        scope.launch {
            val files = uris.distinct().map { store.describe(it) }
            _state.update { it.copy(files = files, total = files.sumOf { f -> f.size ?: 0 }, message = "") }
        }
    }

    /** Prepares once, then asks everyone who is linked. */
    fun sendFiles(missedOnly: Boolean = false) {
        val ready = setOfNotNull(
            MemberStatus.Ready, MemberStatus.Declined, MemberStatus.Done.takeUnless { missedOnly },
        )
        val targets = _state.value.members.filter { it.status in ready }.mapNotNull { guests[it.endpoint] }
        val files = _state.value.files
        if (!open || targets.isEmpty() || files.isEmpty()) return
        _state.update { it.copy(stage = Stage.Preparing, message = "") }
        scope.launch {
            try {
                prepared = files.map { store.prepare(it) }
                hashes = prepared.map { file -> scope.async { store.hash(file) } }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Diag.error("group: couldn't read a file", e)
                return@launch finish("A file couldn't be read. Choose it again.")
            }
            val total = prepared.sumOf { it.size }
            _state.update { it.copy(stage = Stage.Asking, total = total) }
            targets.filter { it.endpoint in guests }.forEach { guest ->
                guest.clearTransfer()
                change(guest.endpoint) { copy(status = MemberStatus.Asked, bytes = 0) }
                send(guest, Msg.Offer(prepared.size, total))
                prepared.forEachIndexed { i, p -> send(guest, Msg.Item(i, p.source.name, p.source.mime, p.size)) }
            }
            delay(ANSWER_MS)
            // Those who haven't answered sit this one out.
            _state.value.members.filter { it.status == MemberStatus.Asked }.forEach { late ->
                guests[late.endpoint]?.let { send(it, Msg.Cancel) }
                change(late.endpoint) { copy(status = MemberStatus.Declined) }
            }
            release()
        }
    }

    /** Once everyone has answered, all who accepted receive together. */
    private fun release() {
        if (stage != Stage.Asking || _state.value.members.any { it.status == MemberStatus.Asked }) return
        val accepted = _state.value.members.filter { it.status == MemberStatus.Waiting }
        if (accepted.isEmpty()) return finish("Nobody accepted.")
        _state.update { it.copy(stage = Stage.Sending) }
        fx(FxKind.Launch)
        accepted.mapNotNull { guests[it.endpoint] }.forEach {
            change(it.endpoint) { copy(status = MemberStatus.Sending) }
            sendQueued(it)
        }
    }

    private fun sendQueued(guest: Guest) {
        while (member(guest.endpoint)?.status == MemberStatus.Sending &&
            guest.next < prepared.size && guest.outgoing.size < 2
        ) {
            sendFile(guest, guest.next++)
        }
    }

    private fun sendFile(guest: Guest, index: Int) {
        val file = prepared[index]
        try {
            val offset = guest.offsets[index] ?: 0L
            if (offset < file.size || file.size == 0L) {
                val descriptor = store.openForSend(file)
                val payload = if (file.size >= STREAM_MIN) {
                    val input = ParcelFileDescriptor.AutoCloseInputStream(descriptor)
                    input.channel.position(offset)
                    Payload.fromStream(input)
                } else {
                    Payload.fromFile(descriptor)
                }
                guest.descriptors[payload.id] = descriptor
                guest.outgoing[payload.id] = index
                send(guest, Msg.Sending(index, payload.id))
                client.sendPayload(guest.endpoint, payload).addOnFailureListener { fail(guest) }
            }
            val hash = hashes[index]
            scope.launch {
                try {
                    send(guest, Msg.Hash(index, hash.await()))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    fail(guest)
                }
            }
        } catch (e: Exception) {
            Diag.error("group: send to guest failed", e)
            fail(guest)
        }
    }

    private fun fail(guest: Guest) {
        if (guest.endpoint !in guests) return
        send(guest, Msg.Cancel)
        client.disconnectFromEndpoint(guest.endpoint)
        dropped(guest.endpoint)
    }

    /** A guest left. During a send the row stays, so the host can see who missed out. */
    private fun dropped(endpoint: String) {
        Diag.log("group: guest left while ${member(endpoint)?.status}")
        val guest = guests.remove(endpoint) ?: return
        guest.clearTransfer()
        val status = member(endpoint)?.status ?: return
        val involved = status == MemberStatus.Asked || status == MemberStatus.Waiting || status == MemberStatus.Sending
        if (involved) {
            change(endpoint) { copy(status = MemberStatus.Failed) }
        } else {
            _state.update { s -> s.copy(members = s.members.filterNot { it.endpoint == endpoint }) }
        }
        release()
        checkFinished()
    }

    private fun checkFinished() {
        if (stage != Stage.Sending) return
        val busy = setOf(MemberStatus.Asked, MemberStatus.Waiting, MemberStatus.Sending)
        if (_state.value.members.any { it.status in busy }) return
        val got = _state.value.members.count { it.status == MemberStatus.Done }
        finish("Sent to $got of ${_state.value.members.size}.")
    }

    private fun finish(message: String) {
        Diag.log("group: $message")
        hashes.forEach { it.cancel() }
        store.clearStaging()
        _state.update { it.copy(stage = Stage.Finished, message = message) }
    }

    private fun confirmLocally(guest: Guest) {
        guest.mine = true
        send(guest, Msg.Confirm)
        change(guest.endpoint) { copy(status = MemberStatus.Linking) }
        linkedIfReady(guest)
    }

    private fun linkedIfReady(guest: Guest) {
        val person = guest.person ?: return
        if (!guest.mine || !guest.theirs || member(guest.endpoint)?.status != MemberStatus.Linking) return
        people.save(person)
        change(guest.endpoint) { copy(status = MemberStatus.Ready) }
        send(guest, Msg.Grouped)
        fx(FxKind.Accept)
    }

    private val lifecycle = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(id: String, info: ConnectionInfo) {
            if (guests.size >= MAX || !open) {
                client.rejectConnection(id)
                return
            }
            val advert = parseAdvert(info.endpointName)
            guests[id] = Guest(id, info.rawAuthenticationToken, advert.version)
            _state.update { s ->
                // Rows of people who left earlier make way for new ones.
                val present = s.members.filter { it.endpoint in guests }
                s.copy(members = present + Member(id, advert.name, code = info.authenticationDigits), message = "")
            }
            Diag.log("group: ${advert.tag} joining, ${guests.size} of $MAX")
            client.acceptConnection(id, payloads).addOnFailureListener { dropped(id) }
        }

        override fun onConnectionResult(id: String, resolution: ConnectionResolution) {
            val guest = guests[id] ?: return
            Diag.log("group: connect result ${resolution.status.statusCode}")
            if (!resolution.status.isSuccess) return dropped(id)
            val me = people.profile.value
            val signature = identity.sign(handshakeData(guest.token, false))
            send(guest, Msg.Hello(me.name, identity.publicKey, signature, me.avatar ?: ByteArray(0)))
        }

        override fun onDisconnected(id: String) = dropped(id)
    }

    private fun handle(guest: Guest, msg: Msg) {
        val id = guest.endpoint
        val status = member(id)?.status ?: return
        when (msg) {
            is Msg.Hello -> {
                if (guest.person != null) return
                if (!verifySignature(msg.publicKey, handshakeData(guest.token, true), msg.signature)) return fail(guest)
                val person = Person(deviceId(msg.publicKey), msg.name, msg.avatar.takeIf { it.isNotEmpty() })
                guest.person = person
                change(id) { copy(name = person.name, avatar = person.avatar) }
                send(guest, Msg.Trust(people.isPaired(person.id)))
                evaluateTrust(guest)
            }
            is Msg.Trust -> { guest.knowsMe = msg.known; evaluateTrust(guest) }
            Msg.Ready -> {
                // Play the link animation on the guest; whichever phone leads gives the signal.
                send(guest, Msg.Ready)
                if (identity.id < (guest.person?.id ?: "")) send(guest, Msg.Go)
            }
            Msg.Confirm -> { guest.theirs = true; linkedIfReady(guest) }
            is Msg.Resume -> if (status == MemberStatus.Asked && msg.index in prepared.indices &&
                msg.offset <= prepared[msg.index].size
            ) {
                guest.offsets[msg.index] = msg.offset
            }
            Msg.Accept -> if (status == MemberStatus.Asked) {
                guest.done = guest.offsets.values.sum()
                change(id) { copy(status = MemberStatus.Waiting, bytes = guest.done) }
                release()
            }
            Msg.Reject -> if (status == MemberStatus.Asked) {
                change(id) { copy(status = MemberStatus.Declined) }
                release()
            }
            is Msg.Result -> if (status == MemberStatus.Sending) {
                if (!msg.ok) return fail(guest)
                if (++guest.verified == prepared.size) {
                    change(id) { copy(status = MemberStatus.Done, bytes = _state.value.total) }
                    checkFinished()
                }
            }
            Msg.Cancel, is Msg.Abort -> {
                client.disconnectFromEndpoint(id)
                dropped(id)
            }
            else -> Unit
        }
    }

    private fun evaluateTrust(guest: Guest) {
        val person = guest.person ?: return
        val knows = guest.knowsMe ?: return
        if (guest.mine) return
        if (knows && people.isPaired(person.id)) confirmLocally(guest)
        else change(guest.endpoint) { copy(status = MemberStatus.Confirm) }
    }

    private val payloads = object : PayloadCallback() {
        override fun onPayloadReceived(id: String, payload: Payload) {
            val guest = guests[id] ?: return
            val bytes = payload.takeIf { it.type == Payload.Type.BYTES }?.asBytes()
            // Guests never send files to the host.
            if (bytes == null) return client.cancelPayload(payload.id).let { }
            Protocol.decode(bytes)?.let { handle(guest, it) } ?: fail(guest)
        }

        override fun onPayloadTransferUpdate(id: String, update: PayloadTransferUpdate) {
            val guest = guests[id] ?: return
            val pid = update.payloadId
            val index = guest.outgoing[pid] ?: return
            when (update.status) {
                PayloadTransferUpdate.Status.IN_PROGRESS -> guest.inFlight[pid] = update.bytesTransferred
                PayloadTransferUpdate.Status.SUCCESS -> {
                    guest.outgoing.remove(pid)
                    guest.inFlight.remove(pid)
                    runCatching { guest.descriptors.remove(pid)?.close() }
                    guest.done += prepared[index].size - (guest.offsets[index] ?: 0)
                    sendQueued(guest)
                }
                else -> return fail(guest)
            }
            val now = SystemClock.elapsedRealtime()
            if (update.status != PayloadTransferUpdate.Status.SUCCESS && now - lastProgress < 200) return
            lastProgress = now
            change(id) {
                if (status != MemberStatus.Sending) this
                else copy(bytes = (guest.done + guest.inFlight.values.sum()).coerceAtMost(_state.value.total))
            }
        }
    }
}
