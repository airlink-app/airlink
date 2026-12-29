package com.airlink.core

/**
 * Picks the device that is probably being held close. Signal strength is only a rough hint,
 * so this highlights a choice for the person to confirm and never connects by itself.
 */
class Closeness(
    private val enter: Double = -62.0,
    private val leave: Double = -70.0,
    private val margin: Double = 5.0,
    private val expiryMs: Long = 2500,
) {
    private class Reading(var rssi: Double, var at: Long, var samples: Int)

    private val readings = mutableMapOf<String, Reading>()
    private var held: String? = null

    fun seen(tag: String, rssi: Int, nowMs: Long) {
        val old = readings[tag]?.takeIf { nowMs - it.at <= expiryMs }
        if (old == null) {
            readings[tag] = Reading(rssi.toDouble(), nowMs, 1)
        } else {
            old.rssi = 0.6 * old.rssi + 0.4 * rssi
            old.at = nowMs
            old.samples++
        }
    }

    fun closest(nowMs: Long): String? {
        readings.values.removeAll { nowMs - it.at > expiryMs }
        val ranked = readings.entries.sortedByDescending { it.value.rssi }
        val best = ranked.firstOrNull()
        val next = ranked.getOrNull(1)
        val needed = if (best?.key == held) leave else enter
        held = best?.takeIf {
            it.value.samples >= 2 && it.value.rssi >= needed &&
                (next == null || it.value.rssi - next.value.rssi >= margin)
        }?.key
        return held
    }

    /** Something is around, though not necessarily close: worth getting ready. */
    fun anyAbove(rssi: Double, nowMs: Long) = readings.values.any { nowMs - it.at <= expiryMs && it.rssi >= rssi }

    /** True only on a fresh, clearly weak reading; silence proves nothing. */
    fun movedAway(tag: String, nowMs: Long): Boolean {
        val r = readings[tag] ?: return false
        return nowMs - r.at <= 1000 && r.rssi < leave - 6
    }

    /** Every phone heard recently, however weakly it has to be to count as in the room. */
    fun tags(minimum: Double, nowMs: Long): Set<String> =
        readings.filterValues { nowMs - it.at <= expiryMs && it.rssi >= minimum }.keys.toSet()

    fun clear() {
        readings.clear()
        held = null
    }
}
