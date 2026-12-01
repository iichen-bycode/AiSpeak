package com.example.tapreader.ocr

import android.content.Context

/**
 * Shares one native Tesseract instance between the settings screen and the
 * accessibility service so OCR can warm up when the user enables the fallback.
 */
object OcrEngineProvider {
    @Volatile private var engine: TesseractOcrEngine? = null
    private val lock = Any()

    fun get(context: Context): TesseractOcrEngine {
        engine?.takeUnless { it.isClosed() }?.let { return it }
        return synchronized(lock) {
            engine?.takeUnless { it.isClosed() } ?: TesseractOcrEngine(context).also {
                engine = it
            }
        }
    }

    fun warmUp(context: Context) {
        get(context).warmUp()
    }

    fun release() {
        synchronized(lock) {
            engine?.close()
            engine = null
        }
    }
}
