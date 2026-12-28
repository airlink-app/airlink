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

    @Test fun movedAwayNeedsAWeakReading() {
        val c = Closeness()
        c.seen("a", -40, 0)
        assertEquals(false, c.movedAway("a", 0))
        repeat(6) { c.seen("a", -85, 100L + it * 100) }
        assertEquals(true, c.movedAway("a", 700))
        assertEquals(false, c.movedAway("a", 9000))
    }

    @Test fun ignoresFarDevices() {
        val c = Closeness()
        repeat(5) { c.seen("a", -70, it * 100L) }
        assertNull(c.closest(500))
    }
}
