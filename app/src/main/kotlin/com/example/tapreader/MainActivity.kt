package com.example.tapreader

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import com.example.tapreader.accessibility.TapReaderAccessibilityService
import com.example.tapreader.capture.ScreenCaptureService
import com.example.tapreader.core.ReaderPrefs
import com.example.tapreader.ocr.OcrEngineProvider

class MainActivity : AppCompatActivity() {
    private lateinit var accessibilityStatus: TextView
    private lateinit var ocrSwitch: SwitchCompat
    private var updatingSwitch = false
    private var captureAutoPromptScheduled = false
    private var captureRecoveryScheduled = false
    private var captureRequestInFlight = false
    private val mainHandler = Handler(Looper.getMainLooper())

    private val projectionPermission =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            captureRequestInFlight = false
            val data = result.data
            if (result.resultCode == Activity.RESULT_OK && data != null) {
                ReaderPrefs.setScreenCaptureAutoPrompted(this, true)
                ReaderPrefs.setOcrEnabled(this, true)
                OcrEngineProvider.warmUp(this)
                val serviceIntent = Intent(this, ScreenCaptureService::class.java).apply {
                    action = ScreenCaptureService.ACTION_START
                    putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, result.resultCode)
                    putExtra(ScreenCaptureService.EXTRA_RESULT_DATA, data)
                }
                ContextCompat.startForegroundService(this, serviceIntent)
                setOcrSwitch(true)
                showMessage("离线 OCR 已开启")
            } else {
                ReaderPrefs.setOcrEnabled(this, false)
                setOcrSwitch(false)
                showMessage("未授予屏幕捕获权限，OCR 兜底未开启")
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // Stop a MediaProjection session left by an older app build; Android 11+ uses takeScreenshot.
            stopService(Intent(this, ScreenCaptureService::class.java))
        }
        buildScreen()
    }

    override fun onResume() {
        super.onResume()
        updateAccessibilityStatus()
        setOcrSwitch(ReaderPrefs.isOcrEnabled(this))
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            maybeRequestCaptureAfterAccessibilityEnabled()
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R &&
            ReaderPrefs.isOcrEnabled(this) && !ScreenCaptureService.isSessionActive() &&
            !captureRecoveryScheduled && !captureRequestInFlight
        ) {
            captureRecoveryScheduled = true
            mainHandler.postDelayed({
                captureRecoveryScheduled = false
                if (!isFinishing && ReaderPrefs.isOcrEnabled(this) && !ScreenCaptureService.isSessionActive() &&
                    !captureRequestInFlight
                ) {
                    showMessage("屏幕捕获会话已失效，请重新授权")
                    requestScreenCapturePermission()
                }
            }, SESSION_STATE_CHECK_DELAY_MS)
        }
    }

    private fun buildScreen() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(32), dp(24), dp(24))
            setBackgroundColor(0xFFF5F7F6.toInt())
        }

        val heading = TextView(this).apply {
            text = "点读助手"
            textSize = 28f
            setTextColor(0xFF17352F.toInt())
            setTypeface(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD)
        }
        root.addView(heading, fullWidth())

        val intro = TextView(this).apply {
            text = "点击要朗读的内容。有无障碍文字时直接播报；文字为空且 OCR 已开启时，自动使用本机离线 OCR。"
            textSize = 18f
            setTextColor(0xFF42534E.toInt())
            setPadding(0, dp(12), 0, dp(24))
        }
        root.addView(intro, fullWidth())

        accessibilityStatus = TextView(this).apply {
            textSize = 18f
            setTextColor(0xFF17352F.toInt())
        }
        root.addView(accessibilityStatus, fullWidth())

        val accessibilityButton = android.widget.Button(this).apply {
            text = "打开无障碍设置"
            textSize = 18f
            minHeight = dp(56)
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }
        root.addView(accessibilityButton, fullWidthWithTopMargin(10))

        ocrSwitch = SwitchCompat(this).apply {
            text = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                "开启 OCR 文字识别兜底"
            } else {
                "开启 OCR 文字识别兜底（需系统授权）"
            }
            textSize = 18f
            minHeight = dp(64)
            isEnabled = true
            setPadding(0, dp(8), 0, dp(8))
            setOnCheckedChangeListener { _, checked ->
                if (updatingSwitch) return@setOnCheckedChangeListener
                if (checked) enableOcrFallback()
                else disableOcrFallback()
            }
        }
        root.addView(ocrSwitch, fullWidthWithTopMargin(24))

        val privacy = TextView(this).apply {
            text = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                "隐私说明：Android 11+ 通过无障碍服务按需截取单帧，在本机离线识别，不保存、不上传聊天图像。"
            } else {
                "隐私说明：Android 7–10 通过系统“录制或投射内容”授权截取单帧，在本机离线识别，不保存、不上传。"
            }
            textSize = 16f
            setTextColor(0xFF52615C.toInt())
            setPadding(0, dp(12), 0, 0)
        }
        root.addView(privacy, fullWidth())
        setContentView(root)
    }

    private fun enableOcrFallback() {
        if (!isReaderServiceEnabled()) {
            setOcrSwitch(false)
            AlertDialog.Builder(this)
                .setTitle("请先开启无障碍服务")
                .setMessage("OCR 兜底需要点读助手无障碍服务触发点击拾取。")
                .setNegativeButton("稍后") { _, _ -> }
                .setPositiveButton("打开设置") { _, _ ->
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
                .show()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            ReaderPrefs.setOcrEnabled(this, true)
            OcrEngineProvider.warmUp(this)
            setOcrSwitch(true)
            showMessage("离线 OCR 已开启，无需录屏或投屏授权")
            return
        }
        // Manual retry after an automatic request was denied or cancelled.
        ReaderPrefs.setScreenCaptureAutoPrompted(this, true)
        showScreenCaptureExplanation()
    }

    private fun maybeRequestCaptureAfterAccessibilityEnabled() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ||
            !isReaderServiceEnabled() ||
            ReaderPrefs.isOcrEnabled(this) ||
            ReaderPrefs.wasScreenCaptureAutoPrompted(this) ||
            captureAutoPromptScheduled
        ) return

        captureAutoPromptScheduled = true
        mainHandler.postDelayed({
            captureAutoPromptScheduled = false
            if (isFinishing || !isReaderServiceEnabled() || ReaderPrefs.isOcrEnabled(this) ||
                ReaderPrefs.wasScreenCaptureAutoPrompted(this)
            ) return@postDelayed

            // Android 7–10 require consent before MediaProjection can capture pixels.
            ReaderPrefs.setScreenCaptureAutoPrompted(this, true)
            requestScreenCapturePermission()
        }, CAPTURE_AUTO_PROMPT_DELAY_MS)
    }

    private fun showScreenCaptureExplanation() {
        AlertDialog.Builder(this)
            .setTitle("开启离线 OCR 文字识别")
            .setMessage("Android 7–10 需要系统允许录制或投射屏幕，才能识别无障碍节点读不到的文字。只在点击且节点文字为空、边界有效时获取一帧，并在本机离线处理。")
            .setNegativeButton("取消") { _, _ -> setOcrSwitch(false) }
            .setPositiveButton("继续") { _, _ -> requestScreenCapturePermission() }
            .setOnCancelListener { setOcrSwitch(false) }
            .show()
    }

    private fun requestScreenCapturePermission() {
        if (captureRequestInFlight) return
        try {
            val projectionManager =
                getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            captureRequestInFlight = true
            projectionPermission.launch(projectionManager.createScreenCaptureIntent())
        } catch (error: RuntimeException) {
            captureRequestInFlight = false
            ReaderPrefs.setOcrEnabled(this, false)
            setOcrSwitch(false)
            showMessage("无法开启文字识别兜底")
        }
    }

    private fun disableOcrFallback() {
        ReaderPrefs.setOcrEnabled(this, false)
        OcrEngineProvider.release()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            startService(Intent(this, ScreenCaptureService::class.java).apply {
                action = ScreenCaptureService.ACTION_STOP
            })
        }
    }

    private fun updateAccessibilityStatus() {
        val enabled = isReaderServiceEnabled()
        accessibilityStatus.text = if (enabled) {
            "无障碍服务：已开启"
        } else {
            "无障碍服务：尚未开启"
        }
        accessibilityStatus.setTextColor(
            if (enabled) 0xFF176B5B.toInt() else 0xFF9B3D2E.toInt()
        )
    }

    private fun isReaderServiceEnabled(): Boolean {
        if (Settings.Secure.getInt(
                contentResolver,
                Settings.Secure.ACCESSIBILITY_ENABLED,
                0,
            ) != 1
        ) return false

        val target = ComponentName(this, TapReaderAccessibilityService::class.java)
        // Some OEM AccessibilityManager implementations omit an already-enabled
        // service from getEnabledAccessibilityServiceList(). The user-controlled
        // secure setting is the authoritative enabled-component list.
        val enabledComponents = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ).orEmpty()
            .split(':')
            .mapNotNull { ComponentName.unflattenFromString(it) }
        if (target in enabledComponents) return true

        val manager = getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        return manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            .any { service ->
                service.resolveInfo.serviceInfo.let {
                    it.packageName == target.packageName && it.name == target.className
                }
            }
    }

    private fun setOcrSwitch(enabled: Boolean) {
        if (!::ocrSwitch.isInitialized) return
        updatingSwitch = true
        ocrSwitch.isChecked = enabled
        updatingSwitch = false
    }

    private fun showMessage(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun fullWidth(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)

    private fun fullWidthWithTopMargin(marginDp: Int): LinearLayout.LayoutParams =
        fullWidth().apply { topMargin = dp(marginDp) }

    companion object {
        private const val SESSION_STATE_CHECK_DELAY_MS = 1_500L
        private const val CAPTURE_AUTO_PROMPT_DELAY_MS = 500L
    }
}
