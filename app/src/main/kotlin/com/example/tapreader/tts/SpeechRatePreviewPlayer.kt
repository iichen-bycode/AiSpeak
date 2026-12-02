package com.example.tapreader.tts

import android.content.Context
import java.util.Locale

internal object SpeechRatePreviewPlayer {
    private val lock = Any()
    private var speechController: SpeechController? = null

    fun play(context: Context, rate: Float) {
        val controller = synchronized(lock) {
            speechController ?: SpeechController(context.applicationContext).also {
                speechController = it
            }
        }
        val formattedRate = String.format(Locale.ROOT, "%.1f", rate)
        controller.speak("这是语速测试，您觉得当前${formattedRate}倍速合适吗？")
    }
}
