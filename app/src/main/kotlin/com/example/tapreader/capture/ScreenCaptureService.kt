package com.example.tapreader.capture

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import com.example.tapreader.MainActivity
import com.example.tapreader.R
import com.example.tapreader.core.ReaderPrefs
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

/**
 * Holds the user-approved MediaProjection session for Android 7–10 OCR.
 * Captured pixels are never written to disk.
 */
class ScreenCaptureService : Service() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingLock = Any()
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var imageThread: HandlerThread? = null
    private var imageHandler: Handler? = null
    private var screenWidth = 0
    private var screenHeight = 0
    private var densityDpi = 0
    private var stopping = false
    private var pendingCapture: PendingCapture? = null
    private var captureScheduled = false

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                ReaderPrefs.setOcrEnabled(this@ScreenCaptureService, false)
            }
            failPendingCapture(permissionRevoked = true)
            releaseProjectionResources(stopProjection = false)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun onCreate() {
        super.onCreate()
        synchronized(ScreenCaptureService::class.java) {
            current = this
        }
        Log.i(TAG, "Capture service created")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                    ReaderPrefs.setOcrEnabled(this, false)
                }
                releaseProjectionResources(stopProjection = true)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(startId)
            }

            ACTION_START -> startProjectionSession(intent)
            else -> {
                stopSelf(startId)
            }
        }
        return START_NOT_STICKY
    }

    private fun startProjectionSession(intent: Intent) {
        if (projection != null) return

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        val resultData = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }
        if (resultCode == 0 || resultData == null) {
            Log.e(TAG, "Capture service received missing permission result")
            ReaderPrefs.setOcrEnabled(this, false)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }

        try {
            startCaptureForeground()
            val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projection = manager.getMediaProjection(resultCode, resultData)
            val activeProjection = projection ?: error("MediaProjection was not created")
            Log.i(TAG, "MediaProjection created")
            activeProjection.registerCallback(projectionCallback, mainHandler)
            createVirtualDisplay(activeProjection)
            Log.i(TAG, "Virtual display created; size=${screenWidth}x$screenHeight, densityDpi=$densityDpi")
        } catch (error: SecurityException) {
            Log.e(TAG, "MediaProjection startup rejected by platform", error)
            ReaderPrefs.setOcrEnabled(this, false)
            releaseProjectionResources(stopProjection = true)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        } catch (error: RuntimeException) {
            Log.e(TAG, "MediaProjection startup failed", error)
            ReaderPrefs.setOcrEnabled(this, false)
            releaseProjectionResources(stopProjection = true)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun startCaptureForeground() {
        createNotificationChannel()
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle(getString(R.string.capture_notification_title))
            .setContentText(getString(R.string.capture_notification_text))
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setContentIntent(
                PendingIntent.getActivity(
                    this,
                    1,
                    Intent(this, MainActivity::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            )
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.capture_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        )
        manager.createNotificationChannel(channel)
    }

    private fun createVirtualDisplay(activeProjection: MediaProjection) {
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        (getSystemService(Context.WINDOW_SERVICE) as WindowManager)
            .defaultDisplay
            .getRealMetrics(metrics)

        screenWidth = metrics.widthPixels
        screenHeight = metrics.heightPixels
        densityDpi = metrics.densityDpi
        if (screenWidth <= 0 || screenHeight <= 0) error("Invalid display size")

        imageThread = HandlerThread("tap-reader-screen-capture").also { it.start() }
        imageHandler = Handler(imageThread!!.looper)
        imageReader = ImageReader.newInstance(
            screenWidth,
            screenHeight,
            PixelFormat.RGBA_8888,
            2,
        ).also { reader ->
            reader.setOnImageAvailableListener({ source -> onFrameAvailable(source) }, imageHandler)
        }

        virtualDisplay = activeProjection.createVirtualDisplay(
            "TapTextReader",
            screenWidth,
            screenHeight,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            null,
            null,
            imageHandler,
        )
    }

    private fun onFrameAvailable(source: ImageReader) {
        val image = try {
            source.acquireLatestImage()
        } catch (_: RuntimeException) {
            null
        } ?: return

        val request = synchronized(pendingLock) {
            pendingCapture
        }
        if (request == null || !request.armed) {
            image.close()
            if (request == null) virtualDisplay?.setSurface(null)
            return
        }
        synchronized(pendingLock) {
            if (pendingCapture === request) pendingCapture = null
        }
        virtualDisplay?.setSurface(null)

        request.timeout?.let(mainHandler::removeCallbacks)
        if (!request.finished.compareAndSet(false, true)) {
            image.close()
            return
        }

        val bitmap = try {
            cropFrame(image, request.bounds, request.packageName)
        } catch (_: Exception) {
            null
        } finally {
            image.close()
        }
        mainHandler.post {
            request.callback(
                bitmap,
                if (bitmap == null) CaptureFailure.NO_FRAME else null,
            )
        }
    }

    private fun cropFrame(image: Image, target: Rect, targetPackage: String): Bitmap? {
        val plane = image.planes.firstOrNull() ?: return null
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        if (pixelStride != 4 || rowStride < image.width * pixelStride) {
            throw IllegalArgumentException("Unexpected RGBA image plane layout")
        }

        val scaleX = image.width.toFloat() / screenWidth.coerceAtLeast(1)
        val scaleY = image.height.toFloat() / screenHeight.coerceAtLeast(1)
        val roi = buildRoi(target, targetPackage)
        if (roi.isEmpty) throw IllegalArgumentException("Empty screenshot region")
        val left = (roi.left * scaleX).toInt().coerceIn(0, image.width - 1)
        val top = (roi.top * scaleY).toInt().coerceIn(0, image.height - 1)
        val right = (roi.right * scaleX).toInt().coerceIn(left + 1, image.width)
        val bottom = (roi.bottom * scaleY).toInt().coerceIn(top + 1, image.height)
        val width = right - left
        val height = bottom - top
        val rowBytes = width * pixelStride
        val bufferSize = rowBytes.toLong() * height
        if (bufferSize > Int.MAX_VALUE) throw IllegalArgumentException("ROI buffer is too large")

        // Copy only ROI rows from Image.Plane. The previous path allocated a full-screen
        // bitmap before cropping; this keeps temporary pixel memory proportional to ROI.
        val source = plane.buffer
        val roiPixels = ByteBuffer.allocate(bufferSize.toInt())
        for (row in top until bottom) {
            val rowStart = row * rowStride + left * pixelStride
            val rowEnd = rowStart + rowBytes
            if (rowEnd > source.limit()) throw IllegalArgumentException("ROI exceeds image plane")
            val rowBuffer = source.duplicate().apply {
                position(rowStart)
                limit(rowEnd)
            }
            roiPixels.put(rowBuffer)
        }
        roiPixels.flip()

        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { crop ->
            crop.copyPixelsFromBuffer(roiPixels)
        }
    }

    private fun buildRoi(target: Rect, targetPackage: String): Rect {
        val bounds = Rect(target)
        if (!bounds.intersect(0, 0, screenWidth, screenHeight)) return Rect()

        val margin = (8 * resources.displayMetrics.density).toInt()
        bounds.inset(-margin, -margin)
        bounds.intersect(0, 0, screenWidth, screenHeight)

        // 【微信兼容注释】点击目标的子视图通常已经对应左/右消息气泡；
        // 当微信只给出较宽的消息容器时，限制 ROI 宽高，避免把整屏送入 OCR。
        val maxWidthRatio = if (targetPackage == WECHAT_PACKAGE) 0.82f else 0.88f
        val maxWidth = (screenWidth * maxWidthRatio).toInt().coerceAtLeast(1)
        val maxHeight = (screenHeight * 0.34f).toInt().coerceAtLeast(1)
        if (bounds.width() > maxWidth) {
            val centerX = bounds.centerX()
            val leftAlignedWeChat = targetPackage == WECHAT_PACKAGE &&
                centerX < screenWidth * 0.42f
            val rightAlignedWeChat = targetPackage == WECHAT_PACKAGE &&
                centerX > screenWidth * 0.58f
            bounds.left = when {
                leftAlignedWeChat -> bounds.left
                rightAlignedWeChat -> bounds.right - maxWidth
                else -> centerX - maxWidth / 2
            }.coerceAtLeast(0)
            bounds.right = min(screenWidth, bounds.left + maxWidth)
            bounds.left = (bounds.right - maxWidth).coerceAtLeast(0)
        }
        if (bounds.height() > maxHeight) {
            val centerY = bounds.centerY()
            bounds.top = (centerY - maxHeight / 2).coerceAtLeast(0)
            bounds.bottom = min(screenHeight, bounds.top + maxHeight)
            bounds.top = (bounds.bottom - maxHeight).coerceAtLeast(0)
        }
        return bounds
    }

    private fun requestCapture(
        bounds: Rect,
        packageName: String,
        callback: (Bitmap?, CaptureFailure?) -> Unit,
    ): Boolean {
        if (projection == null || imageHandler == null || stopping) {
            Log.w(TAG, "Capture request rejected; projectionReady=${projection != null}, imageThreadReady=${imageHandler != null}, stopping=$stopping")
            return false
        }

        val request = PendingCapture(Rect(bounds), packageName, callback)
        synchronized(pendingLock) {
            if (pendingCapture != null || captureScheduled) return false
            captureScheduled = true
            pendingCapture = request
        }

        request.timeout = Runnable {
            val wasPending = synchronized(pendingLock) {
                if (pendingCapture === request) {
                    pendingCapture = null
                    captureScheduled = false
                    true
                } else {
                    false
                }
            }
            if (wasPending && request.finished.compareAndSet(false, true)) {
                Log.w(TAG, "Timed out waiting for screenshot frame")
                imageHandler?.post { virtualDisplay?.setSurface(null) }
                callback(null, CaptureFailure.NO_FRAME)
            }
        }.also { mainHandler.postDelayed(it, CAPTURE_TIMEOUT_MS) }

        imageHandler?.post {
            // Discard any frame left from an earlier request before arming this one.
            while (true) {
                val stale = try {
                    imageReader?.acquireLatestImage()
                } catch (_: RuntimeException) {
                    null
                } ?: break
                stale.close()
            }
            val armed = synchronized(pendingLock) {
                if (pendingCapture === request) {
                    request.armed = true
                    captureScheduled = false
                    true
                } else {
                    false
                }
            }
            if (armed) virtualDisplay?.setSurface(imageReader?.surface)
        } ?: run {
            synchronized(pendingLock) {
                if (pendingCapture === request) {
                    pendingCapture = null
                    captureScheduled = false
                }
            }
            request.timeout?.let(mainHandler::removeCallbacks)
            request.finished.set(true)
            return false
        }
        return true
    }

    private fun failPendingCapture(permissionRevoked: Boolean = false) {
        val request = synchronized(pendingLock) {
            pendingCapture.also {
                pendingCapture = null
                captureScheduled = false
            }
        } ?: return
        request.timeout?.let(mainHandler::removeCallbacks)
        if (request.finished.compareAndSet(false, true)) {
            request.callback(
                null,
                if (permissionRevoked) CaptureFailure.PERMISSION_REVOKED else CaptureFailure.NO_FRAME,
            )
        }
    }

    private fun releaseProjectionResources(stopProjection: Boolean) {
        if (stopping) return
        stopping = true
        failPendingCapture()
        imageReader?.setOnImageAvailableListener(null, null)
        virtualDisplay?.setSurface(null)
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.close()
        imageReader = null
        imageThread?.quitSafely()
        imageThread = null
        imageHandler = null

        val oldProjection = projection
        projection = null
        if (stopProjection) {
            try {
                oldProjection?.stop()
            } catch (_: RuntimeException) {
                // Projection may already have been stopped by the system.
            }
        }
        synchronized(ScreenCaptureService::class.java) {
            if (current === this) current = null
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        Log.i(TAG, "Capture service destroyed")
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            ReaderPrefs.setOcrEnabled(this, false)
        }
        releaseProjectionResources(stopProjection = true)
        synchronized(ScreenCaptureService::class.java) {
            if (current === this) current = null
        }
        super.onDestroy()
    }

    private data class PendingCapture(
        val bounds: Rect,
        val packageName: String,
        val callback: (Bitmap?, CaptureFailure?) -> Unit,
        val finished: AtomicBoolean = AtomicBoolean(false),
        var timeout: Runnable? = null,
        @Volatile var armed: Boolean = false,
    )

    enum class CaptureFailure {
        NO_FRAME,
        PERMISSION_REVOKED,
    }

    companion object {
        const val ACTION_START = "com.example.tapreader.action.START_CAPTURE"
        const val ACTION_STOP = "com.example.tapreader.action.STOP_CAPTURE"
        const val EXTRA_RESULT_CODE = "projection_result_code"
        const val EXTRA_RESULT_DATA = "projection_result_data"
        private const val CHANNEL_ID = "tap_reader_capture"
        private const val NOTIFICATION_ID = 1401
        private const val TAG = "TapReaderCapture"
        private const val CAPTURE_TIMEOUT_MS = 1_000L
        private const val WECHAT_PACKAGE = "com.tencent.mm"

        @Volatile private var current: ScreenCaptureService? = null

        fun capture(
            bounds: Rect,
            packageName: String,
            callback: (Bitmap?, CaptureFailure?) -> Unit,
        ): Boolean {
            val service = current ?: return false
            return service.requestCapture(Rect(bounds), packageName, callback)
        }

        fun isSessionActive(): Boolean = current?.let {
            it.projection != null && it.imageHandler != null && !it.stopping
        } == true
    }
}
