package com.airlink.proximity

import android.content.Context
import android.media.AudioAttributes
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator

/**
 * Vibration patterns timed to the animations. Explicit waveforms are used because the built-in
 * click and tick effects are very faint, or missing, on many phones.
 */
class Haptics(context: Context) {
    @Suppress("DEPRECATION")
    private val vibrator = context.getSystemService(Vibrator::class.java)
    private val fine get() = vibrator?.hasAmplitudeControl() == true
    private var playingUntil = 0L

    fun tick() = pulse(20, 90)

    fun detected() = pulse(45, 170)

    /** Two firm pulses. */
    fun connected() = pattern(longArrayOf(0, 50, 90, 80), intArrayOf(0, 190, 0, 255))

    /** Tension building while the light is drawn back. Plays once, with the animation, then stops. */
    fun draw() {
        if (fine) {
            pattern(
                longArrayOf(0, 40, 190, 45, 170, 50, 150, 55, 130, 60, 110, 70),
                intArrayOf(0, 60, 0, 85, 0, 110, 0, 140, 0, 170, 0, 200),
            )
        } else {
            pattern(longArrayOf(0, 25, 220, 25, 190, 30, 160, 30, 130, 35), null)
        }
    }

    /** Ends whatever is still playing. */
    fun stop() {
        if (System.currentTimeMillis() < playingUntil) runCatching { vibrator?.cancel() }
        playingUntil = 0
    }

    /** The snap of letting go, fading away. */
    fun release() = pattern(longArrayOf(0, 120, 60, 70, 90, 45, 130, 30), intArrayOf(0, 255, 0, 170, 0, 100, 0, 55))

    /** A short wind-up, the hit, and its echoes. Timed to the link animation. */
    fun link() {
        if (fine) {
            pattern(
                longArrayOf(0, 120, 120, 120, 115, 140, 110, 70, 150, 40),
                intArrayOf(0, 35, 70, 120, 180, 255, 0, 170, 0, 90),
            )
        } else {
            pattern(longArrayOf(0, 30, 150, 30, 140, 140, 110, 60, 150, 30), null)
        }
    }

    /** Silent while the light travels in, then the landing and a rebound. */
    fun arrive() = pattern(longArrayOf(0, 330, 110, 180, 60, 200, 35), intArrayOf(0, 0, 255, 0, 130, 0, 70))

    fun decline() = pattern(longArrayOf(0, 70, 110, 130), intArrayOf(0, 130, 0, 200))

    private fun pulse(ms: Long, strength: Int) = pattern(longArrayOf(0, ms), intArrayOf(0, strength))

    private fun pattern(timings: LongArray, strengths: IntArray?) {
        playingUntil = System.currentTimeMillis() + timings.sum()
        runCatching {
            val effect = if (strengths != null) {
                VibrationEffect.createWaveform(timings, strengths, -1)
            } else {
                VibrationEffect.createWaveform(timings, -1)
            }
            // Marked as media, so turning off keyboard or touch vibration doesn't silence it.
            if (Build.VERSION.SDK_INT >= 33) {
                vibrator?.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_MEDIA))
            } else {
                @Suppress("DEPRECATION")
                vibrator?.vibrate(effect, AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_GAME).build())
            }
        }
    }
}
