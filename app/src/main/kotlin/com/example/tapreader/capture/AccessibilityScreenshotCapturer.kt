package com.example.tapreader.capture

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build

data class CapturedRoi(
    val bitmap: Bitmap,
    val focusX: Int,
    val focusY: Int,
)

/** API 24-safe facade; API 30 screenshot classes are isolated in a lazily used helper. */
class AccessibilityScreenshotCapturer(private val service: AccessibilityService) {
    enum class Failure { UNSUPPORTED, TIMEOUT, SCREENSHOT_FAILED, INVALID_BOUNDS }

    fun capture(
        bounds: Rect,
        packageName: String,
        focusX: Int?,
        focusY: Int?,
        callback: (CapturedRoi?, Failure?) -> Unit,
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            callback(null, Failure.UNSUPPORTED)
            return
        }
        if (bounds.isEmpty) {
            callback(null, Failure.INVALID_BOUNDS)
            return
        }
        Api30AccessibilityScreenshotCapturer(service)
            .capture(bounds, packageName, focusX, focusY, callback)
    }
}
