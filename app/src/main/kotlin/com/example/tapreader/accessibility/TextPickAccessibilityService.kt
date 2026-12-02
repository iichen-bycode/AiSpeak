package com.example.tapreader.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.TouchInteractionController
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.MotionEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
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

class TextPickAccessibilityService : AccessibilityService() {
    private var lastAcceptedClickAt = 0L
    private lateinit var speech: SpeechController
    private lateinit var screenshotCapturer: AccessibilityScreenshotCapturer
    private val serviceMainHandler = Handler(Looper.getMainLooper())
    private var touchInteractionController: TouchInteractionController? = null
    private var readerPreferences: SharedPreferences? = null
    private var preferenceListener: SharedPreferences.OnSharedPreferenceChangeListener? = null

    @Volatile
    private var recentTouchPoint: TouchPoint? = null

    private val touchCallback = object : TouchInteractionController.Callback {
        override fun onMotionEvent(event: MotionEvent) {
            if (event.actionMasked != MotionEvent.ACTION_DOWN || event.pointerCount == 0) return

            recentTouchPoint = TouchPoint(
                x = event.rawX.toInt(),
                y = event.rawY.toInt(),
                time = SystemClock.elapsedRealtime(),
            )

            // 【微信兼容注释】微信点击事件的 source/bounds 可能为空；先保存坐标，
            // 然后立即委托原手势给前台应用，避免改变普通点击和滚动行为。
            Log.i(TAG, "Touch down captured; requesting delegation")
            requestDelegation()
        }

        override fun onStateChanged(state: Int) {
            Log.i(TAG, "Touch interaction state=${TouchInteractionController.stateToString(state)}")
            if (state == TouchInteractionController.STATE_TOUCH_EXPLORING) {
                // Fallback for OEMs that transition to touch exploration before the
                // ACTION_DOWN callback is delivered. The current pointer interaction is
                // still active here, so hand it back to the app immediately.
                Log.w(TAG, "Touch exploration started without delegation; requesting recovery")
                requestDelegation()
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        Log.i(TAG, "Accessibility service connected; OCR enabled=${ReaderPrefs.isOcrEnabled(this)}")
        speech = SpeechController(this)
        screenshotCapturer = AccessibilityScreenshotCapturer(this)
        if (ReaderPrefs.isOcrEnabled(this)) OcrEngineProvider.warmUp(this)

        val prefs = getSharedPreferences(ReaderPrefs.FILE_NAME, MODE_PRIVATE)
        readerPreferences = prefs
        preferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == ReaderPrefs.KEY_OCR_ENABLED) {
                setCoordinateObserverEnabled(ReaderPrefs.isOcrEnabled(this))
            }
        }.also(prefs::registerOnSharedPreferenceChangeListener)
        setCoordinateObserverEnabled(ReaderPrefs.isOcrEnabled(this))
    }

