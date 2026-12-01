package com.example.tapreader

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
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
import com.example.tapreader.accessibility.TextPickAccessibilityService
import com.example.tapreader.capture.ScreenCaptureService
import com.example.tapreader.core.ReaderPrefs
import com.example.tapreader.ocr.OcrEngineProvider

class MainActivity : AppCompatActivity() {
    private lateinit var accessibilityStatus: TextView
    private lateinit var ocrSwitch: SwitchCompat
    private var updatingSwitch = false
    private val mainHandler = Handler(Looper.getMainLooper())

    private val projectionPermission =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val data = result.data
            if (result.resultCode == Activity.RESULT_OK && data != null) {
                ReaderPrefs.setOcrEnabled(this, true)
                OcrEngineProvider.warmUp(this)
                val serviceIntent = Intent(this, ScreenCaptureService::class.java).apply {
                    action = ScreenCaptureService.ACTION_START
                    putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, result.resultCode)
                    putExtra(ScreenCaptureService.EXTRA_RESULT_DATA, data)
                }
                ContextCompat.startForegroundService(this, serviceIntent)
                setOcrSwitch(true)
                showMessage("本地 OCR 兜底已开启")
            } else {
                ReaderPrefs.setOcrEnabled(this, false)
                setOcrSwitch(false)
                showMessage("未授予屏幕捕获权限，OCR 兜底未开启")
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildScreen()
    }

    override fun onResume() {
        super.onResume()
        updateAccessibilityStatus()
        setOcrSwitch(ReaderPrefs.isOcrEnabled(this))
        // A MediaProjection grant is process/session-bound. After the app process
        // is killed or replaced, a persisted preference alone must not claim OCR is active.
        mainHandler.postDelayed({
            if (!isFinishing && ReaderPrefs.isOcrEnabled(this) && !ScreenCaptureService.isSessionActive()) {
                ReaderPrefs.setOcrEnabled(this, false)
                setOcrSwitch(false)
                showMessage("屏幕捕获已停止，请重新开启 OCR 兜底")
            }
        }, SESSION_STATE_CHECK_DELAY_MS)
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
            text = "开启 OCR 文字识别兜底"
            textSize = 18f
            minHeight = dp(64)
            setPadding(0, dp(8), 0, dp(8))
            setOnCheckedChangeListener { _, checked ->
                if (updatingSwitch) return@setOnCheckedChangeListener
                if (checked) requestOcrPermission()
                else stopOcrCapture()
            }
        }
        root.addView(ocrSwitch, fullWidthWithTopMargin(24))

        val privacy = TextView(this).apply {
            text = "隐私说明：OCR 在本机离线运行。屏幕帧仅用于裁剪识别，不保存、不上传。开启期间系统会显示屏幕捕获状态提示。"
            textSize = 16f
            setTextColor(0xFF52615C.toInt())
            setPadding(0, dp(12), 0, 0)
        }
        root.addView(privacy, fullWidth())
        setContentView(root)
    }

    private fun requestOcrPermission() {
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

        val projectionManager =
            getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        AlertDialog.Builder(this)
            .setTitle("允许本机识别屏幕文字")
            .setMessage("仅在无障碍节点没有文字时才会进行离线 OCR。Android 会要求你确认屏幕捕获。")
            .setNegativeButton("取消") { _, _ ->
                setOcrSwitch(false)
                showMessage("未开启屏幕捕获权限，OCR 兜底已关闭")
            }
            .setPositiveButton("继续") { _, _ ->
                projectionPermission.launch(projectionManager.createScreenCaptureIntent())
            }
            .setOnCancelListener {
                setOcrSwitch(false)
                showMessage("未开启屏幕捕获权限，OCR 兜底已关闭")
            }
            .show()
    }

    private fun stopOcrCapture() {
        ReaderPrefs.setOcrEnabled(this, false)
        OcrEngineProvider.release()
        startService(Intent(this, ScreenCaptureService::class.java).apply {
            action = ScreenCaptureService.ACTION_STOP
        })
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

        val target = ComponentName(this, TextPickAccessibilityService::class.java)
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
    }
}
