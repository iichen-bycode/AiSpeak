package com.example.tapreader.accessibility

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.example.tapreader.capture.AccessibilityScreenshotCapturer
import com.example.tapreader.capture.CapturedRoi
import com.example.tapreader.capture.ScreenCaptureService
import com.example.tapreader.core.ReaderPrefs
import com.example.tapreader.ocr.OcrEngineProvider
import com.example.tapreader.ocr.OcrResult
import com.example.tapreader.ocr.OcrTextLine
import com.example.tapreader.ocr.OcrTextCleaner
import com.example.tapreader.tts.SpeechController
import java.util.concurrent.atomic.AtomicBoolean

class TapReaderAccessibilityService : AccessibilityService() {
    private var lastAcceptedClickAt = 0L
    private lateinit var speech: SpeechController
    private lateinit var screenshotCapturer: AccessibilityScreenshotCapturer

    override fun onServiceConnected() {
        super.onServiceConnected()
        Log.i(TAG, "Accessibility service connected; OCR enabled=${ReaderPrefs.isOcrEnabled(this)}")
        speech = SpeechController(this)
        screenshotCapturer = AccessibilityScreenshotCapturer(this)
        if (ReaderPrefs.isOcrEnabled(this)) OcrEngineProvider.warmUp(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType != AccessibilityEvent.TYPE_VIEW_CLICKED) return
        val targetPackage = event.packageName?.toString().orEmpty()
        if (targetPackage == packageName) return

        val now = SystemClock.elapsedRealtime()
        if (now - lastAcceptedClickAt < CLICK_COOLDOWN_MS) return
        lastAcceptedClickAt = now

        Log.i(TAG, "View click event package=$targetPackage, class=${event.className}")
        val eventText = event.text.map { it?.toString().orEmpty() }
        val eventContentDescription = event.contentDescription?.toString()
        val source = try {
            event.source
        } catch (_: RuntimeException) {
            null
        }
        if (source == null) {
            val fallbackText = NodeTextCollector.collectEventText(eventText, eventContentDescription)
            if (fallbackText.isNotBlank()) {
                Log.i(TAG, "Click event supplied accessible text without a source node")
                speech.speak(fallbackText)
            } else {
                Log.w(TAG, "Click event has no source node or accessible event text")
                speech.speak(NO_TEXT)
            }
            return
        }

        try {
            handleClickedNode(source, targetPackage, eventText, eventContentDescription)
        } finally {
            recycleNode(source)
        }
    }

    private fun handleClickedNode(
        root: AccessibilityNodeInfo,
        targetPackage: String,
        eventText: List<String>,
        eventContentDescription: String?,
    ) {
        val metrics = resources.displayMetrics
        val screenBounds = Rect(0, 0, metrics.widthPixels, metrics.heightPixels)
        val collected = NodeTextCollector.collect(
            root = root,
            density = metrics.density,
            screenBounds = screenBounds,
            eventText = eventText,
            eventContentDescription = eventContentDescription,
        )
        Log.i(
            TAG,
            "Node collection textPresent=${collected.text.isNotBlank()}, " +
                "textSource=${collected.textSource}, bounds=${collected.bounds.flattenToString()}, " +
                "sourceClass=${root.className}, childCount=${root.childCount}, package=$targetPackage",
        )
        if (collected.text.isNotBlank()) {
            // 【无障碍优先】有效节点文字直接播报，不启动 MediaProjection 或 OCR。
            speech.speak(collected.text)
            return
        }

        handleOcrFallback(collected.bounds, targetPackage)
    }

    private fun handleOcrFallback(bounds: Rect, targetPackage: String) {
        if (!ReaderPrefs.isOcrEnabled(this)) {
            Log.i(TAG, "No node text; OCR is disabled")
            speech.speak(NO_TEXT)
            return
        }
        if (bounds.isEmpty) {
            // Some custom-drawn views expose neither text nor geometry, including some WeChat rows.
            // Do not enable touch exploration or intercept touch input just to guess an OCR region.
            Log.w(TAG, "No node text and no usable screen bounds; cannot determine a safe OCR region")
            speech.speak(NO_TEXT)
            return
        }

        val ocr = OcrEngineProvider.get(this)
        ocr.warmUp()
        val callbackSent = AtomicBoolean(false)
        val captureStartedAt = SystemClock.elapsedRealtime()
        val onCaptured: (CapturedRoi?, String?) -> Unit = captured@ { region, failure ->
            if (region == null) {
                Log.w(
                    TAG,
                    "Screenshot returned no bitmap; failure=$failure, " +
                        "elapsedMs=${SystemClock.elapsedRealtime() - captureStartedAt}",
                )
                if (callbackSent.compareAndSet(false, true)) {
                    val message = if (failure == ScreenCaptureService.CaptureFailure.PERMISSION_REVOKED.name) {
                        NO_FALLBACK
                    } else {
                        NO_TEXT
                    }
                    speech.speak(message)
                }
                return@captured
            }
            val bitmap = region.bitmap
            Log.i(
                TAG,
                "Screenshot returned ROI ${bitmap.width}x${bitmap.height}; " +
                    "elapsedMs=${SystemClock.elapsedRealtime() - captureStartedAt}",
            )
            if (callbackSent.get()) {
                bitmap.recycle()
                return@captured
            }

            // 【OCR 兜底分支】仅使用节点/父级 bounds 裁剪；不接管系统触摸坐标。
            val ocrStartedAt = SystemClock.elapsedRealtime()
            ocr.recognize(bitmap) { result ->
                if (!callbackSent.compareAndSet(false, true)) return@recognize
                val cleaned = selectTextAtFocus(result, region.focusX, region.focusY)
                Log.i(
                    TAG,
                    "OCR completed; recognizedTextPresent=${cleaned.isNotBlank()}, " +
                        "length=${cleaned.length}, focusedLineCount=${result?.lines?.size ?: 0}, " +
                        "elapsedMs=${SystemClock.elapsedRealtime() - ocrStartedAt}",
                )
                speech.speak(cleaned.ifBlank { NO_TEXT })
            }
        }
        val captureAccepted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // Android 11+ uses the AccessibilityService screenshot capability; no MediaProjection dialog.
            screenshotCapturer.capture(bounds, targetPackage, bounds.centerX(), bounds.centerY()) { region, failure ->
                onCaptured(region, failure?.name)
            }
            true
        } else {
            // Android 7–10 need the user's MediaProjection grant for a screen frame.
            ScreenCaptureService.capture(bounds, targetPackage) { bitmap, failure ->
                val region = bitmap?.let { CapturedRoi(it, it.width / 2, it.height / 2) }
                onCaptured(region, failure?.name)
            }
        }

