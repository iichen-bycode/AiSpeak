package com.example.tapreader.core

import android.content.Context

object ReaderPrefs {
    const val FILE_NAME = "reader_preferences"
    const val KEY_OCR_ENABLED = "ocr_enabled"
    private const val KEY_SCREEN_CAPTURE_AUTO_PROMPTED = "screen_capture_auto_prompted"

    fun isOcrEnabled(context: Context): Boolean =
        context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_OCR_ENABLED, false)

    fun setOcrEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_OCR_ENABLED, enabled)
            .apply()
    }

    fun wasScreenCaptureAutoPrompted(context: Context): Boolean =
        context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_SCREEN_CAPTURE_AUTO_PROMPTED, false)

    fun setScreenCaptureAutoPrompted(context: Context, prompted: Boolean) {
        context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_SCREEN_CAPTURE_AUTO_PROMPTED, prompted)
            .apply()
    }

}