    /** Coordinate capture is tied to the existing OCR switch; no separate user switch. */
    private fun setCoordinateObserverEnabled(enabled: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (!enabled) {
            releaseCoordinateObserver()
            Log.i(TAG, "OCR disabled; ordinary touch routing restored")
            return
        }
        if (touchInteractionController != null) return

        try {
            // 【微信兼容注释】先声明触摸探索能力，再获取并订阅控制器。
            // 部分 OEM 在能力标记应用前创建 controller 时不会把后续 MotionEvent
            // 回调接到该实例，结果是系统接管触摸但应用收不到转交回调。
            val info = serviceInfo
            info.flags = info.flags or AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE
            setServiceInfo(info)

            val controller = getTouchInteractionController(Display.DEFAULT_DISPLAY)
            // Passing null runs callbacks on the service main thread, so ACTION_DOWN
            // can be delegated immediately instead of waiting in a queued executor.
            controller.registerCallback(null, touchCallback)
            touchInteractionController = controller
            Log.i(
                TAG,
                "OCR coordinate fallback registered; controllerState=" +
                    TouchInteractionController.stateToString(controller.state),
            )
        } catch (error: RuntimeException) {
            Log.e(TAG, "Could not register OCR coordinate fallback", error)
            releaseCoordinateObserver()
            ReaderPrefs.setOcrEnabled(this, false)
            serviceMainHandler.post {
                Toast.makeText(this, "无法开启文字识别兜底", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun requestDelegation() {
        try {
            val controller = touchInteractionController ?: return
            controller.requestDelegating()
            Log.i(TAG, "Touch delegation requested")
        } catch (error: RuntimeException) {
            Log.e(TAG, "Could not pass the original touch to the app", error)
            ReaderPrefs.setOcrEnabled(this, false)
            releaseCoordinateObserver()
            serviceMainHandler.post {
                Toast.makeText(this, "触控兼容不可用，OCR 已关闭并恢复普通触控", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun releaseCoordinateObserver() {
        val controller = touchInteractionController
        touchInteractionController = null
        controller?.unregisterAllCallbacks()
        recentTouchPoint = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                val info = serviceInfo
                info.flags = info.flags and AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE.inv()
                setServiceInfo(info)
            } catch (_: RuntimeException) {
                // Service shutdown can race with this cleanup.
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType != AccessibilityEvent.TYPE_VIEW_CLICKED) return
        val targetPackage = event.packageName?.toString().orEmpty()
        if (targetPackage == packageName) return

        val now = SystemClock.elapsedRealtime()
        if (now - lastAcceptedClickAt < CLICK_COOLDOWN_MS) return
        lastAcceptedClickAt = now

        Log.i(TAG, "View click event package=$targetPackage, class=${event.className}")
        val touchPoint = takeRecentTouchPoint(now)
        val source = try {
            event.source
        } catch (_: RuntimeException) {
            null
        }
        if (source == null) {
            Log.w(TAG, "Click event has no source node; touchPointAvailable=${touchPoint != null}")
            if (touchPoint != null) {
                handleOcrFallback(boundsAroundTouch(touchPoint), targetPackage, touchPoint)
            } else {
                speech.speak(NO_TEXT)
            }
            return
        }

        try {
            handleClickedNode(source, targetPackage, touchPoint)
        } finally {
            recycleNode(source)
        }
    }

    private fun handleClickedNode(
        root: AccessibilityNodeInfo,
        targetPackage: String,
        touchPoint: TouchPoint?,
    ) {
        val metrics = resources.displayMetrics
        val screenBounds = Rect(0, 0, metrics.widthPixels, metrics.heightPixels)
        val collected = NodeTextCollector.collect(root, metrics.density, screenBounds)
        Log.i(
            TAG,
            "Node collection textPresent=${collected.text.isNotBlank()}, " +
                "bounds=${collected.bounds.flattenToString()}, touchPointAvailable=${touchPoint != null}, " +
                "package=$targetPackage",
        )
        if (collected.text.isNotBlank()) {
            // 【无障碍优先】有效节点文字直接播报，不启动 MediaProjection 或 OCR。
            speech.speak(collected.text)
            return
        }

        val bounds = when {
            !collected.bounds.isEmpty -> collected.bounds
            touchPoint != null -> boundsAroundTouch(touchPoint)
            else -> Rect()
        }
        handleOcrFallback(bounds, targetPackage, touchPoint)
    }

    private fun handleOcrFallback(bounds: Rect, targetPackage: String, touchPoint: TouchPoint?) {
        if (!ReaderPrefs.isOcrEnabled(this)) {
            Log.i(TAG, "No node text; OCR is disabled")
            speech.speak(NO_TEXT)
            return
        }
        if (bounds.isEmpty) {
            Log.w(TAG, "No node text, usable bounds, or recent touch point")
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

            // 【OCR 兜底分支】节点/父级 bounds 优先；微信边界缺失时用点击坐标裁剪。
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
            // Android 11+ avoids MediaProjection consent; API 33+ coordinates anchor the ROI when WeChat bounds are empty.
            val focusX = touchPoint?.x ?: bounds.centerX()
            val focusY = touchPoint?.y ?: bounds.centerY()
            screenshotCapturer.capture(bounds, targetPackage, focusX, focusY) { region, failure ->
                onCaptured(region, failure?.name)
            }
            true
        } else {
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

    private fun takeRecentTouchPoint(now: Long): TouchPoint? {
        val candidate = recentTouchPoint ?: return null
        recentTouchPoint = null
        if (now - candidate.time > MAX_TOUCH_TO_CLICK_AGE_MS) return null
        return candidate
    }

    private fun boundsAroundTouch(point: TouchPoint): Rect {
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        (getSystemService(WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(metrics)
        val width = metrics.widthPixels.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val height = metrics.heightPixels.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
        if (width <= 0 || height <= 0) return Rect()

        val x = point.x.coerceIn(0, width - 1)
        val y = point.y.coerceIn(0, height - 1)
        val halfWidth = (width * 0.40f).toInt().coerceAtLeast(1)
        val halfHeight = (90f * metrics.density).toInt().coerceAtLeast(1)
        return Rect(
            (x - halfWidth).coerceAtLeast(0),
            (y - halfHeight).coerceAtLeast(0),
            (x + halfWidth).coerceAtMost(width),
            (y + halfHeight).coerceAtMost(height),
        )
    }

    override fun onInterrupt() {
        if (::speech.isInitialized) speech.stop()
    }

    override fun onDestroy() {
        preferenceListener?.let { listener -> readerPreferences?.unregisterOnSharedPreferenceChangeListener(listener) }
        preferenceListener = null
        readerPreferences = null
        releaseCoordinateObserver()
        if (::speech.isInitialized) speech.shutdown()
        OcrEngineProvider.release()
        stopService(Intent(this, ScreenCaptureService::class.java))
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun recycleNode(node: AccessibilityNodeInfo) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) node.recycle()
    }

    private data class TouchPoint(
        val x: Int,
        val y: Int,
        val time: Long,
    )

    companion object {
        private const val TAG = "TapReaderAccessibility"
        private const val CLICK_COOLDOWN_MS = 300L
        private const val MAX_TOUCH_TO_CLICK_AGE_MS = 1_500L
        private const val NO_TEXT = "没有识别到文字"
        private const val NO_FALLBACK = "无法开启文字识别兜底"
    }
}
