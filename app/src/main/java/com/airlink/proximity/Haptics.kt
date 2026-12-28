package com.airlink.proximity

import android.content.Context
import android.os.VibrationEffect
import android.os.Vibrator

class Haptics(context: Context) {
    @Suppress("DEPRECATION")
    private val vibrator = context.getSystemService(Vibrator::class.java)

    fun tick() = play(VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK))

    fun detected() = play(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK))

    /** Two firm pulses. */
    fun connected() = play(VibrationEffect.createWaveform(longArrayOf(0, 35, 90, 60), intArrayOf(0, 180, 0, 255), -1))

    private fun play(effect: VibrationEffect) {
        runCatching { vibrator?.vibrate(effect) }
    }
}
