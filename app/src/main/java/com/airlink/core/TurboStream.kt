package com.airlink.core

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

/** The framing used on the Turbo socket: a secret, then for each file its index, start offset and bytes. */
object TurboStream {
    const val TOKEN_SIZE = 32
    private const val END = -1
    private const val BUFFER = 512 * 1024

    fun open(out: DataOutputStream, token: ByteArray) = out.write(token)

    /** Only the phone that was given the secret over the encrypted channel is accepted. */
    fun authenticate(input: DataInputStream, token: ByteArray) {
        val given = ByteArray(TOKEN_SIZE).also { input.readFully(it) }
        if (!MessageDigest.isEqual(given, token)) throw IOException("Unknown sender")
    }

    /** [data] must already be positioned at [offset]. */
    fun writeFile(
        out: DataOutputStream, index: Int, offset: Long, size: Long, data: InputStream,
        onBytes: (Int) -> Unit, checkActive: () -> Unit = {},
    ) {
        out.writeInt(index)
        out.writeLong(offset)
        val buffer = ByteArray(BUFFER)
        var left = size - offset
        while (left > 0) {
            checkActive()
            val n = data.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
            if (n < 0) throw IOException("File ended early")
            out.write(buffer, 0, n)
            left -= n
            onBytes(n)
        }
    }

    fun finish(out: DataOutputStream) {
        out.writeInt(END)
        out.flush()
    }

    /** Returns the next file's index and offset, or null when the sender is done. */
    fun next(input: DataInputStream): Pair<Int, Long>? {
        val index = input.readInt()
        return if (index == END) null else index to input.readLong()
    }
}
