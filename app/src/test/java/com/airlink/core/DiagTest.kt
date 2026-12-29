package com.airlink.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagTest {
    @Test fun keepsFileLocationsOutAndStaysSmall() {
        val dir = java.nio.file.Files.createTempDirectory("diag").toFile()
        Diag.init(java.io.File(dir, "log.txt"))
        Diag.clear()
        Diag.log("failed content://media/holiday.jpg now")
        Diag.log("open /storage/emulated/0/My Secret.pdf: denied")
        assertFalse(Diag.read().contains("holiday"))
        assertFalse(Diag.read().contains("Secret"))
        repeat(5000) { Diag.log("event number $it") }
        assertTrue(Diag.read().length < 130_000)
        assertTrue(Diag.read().contains("event number 4999"))
        Diag.clear()
        assertEquals("", Diag.read())
    }
}
