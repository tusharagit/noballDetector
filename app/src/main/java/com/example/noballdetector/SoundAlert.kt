package com.example.noballdetector

import android.media.AudioManager
import android.media.ToneGenerator

class SoundAlert {
    private val toneGenerator: ToneGenerator? = try {
        ToneGenerator(AudioManager.STREAM_MUSIC, 100)
    } catch (_: Exception) {
        null
    }

    fun playNoBallBeep() {
        toneGenerator?.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 600)
    }

    fun release() {
        toneGenerator?.release()
    }
}
