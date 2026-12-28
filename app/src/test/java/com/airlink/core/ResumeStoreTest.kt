package com.airlink.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class ResumeStoreTest {
    @Test fun aNewSessionDropsOnlyThatSendersProgress() {
        val store = ResumeStore(java.nio.file.Files.createTempDirectory("resume").toFile())
        val mine = store.key("alice", 0, "a", 10)
        val other = store.key("bob", 0, "a", 10)
        store.partial(mine).writeText("123")
        store.partial(other).writeText("123")
        store.forgetSender("alice")
        org.junit.Assert.assertFalse(store.partial(mine).exists())
        org.junit.Assert.assertTrue(store.partial(other).exists())
    }

    @get:Rule val folder = TemporaryFolder()
    private val data = ByteArray(2_000_003) { (it % 249).toByte() }

    @Test fun continuesWhereItStopped() {
        val store = ResumeStore(folder.newFolder())
        val key = store.key("sender", 0, "video.mp4", data.size.toLong())
        val cut = 700_001
        val failed = runCatching { store.append(data.copyOf(cut).inputStream(), key, data.size.toLong()) }
        assertTrue(failed.exceptionOrNull() is IOException)
        val offset = store.offset(key, data.size.toLong())
        assertEquals(cut.toLong(), offset)
        store.append(data.copyOfRange(cut, data.size).inputStream(), key, data.size.toLong())
        assertArrayEquals(data, store.partial(key).readBytes())
        // Complete but not yet saved: one byte is resent.
        assertEquals(data.size - 1L, store.offset(key, data.size.toLong()))
    }

    @Test fun remembersSavedFilesUntilForgotten() {
        val store = ResumeStore(folder.newFolder())
        store.markDone("k", "abc", "content://x/1")
        assertEquals("content://x/1", store.done("k")?.location)
        store.forget("k")
        assertNull(store.done("k"))
    }

    @Test fun keysDifferByPositionAndSender() {
        val store = ResumeStore(folder.newFolder())
        val keys = setOf(store.key("a", 0, "f", 1), store.key("a", 1, "f", 1), store.key("b", 0, "f", 1))
        assertEquals(3, keys.size)
    }
}
