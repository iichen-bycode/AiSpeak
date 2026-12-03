package com.example.tapreader

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.accessibility.AccessibilityManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import com.example.tapreader.accessibility.TapReaderAccessibilityService
import com.example.tapreader.capture.ScreenCaptureService
import com.example.tapreader.core.ReaderPrefs
import com.example.tapreader.ocr.OcrEngineProvider
import com.example.tapreader.tts.SpeechRatePreviewPlayer
import java.util.Locale

class MainActivity : AppCompatActivity() {
    private lateinit var accessibilityIndicator: WindmillIndicatorView
    private lateinit var ocrSwitch: SwitchCompat
    private lateinit var batteryOptimizationStatus: TextView
    private var updatingSwitch = false
    private var accessibilitySettingsAutoOpened = false
    private var accessibilitySettingsLaunchInFlight = false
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

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted) {
                showMessage("未允许通知权限，后台服务仍会运行，但通知栏不会显示服务状态")
            }
            mainHandler.post {
                if (!isFinishing && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                    maybeRequestBatteryOptimizationExemption()
                }
            }
        }

    private val batteryOptimizationExemptionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            updateBatteryOptimizationStatus()
        }

    private val accessibilitySettingsLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            accessibilitySettingsLaunchInFlight = false
            updateAccessibilityStatus()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        accessibilitySettingsAutoOpened =
            savedInstanceState?.getBoolean(STATE_ACCESSIBILITY_SETTINGS_AUTO_OPENED) ?: false
        accessibilitySettingsLaunchInFlight =
            savedInstanceState?.getBoolean(STATE_ACCESSIBILITY_SETTINGS_IN_FLIGHT) ?: false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // Stop a MediaProjection session left by an older app build; Android 11+ uses takeScreenshot.
            stopService(Intent(this, ScreenCaptureService::class.java))
        }
        buildScreen()
    }

    override fun onResume() {
        super.onResume()
        updateAccessibilityStatus()
        updateBatteryOptimizationStatus()
        maybeOpenAccessibilitySettingsOnEntry()
        val notificationPermissionRequestLaunched = maybeRequestNotificationPermission()
        if (!notificationPermissionRequestLaunched) maybeRequestBatteryOptimizationExemption()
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

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(
            STATE_ACCESSIBILITY_SETTINGS_AUTO_OPENED,
            accessibilitySettingsAutoOpened && (isChangingConfigurations || accessibilitySettingsLaunchInFlight),
        )
        outState.putBoolean(STATE_ACCESSIBILITY_SETTINGS_IN_FLIGHT, accessibilitySettingsLaunchInFlight)
        super.onSaveInstanceState(outState)
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations && !accessibilitySettingsLaunchInFlight) {
            accessibilitySettingsAutoOpened = false
        }
    }

    private fun maybeRequestNotificationPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            !isReaderServiceEnabled() ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED ||
            ReaderPrefs.wasNotificationPermissionPrompted(this)
        ) return false

        ReaderPrefs.setNotificationPermissionPrompted(this, true)
        notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        return true
    }

    private fun buildScreen() {
        val scrollView = ScrollView(this).apply {
            isFillViewport = true
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(32), dp(24), dp(24))
            setBackgroundColor(0xFFF5F7F6.toInt())
        }
        scrollView.addView(
            root,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT),
        )

        val indicatorContainer = FrameLayout(this)
        accessibilityIndicator = WindmillIndicatorView(this).apply {
            isFocusable = true
            setOnClickListener { onWindmillClicked() }
        }
        indicatorContainer.addView(
            accessibilityIndicator,
            FrameLayout.LayoutParams(dp(176), dp(176), Gravity.CENTER),
        )
        root.addView(
            indicatorContainer,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(208)),
        )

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

        batteryOptimizationStatus = TextView(this).apply {
            textSize = 16f
            setTextColor(0xFF17352F.toInt())
            setTypeface(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD)
            minHeight = dp(48)
            gravity = Gravity.CENTER_VERTICAL
        }
        root.addView(batteryOptimizationStatus, fullWidthWithTopMargin(8))

        val batteryOptimizationHint = TextView(this).apply {
            text = getString(R.string.battery_optimization_status_hint)
            textSize = 14f
            setTextColor(0xFF52615C.toInt())
        }
        root.addView(batteryOptimizationHint, fullWidth())
        updateBatteryOptimizationStatus()

        val speechRateLabel = TextView(this).apply {
            textSize = 20f
            setTextColor(0xFF17352F.toInt())
            setTypeface(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD)
            setPadding(0, dp(12), 0, 0)
        }
        root.addView(speechRateLabel, fullWidthWithTopMargin(16))

        val speechRateSeekBar = SeekBar(this).apply {
            max = ReaderPrefs.SPEECH_RATE_STEP_COUNT
            contentDescription = "语音播放速度"
            minHeight = dp(64)
            splitTrack = false
            progressDrawable = ContextCompat.getDrawable(
                this@MainActivity,
                R.drawable.speech_rate_progress,
            )
            thumb = ContextCompat.getDrawable(this@MainActivity, R.drawable.speech_rate_thumb)
            // Keep the whole 36dp thumb inside the view at both minimum and maximum values.
            setPadding(dp(24), 0, dp(24), 0)
            progress = ReaderPrefs.speechRateToProgress(ReaderPrefs.getSpeechRate(this@MainActivity))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    val rate = ReaderPrefs.speechRateFromProgress(progress)
                    speechRateLabel.text = speechRateLabelText(rate)
                    if (fromUser) ReaderPrefs.setSpeechRate(this@MainActivity, rate)
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit

                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    SpeechRatePreviewPlayer.play(
                        this@MainActivity,
                        ReaderPrefs.getSpeechRate(this@MainActivity),
                    )
                }
            })
        }
        root.addView(
            speechRateSeekBar,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(72)),
        )

        val speechRateHint = TextView(this).apply {
            text = "拖动滑块调整（0.5×–2.0×，每档 0.1×），影响后续播报"
            textSize = 15f
            setTextColor(0xFF52615C.toInt())
        }
        root.addView(speechRateHint, fullWidth())
        speechRateLabel.text = speechRateLabelText(ReaderPrefs.getSpeechRate(this))

        setContentView(scrollView)
    }

    private fun enableOcrFallback() {
        if (!isReaderServiceEnabled()) {
            setOcrSwitch(false)
            AlertDialog.Builder(this)
                .setTitle("请先开启无障碍服务")
                .setMessage("OCR 兜底需要点读助手无障碍服务触发点击拾取。")
                .setNegativeButton("稍后") { _, _ -> }
                .setPositiveButton("打开设置") { _, _ ->
                    openAccessibilitySettings()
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
        setAccessibilityUiEnabled(isReaderServiceEnabled())
    }

    private fun maybeRequestBatteryOptimizationExemption() {
        if (!::batteryOptimizationStatus.isInitialized) return

        if (!isReaderServiceEnabled()) {
            ReaderPrefs.setBatteryOptimizationRequestAttempted(this, false)
            updateBatteryOptimizationStatus()
            return
        }

        if (isBatteryOptimizationExempt()) {
            updateBatteryOptimizationStatus()
            return
        }

        updateBatteryOptimizationStatus()
        if (ReaderPrefs.wasBatteryOptimizationRequestAttempted(this)) return

        // Persist before launching so returning from a denied request cannot reopen it immediately.
        ReaderPrefs.setBatteryOptimizationRequestAttempted(this, true)
        val requestIntent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:$packageName")
        }
        try {
            batteryOptimizationExemptionLauncher.launch(requestIntent)
        } catch (error: RuntimeException) {
            showMessage(getString(R.string.battery_optimization_request_failed))
        }
    }

    private fun updateBatteryOptimizationStatus() {
        if (!::batteryOptimizationStatus.isInitialized) return
        batteryOptimizationStatus.setText(
            if (isBatteryOptimizationExempt()) {
                R.string.battery_optimization_status_exempt
            } else {
                R.string.battery_optimization_status_not_exempt
            },
        )
    }

    private fun isBatteryOptimizationExempt(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        return powerManager.isIgnoringBatteryOptimizations(packageName)
    }

    private fun setAccessibilityUiEnabled(enabled: Boolean) {
        if (::accessibilityIndicator.isInitialized) accessibilityIndicator.setServiceEnabled(enabled)
    }

    private fun onWindmillClicked() {
        if (!isReaderServiceEnabled()) {
            setAccessibilityUiEnabled(false)
            openAccessibilitySettings()
            return
        }

        if (TapReaderAccessibilityService.requestDisable()) {
            setAccessibilityUiEnabled(false)
        } else {
            // The secure setting may still report enabled while the service is reconnecting.
            openAccessibilitySettings()
        }
    }

    private fun maybeOpenAccessibilitySettingsOnEntry() {
        if (accessibilitySettingsAutoOpened) return
        accessibilitySettingsAutoOpened = true
        if (!isReaderServiceEnabled()) {
            openAccessibilitySettings()
        }
    }

    private fun openAccessibilitySettings() {
        accessibilitySettingsLaunchInFlight = true
        try {
            accessibilitySettingsLauncher.launch(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (error: RuntimeException) {
            accessibilitySettingsLaunchInFlight = false
            showMessage("无法打开无障碍设置")
        }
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

    private fun speechRateLabelText(rate: Float): String =
        String.format(Locale.ROOT, "语音播放速度：%.1f×", rate)

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun fullWidth(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)

    private fun fullWidthWithTopMargin(marginDp: Int): LinearLayout.LayoutParams =
        fullWidth().apply { topMargin = dp(marginDp) }

    companion object {
        private const val STATE_ACCESSIBILITY_SETTINGS_AUTO_OPENED = "accessibility_settings_auto_opened"
        private const val STATE_ACCESSIBILITY_SETTINGS_IN_FLIGHT = "accessibility_settings_in_flight"
        private const val SESSION_STATE_CHECK_DELAY_MS = 1_500L
        private const val CAPTURE_AUTO_PROMPT_DELAY_MS = 500L
    }
}
