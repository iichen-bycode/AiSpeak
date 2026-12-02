package com.example.tapreader.tts

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import com.example.tapreader.core.ReaderPrefs
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

class SpeechController(context: Context) {
    private val appContext = context.applicationContext
    private val initialized = AtomicBoolean(false)
    @Volatile private var engine: TextToSpeech? = null
    @Volatile private var queuedSpeech: QueuedSpeech? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val completionCallbacks = ConcurrentHashMap<String, () -> Unit>()
    private val failureAnnounced = AtomicBoolean(false)

    init {
        engine = TextToSpeech(appContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val tts = engine ?: return@TextToSpeech
                var languageResult = tts.setLanguage(Locale.SIMPLIFIED_CHINESE)
                if (!isSupportedLanguageResult(languageResult)) {
                    languageResult = tts.setLanguage(Locale.CHINESE)
                }
                if (!isSupportedLanguageResult(languageResult)) {
                    Log.e(TAG, "Chinese voice data is unavailable; languageResult=$languageResult")
                    announceSpeechUnavailable("设备未安装可用的中文语音")
                    return@TextToSpeech
                }
                tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) = Unit
                    override fun onDone(utteranceId: String?) {
                        utteranceId?.let(completionCallbacks::remove)?.let { callback ->
                            mainHandler.post(callback)
                        }
                    }
                    override fun onError(utteranceId: String?) {
                        utteranceId?.let(completionCallbacks::remove)
                    }
                })
                initialized.set(true)
                Log.i(TAG, "System TTS initialized; languageResult=$languageResult")
                queuedSpeech?.also {
                    queuedSpeech = null
                    speak(it.text, it.onDone)
                }
            }
            else {
                Log.e(TAG, "System TTS initialization failed; status=$status")
                announceSpeechUnavailable("系统语音不可用，请检查语音引擎设置")
            }
        }
    }

    fun speak(text: String, onDone: (() -> Unit)? = null) {
        if (text.isBlank()) return
        if (!initialized.get()) {
            queuedSpeech = QueuedSpeech(text, onDone)
            return
        }
        val utteranceId = "tap-reader-" + System.nanoTime()
        if (onDone != null) completionCallbacks[utteranceId] = onDone
        val tts = engine
        if (tts == null) {
            completionCallbacks.remove(utteranceId)
            return
        }
        val speechRateResult = tts.setSpeechRate(ReaderPrefs.getSpeechRate(appContext))
        if (speechRateResult == TextToSpeech.ERROR) {
            Log.w(TAG, "TTS engine rejected the configured speech rate")
        }
        val result = tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
        if (result == TextToSpeech.ERROR || result == null) {
            completionCallbacks.remove(utteranceId)
            Log.e(TAG, "TTS rejected an utterance")
            announceSpeechUnavailable("系统语音播报失败，请检查语音引擎设置")
        }
    }

    fun stop() {
        queuedSpeech = null
        completionCallbacks.clear()
        engine?.stop()
    }

    fun shutdown() {
        engine?.stop()
        engine?.shutdown()
        queuedSpeech = null
        completionCallbacks.clear()
        engine = null
        initialized.set(false)
    }

    private data class QueuedSpeech(
        val text: String,
        val onDone: (() -> Unit)?,
    )

    private fun isSupportedLanguageResult(result: Int): Boolean =
        result != TextToSpeech.LANG_MISSING_DATA && result != TextToSpeech.LANG_NOT_SUPPORTED

    private fun announceSpeechUnavailable(message: String) {
        if (!failureAnnounced.compareAndSet(false, true)) return
        mainHandler.post {
            Toast.makeText(appContext, message, Toast.LENGTH_LONG).show()
        }
    }

    companion object {
        private const val TAG = "TapReaderSpeech"
    }
}
