package com.airlink.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class ProtocolTest {
    private val sha = "a".repeat(64)

    @Test fun messagesRoundTrip() {
        listOf(
            Msg.Offer(2, 5_000_000_000L), Msg.Item(1, "été 📷.jpg", "image/jpeg", 42), Msg.Hash(1, sha),
            Msg.Accept, Msg.Reject, Msg.Sending(0, -99L), Msg.Result(3, false), Msg.Cancel, Msg.Tap, Msg.Resume(2, 5_000_000_000L), Msg.TurboFailed, Msg.Refresh, Msg.SetTurbo(true), Msg.Discard, Msg.Ready, Msg.Regroup, Msg.Grouped, Msg.Go, Msg.Abort(true),
        ).forEach { assertEquals(it, Protocol.decode(Protocol.encode(it))) }
    }

    @Test fun rejectsBadInput() {
        assertNull(Protocol.decode(byteArrayOf()))
        assertNull(Protocol.decode(byteArrayOf(9, 3)))
        assertNull(Protocol.decode(Protocol.encode(Msg.Accept) + 0))
        assertNull(Protocol.decode(Protocol.encode(Msg.Offer(0, 1))))
        assertNull(Protocol.decode(Protocol.encode(Msg.Item(0, "a", "b", -1))))
        assertNull(Protocol.decode(Protocol.encode(Msg.Hash(0, "nothex"))))
    }

    @Test fun helloRoundTripsAndSignatureIsBoundToConnection() {
        val pair = java.security.KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        val token = byteArrayOf(1, 2, 3)
        val signature = java.security.Signature.getInstance("SHA256withECDSA").run {
            initSign(pair.private); update(handshakeData(token, true)); sign()
        }
        val hello = Protocol.decode(
            Protocol.encode(Msg.Hello("Ana", pair.public.encoded, signature, byteArrayOf(7))),
        ) as Msg.Hello
        assertEquals("Ana", hello.name)
        assertTrue(verifySignature(hello.publicKey, handshakeData(token, true), hello.signature))
        assertTrue(!verifySignature(hello.publicKey, handshakeData(token, false), hello.signature))
        assertTrue(!verifySignature(hello.publicKey, handshakeData(byteArrayOf(9), true), hello.signature))
    }

    @Test fun staysCompatibleAcrossVersions() {
        assertEquals(Msg.Unknown, Protocol.decode(byteArrayOf(3, 99, 1, 2)))
        assertEquals(Advert("abcd1234", 4, "Ana"), parseAdvert("abcd1234|Ana"))
        assertEquals(Advert("abcd1234", 7, "Ana"), parseAdvert("abcd1234~7|Ana"))
        assertEquals(Advert("abcd1234", 6, "AirLink", true), parseAdvert("abcd1234~6~p|AirLink"))
        assertEquals(Advert("abcd1234", 10, "Ana", tap = true), parseAdvert("abcd1234~10~t|Ana"))
    }

    @Test fun sanitizesNames() {
        assertEquals("passwd", safeFileName("../../etc/passwd"))
        assertEquals("a_b.txt", safeFileName("a:b.txt"))
        assertEquals("file", safeFileName(".."))
        val long = safeFileName("é".repeat(300) + ".mp4")
        assertTrue(long.endsWith(".mp4") && long.toByteArray().size <= 200)
    }

    @Test fun hashesAndCopiesExactly() {
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            copyAndHash("abc".byteInputStream()).sha256,
        )
        val data = ByteArray(1_000_003) { (it % 251).toByte() }
        val out = ByteArrayOutputStream()
        assertEquals(data.size.toLong(), copyAndHash(data.inputStream(), out).size)
        assertArrayEquals(data, out.toByteArray())
    }

    @Test fun speedUsesMeasuredBytes() {
        val meter = SpeedMeter(0)
        assertNull(meter.sample(1000, 10_000, 1000).etaSeconds)
        val s = meter.sample(3000, 10_000, 3000)
        assertEquals(1000.0, s.average, 0.001)
        assertEquals(7L, s.etaSeconds)
    }
}
