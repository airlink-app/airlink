package com.airlink.core

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec

/** Control messages sent as Nearby BYTES payloads. No Android dependencies, so it is unit tested on the JVM. */
sealed interface Msg {
    data class Offer(val count: Int, val totalBytes: Long) : Msg
    data class Item(val index: Int, val name: String, val mime: String, val size: Long) : Msg
    data class Hash(val index: Int, val sha256: String) : Msg
    data object Accept : Msg
    data object Reject : Msg
    data class Sending(val index: Int, val payloadId: Long) : Msg
    data class Result(val index: Int, val ok: Boolean) : Msg
    data object Cancel : Msg
    class Hello(val name: String, val publicKey: ByteArray, val signature: ByteArray, val avatar: ByteArray) : Msg
    data class Trust(val known: Boolean) : Msg
    data object Confirm : Msg
    /** The connection was made by holding the phones together, with no files yet. */
    data object Tap : Msg
    /** The receiver already has the first [offset] bytes of file [index]. */
    data class Resume(val index: Int, val offset: Long) : Msg
    class Turbo(val network: String, val passphrase: String, val port: Int, val token: ByteArray) : Msg
    data object TurboFailed : Msg
    /** Reconnect so the link can use Wi-Fi that has just come on. */
    data object Refresh : Msg
    data class SetTurbo(val on: Boolean) : Msg
    /** The sender is starting something new: drop what was kept for resuming. */
    data object Discard : Msg
    /** This phone's screen is up and it can start the countdown. */
    data object Ready : Msg
    /** "I'm hosting a group now: join me." */
    data object Regroup : Msg
    /** Tells a guest it is in a group, where only the host sends. */
    data object Grouped : Msg
    /** Start the countdown now. */
    data object Go : Msg
    /** Stop linking. [again] lets the phones relink as soon as they are brought back. */
    data class Abort(val again: Boolean) : Msg
    /** A message type added by a newer version. Ignored so versions stay compatible. */
    data object Unknown : Msg
}

object Protocol {
    private const val VERSION = 3
    const val MAX_FILES = 500
    private val SHA = Regex("[0-9a-f]{64}")

    const val MAX_AVATAR = 24_000

    private fun DataOutputStream.writeBlock(b: ByteArray) { writeInt(b.size); write(b) }
    private fun DataInputStream.readBlock(max: Int): ByteArray {
        val n = readInt()
        require(n in 0..max)
        return ByteArray(n).also { readFully(it) }
    }

    fun encode(msg: Msg): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { o ->
            o.writeByte(VERSION)
            when (msg) {
                is Msg.Offer -> { o.writeByte(1); o.writeInt(msg.count); o.writeLong(msg.totalBytes) }
                is Msg.Item -> {
                    o.writeByte(2); o.writeInt(msg.index); o.writeUTF(msg.name); o.writeUTF(msg.mime)
                    o.writeLong(msg.size)
                }
                Msg.Accept -> o.writeByte(3)
                Msg.Reject -> o.writeByte(4)
                is Msg.Sending -> { o.writeByte(5); o.writeInt(msg.index); o.writeLong(msg.payloadId) }
                is Msg.Result -> { o.writeByte(6); o.writeInt(msg.index); o.writeBoolean(msg.ok) }
                Msg.Cancel -> o.writeByte(7)
                is Msg.Hello -> {
                    o.writeByte(8); o.writeUTF(msg.name)
                    o.writeBlock(msg.publicKey); o.writeBlock(msg.signature); o.writeBlock(msg.avatar)
                }
                is Msg.Trust -> { o.writeByte(9); o.writeBoolean(msg.known) }
                Msg.Confirm -> o.writeByte(10)
                Msg.Tap -> o.writeByte(12)
                is Msg.Resume -> { o.writeByte(13); o.writeInt(msg.index); o.writeLong(msg.offset) }
                is Msg.Turbo -> {
                    o.writeByte(14); o.writeUTF(msg.network); o.writeUTF(msg.passphrase)
                    o.writeInt(msg.port); o.writeBlock(msg.token)
                }
                Msg.TurboFailed -> o.writeByte(15)
                Msg.Refresh -> o.writeByte(16)
                is Msg.SetTurbo -> { o.writeByte(17); o.writeBoolean(msg.on) }
                Msg.Discard -> o.writeByte(18)
                Msg.Ready -> o.writeByte(19)
                Msg.Regroup -> o.writeByte(22)
                Msg.Grouped -> o.writeByte(23)
                Msg.Go -> o.writeByte(20)
                is Msg.Abort -> { o.writeByte(21); o.writeBoolean(msg.again) }
                Msg.Unknown -> o.writeByte(127)
                is Msg.Hash -> { o.writeByte(11); o.writeInt(msg.index); o.writeUTF(msg.sha256) }
            }
        }
        return bytes.toByteArray()
    }

    /** Returns null for anything malformed or out of range: peer input is untrusted. */
    fun decode(data: ByteArray): Msg? = runCatching {
        val i = DataInputStream(ByteArrayInputStream(data))
        require(i.readByte().toInt() == VERSION)
        val msg = when (i.readByte().toInt()) {
            1 -> Msg.Offer(i.readInt(), i.readLong()).also { require(it.count in 1..MAX_FILES && it.totalBytes >= 0) }
            2 -> Msg.Item(i.readInt(), i.readUTF(), i.readUTF(), i.readLong()).also {
                require(it.index in 0 until MAX_FILES && it.size >= 0)
            }
            3 -> Msg.Accept
            4 -> Msg.Reject
            5 -> Msg.Sending(i.readInt(), i.readLong())
            6 -> Msg.Result(i.readInt(), i.readBoolean())
            7 -> Msg.Cancel
            8 -> Msg.Hello(i.readUTF().take(30), i.readBlock(200), i.readBlock(200), i.readBlock(MAX_AVATAR))
            9 -> Msg.Trust(i.readBoolean())
            10 -> Msg.Confirm
            12 -> Msg.Tap
            13 -> Msg.Resume(i.readInt(), i.readLong()).also { require(it.index in 0 until MAX_FILES && it.offset >= 0) }
            11 -> Msg.Hash(i.readInt(), i.readUTF()).also { require(SHA.matches(it.sha256)) }
            14 -> Msg.Turbo(i.readUTF(), i.readUTF(), i.readInt(), i.readBlock(TurboStream.TOKEN_SIZE)).also {
                require(it.network.startsWith("DIRECT-") && it.network.length <= 32)
                require(it.passphrase.length in 8..63 && it.port in 1..65535 && it.token.size == TurboStream.TOKEN_SIZE)
            }
            15 -> Msg.TurboFailed
            16 -> Msg.Refresh
            17 -> Msg.SetTurbo(i.readBoolean())
            18 -> Msg.Discard
            19 -> Msg.Ready
            22 -> Msg.Regroup
            23 -> Msg.Grouped
            20 -> Msg.Go
            21 -> Msg.Abort(i.readBoolean())
            else -> Msg.Unknown
        }
        require(msg == Msg.Unknown || i.read() == -1)
        msg
    }.getOrNull()
}

