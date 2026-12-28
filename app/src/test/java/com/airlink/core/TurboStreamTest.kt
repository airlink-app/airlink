package com.airlink.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.FilterInputStream

class TurboStreamTest {
    @get:Rule val folder = TemporaryFolder()
    private val token = ByteArray(TurboStream.TOKEN_SIZE) { it.toByte() }

    @Test fun carriesSeveralFilesIncludingAResumedOne() {
        val a = ByteArray(1_300_001) { (it % 241).toByte() }
        val b = ByteArray(77) { 5 }
        val wire = ByteArrayOutputStream()
        DataOutputStream(wire).let { out ->
            TurboStream.open(out, token)
            val from = 400_000
            TurboStream.writeFile(out, 0, from.toLong(), a.size.toLong(), a.copyOfRange(from, a.size).inputStream(), {})
            TurboStream.writeFile(out, 1, 0, b.size.toLong(), b.inputStream(), {})
            TurboStream.finish(out)
        }

        val store = ResumeStore(folder.newFolder())
        store.partial("a").writeBytes(a.copyOf(400_000))
        // Deliver in small pieces, as a network would.
        val slow = object : FilterInputStream(wire.toByteArray().inputStream()) {
            override fun read(buf: ByteArray, off: Int, len: Int) = super.read(buf, off, minOf(len, 1000))
        }
        val input = DataInputStream(slow)
        TurboStream.authenticate(input, token)
        assertEquals(0 to 400_000L, TurboStream.next(input))
        store.append(input, "a", a.size.toLong())
        assertEquals(1 to 0L, TurboStream.next(input))
        store.append(input, "b", b.size.toLong())
        assertNull(TurboStream.next(input))
        assertArrayEquals(a, store.partial("a").readBytes())
        assertArrayEquals(b, store.partial("b").readBytes())
    }

    @Test fun rejectsAWrongSecret() {
        val input = DataInputStream(ByteArray(TurboStream.TOKEN_SIZE).inputStream())
        assertTrue(runCatching { TurboStream.authenticate(input, token) }.isFailure)
    }
}
