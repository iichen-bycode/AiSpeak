package com.example.tapreader.core

import android.content.Context
import kotlin.math.roundToInt

object ReaderPrefs {
    const val FILE_NAME = "reader_preferences"
    const val KEY_OCR_ENABLED = "ocr_enabled"
    private const val KEY_SPEECH_RATE = "speech_rate"
    private const val KEY_SCREEN_CAPTURE_AUTO_PROMPTED = "screen_capture_auto_prompted"
    private const val KEY_NOTIFICATION_PERMISSION_PROMPTED = "notification_permission_prompted"
    private const val KEY_BATTERY_OPTIMIZATION_REQUEST_ATTEMPTED = "battery_optimization_request_attempted"

    const val SPEECH_RATE_MIN = 0.5f
    const val SPEECH_RATE_MAX = 2.0f
    const val SPEECH_RATE_STEP = 0.1f
    const val SPEECH_RATE_STEP_COUNT = 15
    const val DEFAULT_SPEECH_RATE = 1.0f

    fun isOcrEnabled(context: Context): Boolean =
        context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_OCR_ENABLED, false)

    fun setOcrEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_OCR_ENABLED, enabled)
            .apply()
    }

    fun getSpeechRate(context: Context): Float = normalizeSpeechRate(
        context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)
            .getFloat(KEY_SPEECH_RATE, DEFAULT_SPEECH_RATE),
    )

    fun setSpeechRate(context: Context, rate: Float) {
        context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)
            .edit()
            .putFloat(KEY_SPEECH_RATE, normalizeSpeechRate(rate))
            .apply()
    }

    fun speechRateFromProgress(progress: Int): Float =
        (SPEECH_RATE_MIN + progress.coerceIn(0, SPEECH_RATE_STEP_COUNT) * SPEECH_RATE_STEP)
            .coerceIn(SPEECH_RATE_MIN, SPEECH_RATE_MAX)

    fun speechRateToProgress(rate: Float): Int =
        ((normalizeSpeechRate(rate) - SPEECH_RATE_MIN) / SPEECH_RATE_STEP)
            .roundToInt()
            .coerceIn(0, SPEECH_RATE_STEP_COUNT)

    fun wasScreenCaptureAutoPrompted(context: Context): Boolean =
        context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_SCREEN_CAPTURE_AUTO_PROMPTED, false)

    fun setScreenCaptureAutoPrompted(context: Context, prompted: Boolean) {
        context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_SCREEN_CAPTURE_AUTO_PROMPTED, prompted)
            .apply()
    }

    fun wasNotificationPermissionPrompted(context: Context): Boolean =
        context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_NOTIFICATION_PERMISSION_PROMPTED, false)

    fun setNotificationPermissionPrompted(context: Context, prompted: Boolean) {
        context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_NOTIFICATION_PERMISSION_PROMPTED, prompted)
            .apply()
    }

    fun wasBatteryOptimizationRequestAttempted(context: Context): Boolean =
        context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_BATTERY_OPTIMIZATION_REQUEST_ATTEMPTED, false)

    fun setBatteryOptimizationRequestAttempted(context: Context, attempted: Boolean) {
        context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_BATTERY_OPTIMIZATION_REQUEST_ATTEMPTED, attempted)
            .apply()
    }

    private fun normalizeSpeechRate(rate: Float): Float {
        if (!rate.isFinite()) return DEFAULT_SPEECH_RATE
        val boundedRate = rate.coerceIn(SPEECH_RATE_MIN, SPEECH_RATE_MAX)
        val step = ((boundedRate - SPEECH_RATE_MIN) / SPEECH_RATE_STEP).roundToInt()
        return speechRateFromProgress(step)
    }

}
