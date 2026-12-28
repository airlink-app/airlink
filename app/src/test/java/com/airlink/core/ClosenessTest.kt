package com.airlink.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ClosenessTest {
    @Test fun needsSeveralStrongReadings() {
        val c = Closeness()
        c.seen("a", -35, 0)
        assertNull(c.closest(0))
        c.seen("a", -35, 100)
        c.seen("a", -35, 200)
        assertEquals("a", c.closest(200))
        assertNull(c.closest(5000))
    }

    @Test fun refusesToGuessBetweenTwoDevices() {
        val c = Closeness()
        repeat(3) { c.seen("a", -38, it * 100L); c.seen("b", -41, it * 100L) }
        assertNull(c.closest(300))
    }

    @Test fun ignoresFarDevices() {
        val c = Closeness()
        repeat(5) { c.seen("a", -70, it * 100L) }
        assertNull(c.closest(500))
    }
}
