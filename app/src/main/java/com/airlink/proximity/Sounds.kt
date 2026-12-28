package com.airlink.proximity

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.SoundPool
import com.airlink.R

/** The two short effects. Silent whenever the phone is on silent or vibrate. */
class Sounds(context: Context) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val pool = SoundPool.Builder().setMaxStreams(2).setAudioAttributes(
        AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build(),
    ).build()
    private val launch = pool.load(context, R.raw.launch, 1)
    private val land = pool.load(context, R.raw.land, 1)

    fun launch() = play(launch)

    fun land() = play(land)

    private fun play(sound: Int) {
        if (audio?.ringerMode != AudioManager.RINGER_MODE_NORMAL) return
        pool.play(sound, 1f, 1f, 1, 0, 1f)
    }
}
