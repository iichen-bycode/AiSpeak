package com.example.tapreader.ocr

import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import com.googlecode.tesseract.android.TessBaseAPI
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Serializes the native Tesseract API on one worker. Input bitmaps are always
 * recycled after recognition finishes; timed-out results are ignored.
 */
class TesseractOcrEngine(context: Context) {
    private val appContext = context.applicationContext
    private val worker: ExecutorService = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var tessBaseApi: TessBaseAPI? = null
    @Volatile private var closed = false
    private val warmUpQueued = AtomicBoolean(false)

    fun warmUp() {
        if (closed || !warmUpQueued.compareAndSet(false, true)) return
        try {
            worker.execute {
                try {
                    if (!closed) ensureInitialized()
                } catch (_: Exception) {
                    // A missing model is reported as a failed OCR result on demand.
                }
            }
        } catch (_: RuntimeException) {
            warmUpQueued.set(false)
        }
    }

    fun recognize(bitmap: Bitmap, callback: (String?) -> Unit) {
        if (closed) {
            bitmap.recycle()
            callback(null)
            return
        }

        val delivered = AtomicBoolean(false)
        val timeout = Runnable {
            if (delivered.compareAndSet(false, true)) callback(null)
        }
        mainHandler.postDelayed(timeout, OCR_TIMEOUT_MS)

        try {
            worker.execute {
                var recognizedText: String? = null
                try {
                    val api = ensureInitialized()
                    if (api != null && !bitmap.isRecycled) {
                        api.setImage(bitmap)
                        recognizedText = api.utF8Text
                        api.clear()
                    }
                } catch (_: Exception) {
                    recognizedText = null
                } finally {
                    if (!bitmap.isRecycled) bitmap.recycle()
                }

                mainHandler.post {
                    mainHandler.removeCallbacks(timeout)
                    if (delivered.compareAndSet(false, true)) callback(recognizedText)
                }
            }
        } catch (_: RuntimeException) {
            if (!bitmap.isRecycled) bitmap.recycle()
            mainHandler.removeCallbacks(timeout)
            if (delivered.compareAndSet(false, true)) callback(null)
        }
    }

    private fun ensureInitialized(): TessBaseAPI? {
        tessBaseApi?.let { return it }

        val tessRoot = File(appContext.filesDir, "tesseract")
        val dataDirectory = File(tessRoot, "tessdata")
        val languageFile = File(dataDirectory, TRAINED_DATA_NAME)
        if (!languageFile.exists() || languageFile.length() == 0L) {
            dataDirectory.mkdirs()
            appContext.assets.open("tessdata/$TRAINED_DATA_NAME").use { input ->
                languageFile.outputStream().use { output -> input.copyTo(output) }
            }
        }

        val api = TessBaseAPI()
        val initialized = api.init(tessRoot.absolutePath, LANGUAGE)
        if (!initialized) {
            api.recycle()
            return null
        }
        api.setPageSegMode(TessBaseAPI.PageSegMode.PSM_AUTO)
        tessBaseApi = api
        return api
    }

    fun close() {
        closed = true
        try {
            worker.execute {
                tessBaseApi?.recycle()
                tessBaseApi = null
            }
        } catch (_: RuntimeException) {
            tessBaseApi?.recycle()
            tessBaseApi = null
        }
        worker.shutdown()
    }

    internal fun isClosed(): Boolean = closed

    companion object {
        const val OCR_TIMEOUT_MS = 1_500L
        private const val LANGUAGE = "chi_sim"
        private const val TRAINED_DATA_NAME = "chi_sim.traineddata"
    }
}