        if (!captureAccepted && callbackSent.compareAndSet(false, true)) {
            Log.w(TAG, "Screenshot request was rejected; capture service is not ready")
            speech.speak(NO_FALLBACK)
        }
    }

    private fun selectTextAtFocus(result: OcrResult?, focusX: Int, focusY: Int): String {
        if (result == null) return ""
        if (result.lines.isEmpty()) {
            val fallback = OcrTextCleaner.clean(result.text)
            return fallback.takeIf { it.lineSequence().count(String::isNotBlank) == 1 }.orEmpty()
        }

        val candidates = result.lines.mapIndexedNotNull { index, line ->
            val text = OcrTextCleaner.clean(line.text).replace('\n', ' ').trim()
            if (text.isBlank() || line.bounds.isEmpty) null else IndexedOcrLine(index, line, text)
        }
        if (candidates.isEmpty()) return ""

        // OCR may see several bubbles in the surrounding ROI. Anchor on the line
        // geometrically closest to the original tap instead of reading the full crop.
        val anchor = candidates.minByOrNull { distanceToRect(focusX, focusY, it.line.bounds) } ?: return ""
        val anchorDistance = distanceToRect(focusX, focusY, anchor.line.bounds)
        val maxDistance = maxOf(42f, minOf(anchor.line.bounds.height() * 1.6f, result.imageHeight * 0.22f))
        if (anchorDistance > maxDistance) return ""

        val sorted = candidates.sortedWith(
            compareBy<IndexedOcrLine> { it.line.bounds.top }.thenBy { it.line.bounds.left }
        )
        val anchorPosition = sorted.indexOfFirst { it.index == anchor.index }
        if (anchorPosition < 0) return anchor.text

        var first = anchorPosition
        while (first > 0 && areWrappedLines(sorted[first - 1].line, sorted[first].line, result.imageWidth)) first--
        var last = anchorPosition
        while (last < sorted.lastIndex && areWrappedLines(sorted[last].line, sorted[last + 1].line, result.imageWidth)) last++

        return OcrTextCleaner.clean(sorted.subList(first, last + 1).joinToString("\n") { it.text })
    }

    private fun areWrappedLines(previous: OcrTextLine, next: OcrTextLine, imageWidth: Int): Boolean {
        if (previous.paragraphIndex != next.paragraphIndex) return false
        val verticalGap = next.bounds.top - previous.bounds.bottom
        val maxVerticalGap = maxOf(14, (maxOf(previous.bounds.height(), next.bounds.height()) * 1.25f).toInt())
        if (verticalGap < 0 || verticalGap > maxVerticalGap) return false

        val horizontalGap = maxOf(
            0,
            maxOf(previous.bounds.left, next.bounds.left) - minOf(previous.bounds.right, next.bounds.right),
        )
        val leftAlignmentDelta = kotlin.math.abs(previous.bounds.left - next.bounds.left)
        return horizontalGap <= maxOf(28, imageWidth / 18) && leftAlignmentDelta <= imageWidth / 6
    }

    private fun distanceToRect(x: Int, y: Int, rect: Rect): Float {
        val dx = when {
            x < rect.left -> (rect.left - x).toFloat()
            x > rect.right -> (x - rect.right).toFloat()
            else -> 0f
        }
        val dy = when {
            y < rect.top -> (rect.top - y).toFloat()
            y > rect.bottom -> (y - rect.bottom).toFloat()
            else -> 0f
        }
        return kotlin.math.sqrt(dx * dx + dy * dy)
    }

    private data class IndexedOcrLine(val index: Int, val line: OcrTextLine, val text: String)

    override fun onInterrupt() {
        if (::speech.isInitialized) speech.stop()
    }

    override fun onDestroy() {
        if (::speech.isInitialized) speech.shutdown()
        OcrEngineProvider.release()
        stopService(Intent(this, ScreenCaptureService::class.java))
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun recycleNode(node: AccessibilityNodeInfo) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) node.recycle()
    }

    companion object {
        private const val TAG = "TapReaderAccessibility"
        private const val CLICK_COOLDOWN_MS = 300L
        private const val NO_TEXT = "没有识别到文字"
        private const val NO_FALLBACK = "无法开启文字识别兜底"
    }
}
