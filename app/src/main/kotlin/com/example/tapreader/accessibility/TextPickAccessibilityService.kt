package com.example.tapreader.accessibility

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.example.tapreader.capture.AccessibilityScreenshotCapturer
import com.example.tapreader.capture.ScreenCaptureService
import com.example.tapreader.core.ReaderPrefs
import com.example.tapreader.ocr.OcrEngineProvider
import com.example.tapreader.ocr.OcrTextCleaner
import com.example.tapreader.tts.SpeechController
import java.util.concurrent.atomic.AtomicBoolean

class TextPickAccessibilityService : AccessibilityService() {
    private var lastAcceptedClickAt = 0L
    private lateinit var speech: SpeechController
    private lateinit var screenshotCapturer: AccessibilityScreenshotCapturer

    override fun onServiceConnected() {
        super.onServiceConnected()
        speech = SpeechController(this)
        screenshotCapturer = AccessibilityScreenshotCapturer(this)
        if (ReaderPrefs.isOcrEnabled(this)) OcrEngineProvider.warmUp(this)
        Log.i(TAG, "Accessibility service connected; API=${Build.VERSION.SDK_INT}")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType != AccessibilityEvent.TYPE_VIEW_CLICKED) return
        val targetPackage = event.packageName?.toString().orEmpty()
        if (targetPackage == packageName) return

        val now = SystemClock.elapsedRealtime()
        if (now - lastAcceptedClickAt < CLICK_COOLDOWN_MS) return
        lastAcceptedClickAt = now

        val source = try {
            event.source
        } catch (_: RuntimeException) {
            null
        }
        if (source == null) {
            Log.w(TAG, "Click event has no source node; package=$targetPackage")
            speech.speak(NO_TEXT)
            return
        }
        try {
            handleClickedNode(source, targetPackage)
        } finally {
            recycleNode(source)
        }
    }

    private fun handleClickedNode(root: AccessibilityNodeInfo, targetPackage: String) {
        val metrics = resources.displayMetrics
        val screenBounds = Rect(0, 0, metrics.widthPixels, metrics.heightPixels)
        val collected = NodeTextCollector.collect(root, metrics.density, screenBounds)
        Log.i(
            TAG,
            "Node collection textPresent=${collected.text.isNotBlank()}, " +
                "bounds=${collected.bounds.flattenToString()}, package=$targetPackage",
        )
        if (collected.text.isNotBlank()) {
            // 【无障碍优先】有效节点文字直接播报，不截屏、不运行 OCR。
            speech.speak(collected.text)
            return
        }

        // 【OCR 兜底分支】所有支持版本均走本机 Tesseract；截图 API 随系统版本选择。
        if (!ReaderPrefs.isOcrEnabled(this)) {
            Log.i(TAG, "No node text; OCR is disabled")
            speech.speak(NO_TEXT)
            return
        }
        if (collected.bounds.isEmpty) {
            // 【微信兼容注释】部分新版微信消息节点及父级 bounds 都是 0；没有可靠 ROI 锚点时不读整屏。
            Log.w(TAG, "No node text and no usable screen bounds; package=$targetPackage")
            speech.speak(NO_TEXT)
            return
        }

        val ocr = OcrEngineProvider.get(this)
        ocr.warmUp()
        val callbackSent = AtomicBoolean(false)
        val captureStartedAt = SystemClock.elapsedRealtime()
        val onCaptured: (Bitmap?, String?) -> Unit = captured@ { bitmap, failure ->
            if (bitmap == null) {
                Log.w(
                    TAG,
                    "Screenshot returned no ROI; failure=$failure, " +
                        "elapsedMs=${SystemClock.elapsedRealtime() - captureStartedAt}",
                )
                if (callbackSent.compareAndSet(false, true)) {
                    speech.speak(if (failure == "PERMISSION_REVOKED") NO_FALLBACK else NO_TEXT)
                }
                return@captured
            }
            if (callbackSent.get()) {
                bitmap.recycle()
                return@captured
            } else {
                Log.i(
                    TAG,
                    "Screenshot ROI ${bitmap.width}x${bitmap.height}; " +
                        "elapsedMs=${SystemClock.elapsedRealtime() - captureStartedAt}",
                )
                val ocrStartedAt = SystemClock.elapsedRealtime()
                ocr.recognize(bitmap) { result ->
                    if (!callbackSent.compareAndSet(false, true)) return@recognize
                    val cleaned = OcrTextCleaner.clean(result.orEmpty())
                    Log.i(
                        TAG,
                        "OCR completed; recognizedTextPresent=${cleaned.isNotBlank()}, " +
                            "length=${cleaned.length}, elapsedMs=${SystemClock.elapsedRealtime() - ocrStartedAt}",
                    )
                    speech.speak(cleaned.ifBlank { NO_TEXT })
                }
            }
        }
        val captureAccepted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // Android 11+ uses the AccessibilityService screenshot API and needs no MediaProjection prompt.
            screenshotCapturer.capture(collected.bounds, targetPackage) { bitmap, failure ->
                onCaptured(bitmap, failure?.name)
            }
            true
        } else {
            // Android 7–10 use the user's explicitly approved MediaProjection session.
            ScreenCaptureService.capture(collected.bounds, targetPackage) { bitmap, failure ->
                onCaptured(bitmap, failure?.name)
            }
        }
        if (!captureAccepted && callbackSent.compareAndSet(false, true)) {
            Log.w(TAG, "Screenshot request rejected; capture service is not ready")
            speech.speak(NO_FALLBACK)
        }
    }

    override fun onInterrupt() {
        if (::speech.isInitialized) speech.stop()
    }

    override fun onDestroy() {
        if (::speech.isInitialized) speech.shutdown()
        OcrEngineProvider.release()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            stopService(android.content.Intent(this, ScreenCaptureService::class.java))
        }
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
