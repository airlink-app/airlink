package com.airlink.core

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream

/**
 * What the receiver remembers about an interrupted batch: half-received files, and which files were
 * already saved. Nothing here is trusted on its own; the SHA-256 check still decides.
 */
class ResumeStore(private val dir: File) {
    class Done(val sha256: String, val location: String)

    fun key(senderId: String, index: Int, name: String, size: Long): String =
        prefix(senderId) + copyAndHash("$senderId\n$index\n$size\n$name".byteInputStream()).sha256

    private fun prefix(senderId: String) = copyAndHash(senderId.byteInputStream()).sha256.take(16) + "-"

    fun forgetSender(senderId: String) {
        dir.listFiles()?.filter { it.name.startsWith(prefix(senderId)) }?.forEach { it.delete() }
    }

    fun partial(key: String) = File(dir.apply { mkdirs() }, "$key.part")

    /** Bytes that need not be sent again. At least one byte is always resent for an unsaved file. */
    fun offset(key: String, size: Long): Long {
        val file = partial(key)
        val length = file.length()
        if (length < size) return length
        val keep = (size - 1).coerceAtLeast(0)
        java.io.RandomAccessFile(file, "rw").use { it.setLength(keep) }
        return keep
    }

    /** Appends until the file holds [size] bytes. What was written survives an interruption. */
    fun append(input: InputStream, key: String, size: Long, checkActive: () -> Unit = {}) {
        val file = partial(key)
        var length = file.length()
        val buffer = ByteArray(512 * 1024)
        FileOutputStream(file, true).use { out ->
            while (length < size) {
                val n = input.read(buffer, 0, minOf(buffer.size.toLong(), size - length).toInt())
                checkActive()
                if (n < 0) throw IOException("Stream ended early")
                out.write(buffer, 0, n)
                length += n
            }
        }
    }

    fun markDone(key: String, sha256: String, location: String) {
        File(dir.apply { mkdirs() }, "$key.done").writeText("$sha256\n$location")
    }

    fun done(key: String): Done? = runCatching {
        val (sha, location) = File(dir, "$key.done").readText().split('\n', limit = 2)
        Done(sha, location)
    }.getOrNull()

    fun forget(key: String) {
        File(dir, "$key.part").delete()
        File(dir, "$key.done").delete()
    }

    fun prune(maxAgeMs: Long, now: Long = System.currentTimeMillis()) {
        dir.listFiles()?.filter { now - it.lastModified() > maxAgeMs }?.forEach { it.delete() }
    }
}