/** Versions up to 4 advertised "tag|name"; later ones add "~version" to the tag. */
data class Advert(val tag: String, val version: Int, val name: String, val pairedOnly: Boolean = false, val tap: Boolean = false)

fun parseAdvert(raw: String): Advert {
    val head = raw.substringBefore('|', "").split('~')
    return Advert(
        head[0],
        head.getOrNull(1)?.toIntOrNull() ?: 4,
        raw.substringAfter('|').take(30),
        head.getOrNull(2) == "p",
        head.getOrNull(2) == "t",
    )
}

/** Removes path parts and characters that storage rejects, keeping the extension. */
fun safeFileName(raw: String): String {
    val base = raw.substringAfterLast('/').substringAfterLast('\\')
        .map { if (it.isISOControl() || it in "<>:\"|?*") '_' else it }
        .joinToString("").trim().trimStart('.')
    if (base.isEmpty()) return "file"
    val dot = base.lastIndexOf('.')
    val ext = if (dot > 0 && base.length - dot <= 16) base.substring(dot) else ""
    var stem = base.removeSuffix(ext)
    while (stem.isNotEmpty() && (stem + ext).toByteArray().size > 200) stem = stem.dropLast(1)
    // Do not leave half of a surrogate pair behind.
    if (stem.isNotEmpty() && stem.last().isHighSurrogate()) stem = stem.dropLast(1)
    return stem.ifEmpty { "file" } + ext
}

/** What each side signs. The token is unique to one connection; the role stops a signature being echoed back. */
fun handshakeData(token: ByteArray, fromSender: Boolean): ByteArray =
    "airlink-hello".toByteArray() + (if (fromSender) 1 else 2).toByte() + token

fun verifySignature(publicKey: ByteArray, data: ByteArray, signature: ByteArray): Boolean = runCatching {
    val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(publicKey))
    Signature.getInstance("SHA256withECDSA").run { initVerify(key); update(data); verify(signature) }
}.getOrDefault(false)

/** Stable device identifier derived from its public key. */
fun deviceId(publicKey: ByteArray): String = copyAndHash(publicKey.inputStream()).sha256

data class Digest(val size: Long, val sha256: String)

/** Streams with a fixed buffer, hashing while optionally copying. Large files never sit in RAM. */
fun copyAndHash(input: InputStream, output: OutputStream? = null, checkActive: () -> Unit = {}): Digest {
    val md = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(1024 * 1024)
    var total = 0L
    while (true) {
        checkActive()
        val n = input.read(buffer)
        if (n < 0) break
        md.update(buffer, 0, n)
        output?.write(buffer, 0, n)
        total += n
    }
    output?.flush()
    return Digest(total, md.digest().joinToString("") { "%02x".format(it) })
}

data class Speed(val current: Double, val average: Double, val etaSeconds: Long?)

/** Speeds come only from measured byte counts. Current speed is exponentially smoothed. */
class SpeedMeter(private val startMs: Long) {
    private var lastMs = startMs
    private var lastBytes = 0L
    private var current = 0.0

    fun sample(bytes: Long, totalBytes: Long, nowMs: Long): Speed {
        val dt = nowMs - lastMs
        if (dt >= 500) {
            val instant = (bytes - lastBytes) * 1000.0 / dt
            current = if (current == 0.0) instant else 0.7 * current + 0.3 * instant
            lastMs = nowMs
            lastBytes = bytes
        }
        val elapsed = nowMs - startMs
        val average = if (elapsed > 0) bytes * 1000.0 / elapsed else 0.0
        val eta = if (elapsed >= 2000 && current > 0) ((totalBytes - bytes) / current).toLong() else null
        return Speed(current, average, eta)
    }
}
