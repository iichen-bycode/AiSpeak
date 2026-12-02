package com.example.tapreader.capture

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.hardware.HardwareBuffer
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.WindowManager
import androidx.annotation.RequiresApi
import com.example.tapreader.capture.AccessibilityScreenshotCapturer.Failure
import java.util.concurrent.atomic.AtomicBoolean

/** Only instantiated on API 30+, which is when AccessibilityService screenshot support exists. */
@RequiresApi(Build.VERSION_CODES.R)
internal class Api30AccessibilityScreenshotCapturer(
    private val service: AccessibilityService,
) {
    fun capture(
        bounds: Rect,
        packageName: String,
        focusX: Int?,
        focusY: Int?,
        callback: (CapturedRoi?, Failure?) -> Unit,
    ) {
        val mainHandler = Handler(Looper.getMainLooper())
        val completed = AtomicBoolean(false)
        val timeout = Runnable {
            if (completed.compareAndSet(false, true)) callback(null, Failure.TIMEOUT)
        }
        fun finish(roi: CapturedRoi?, failure: Failure?) {
            if (completed.compareAndSet(false, true)) {
                mainHandler.removeCallbacks(timeout)
                callback(roi, failure)
            } else {
                roi?.bitmap?.recycle()
            }
        }
        mainHandler.postDelayed(timeout, SCREENSHOT_TIMEOUT_MS)

        try {
            service.takeScreenshot(
                Display.DEFAULT_DISPLAY,
                service.mainExecutor,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                        val buffer = result.hardwareBuffer
                        var screen: Bitmap? = null
                        var roi: CapturedRoi? = null
                        try {
                            screen = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                                ?: error("Could not wrap screenshot buffer")
                            roi = cropRoi(screen, bounds, packageName, focusX, focusY)
                        } catch (error: Exception) {
                            Log.w(TAG, "Could not crop accessibility screenshot", error)
                        } finally {
                            screen?.recycle()
                            closeBuffer(buffer)
                        }
                        finish(roi, if (roi == null) Failure.SCREENSHOT_FAILED else null)
                    }

                    override fun onFailure(errorCode: Int) {
                        Log.w(TAG, "Accessibility screenshot failed; errorCode=$errorCode")
                        finish(null, Failure.SCREENSHOT_FAILED)
                    }
                },
            )
        } catch (error: RuntimeException) {
            Log.w(TAG, "Accessibility screenshot request rejected", error)
            finish(null, Failure.SCREENSHOT_FAILED)
        }
    }

    private fun cropRoi(
        source: Bitmap,
        target: Rect,
        packageName: String,
        requestedFocusX: Int?,
        requestedFocusY: Int?,
    ): CapturedRoi {
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        (service.getSystemService(AccessibilityService.WINDOW_SERVICE) as WindowManager)
            .defaultDisplay.getRealMetrics(metrics)
        val logicalWidth = metrics.widthPixels.takeIf { it > 0 } ?: source.width
        val logicalHeight = metrics.heightPixels.takeIf { it > 0 } ?: source.height
        val scaleX = source.width.toFloat() / logicalWidth
        val scaleY = source.height.toFloat() / logicalHeight

        val roi = buildRoi(Rect(target), logicalWidth, logicalHeight, packageName)
        check(!roi.isEmpty) { "Target bounds do not intersect the display" }
        val left = (roi.left * scaleX).toInt().coerceIn(0, source.width - 1)
        val top = (roi.top * scaleY).toInt().coerceIn(0, source.height - 1)
        val right = (roi.right * scaleX).toInt().coerceIn(left + 1, source.width)
        val bottom = (roi.bottom * scaleY).toInt().coerceIn(top + 1, source.height)
        val sourceRect = Rect(left, top, right, bottom)
        val focusScreenX = requestedFocusX ?: target.centerX()
        val focusScreenY = requestedFocusY ?: target.centerY()
        val localFocusX = ((focusScreenX * scaleX).toInt() - left).coerceIn(0, sourceRect.width() - 1)
        val localFocusY = ((focusScreenY * scaleY).toInt() - top).coerceIn(0, sourceRect.height() - 1)
        val cropped = Bitmap.createBitmap(sourceRect.width(), sourceRect.height(), Bitmap.Config.ARGB_8888)
        // ScreenshotResult wraps a HARDWARE bitmap. Software Canvas cannot draw it directly;
        // copy to a temporary software bitmap, draw only the selected ROI, then release it.
        val softwareSource = source.copy(Bitmap.Config.ARGB_8888, false)
            ?: error("Could not copy hardware screenshot to software bitmap")
        try {
            Canvas(cropped).drawBitmap(
                softwareSource,
                sourceRect,
                Rect(0, 0, cropped.width, cropped.height),
                null,
            )
        } catch (error: Exception) {
            cropped.recycle()
            throw error
        } finally {
            softwareSource.recycle()
        }
        return CapturedRoi(cropped, localFocusX, localFocusY)
    }

    private fun buildRoi(bounds: Rect, screenWidth: Int, screenHeight: Int, packageName: String): Rect {
        if (!bounds.intersect(0, 0, screenWidth, screenHeight)) return Rect()
        val margin = (8 * service.resources.displayMetrics.density).toInt()
        bounds.inset(-margin, -margin)
        bounds.intersect(0, 0, screenWidth, screenHeight)

        // 【微信兼容注释】消息子视图通常对应气泡；限制宽高可减少头像、时间戳和相邻消息进入 OCR。
        val isWeChat = packageName == WECHAT_PACKAGE
        val maxWidth = (screenWidth * if (isWeChat) 0.82f else 0.88f).toInt().coerceAtLeast(1)
        val maxHeight = (screenHeight * 0.34f).toInt().coerceAtLeast(1)
        if (bounds.width() > maxWidth) {
            val centerX = bounds.centerX()
            val left = when {
                isWeChat && centerX < screenWidth * 0.42f -> bounds.left
                isWeChat && centerX > screenWidth * 0.58f -> bounds.right - maxWidth
                else -> centerX - maxWidth / 2
            }.coerceIn(0, screenWidth - maxWidth)
            bounds.set(left, bounds.top, left + maxWidth, bounds.bottom)
        }
        if (bounds.height() > maxHeight) {
            val top = (bounds.centerY() - maxHeight / 2).coerceIn(0, screenHeight - maxHeight)
            bounds.set(bounds.left, top, bounds.right, top + maxHeight)
        }
        return bounds
    }

    private fun closeBuffer(buffer: HardwareBuffer) {
        try {
            buffer.close()
        } catch (_: RuntimeException) {
            // The platform may already have released a failed screenshot buffer.
        }
    }

    companion object {
        private const val TAG = "TapReaderScreenshot"
        private const val SCREENSHOT_TIMEOUT_MS = 1_000L
        private const val WECHAT_PACKAGE = "com.tencent.mm"
    }
}
