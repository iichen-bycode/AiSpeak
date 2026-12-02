package com.example.tapreader

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.min

class WindmillIndicatorView(context: Context) : View(context) {
    private val bladePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val centerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF17352F.toInt()
    }
    private var serviceEnabled = false
    private var rotationAnimator: ObjectAnimator? = null

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        isClickable = true
        isFocusable = true
        contentDescription = "无障碍服务已关闭，点击可打开系统设置"
    }

    fun setServiceEnabled(enabled: Boolean) {
        serviceEnabled = enabled
        contentDescription = if (enabled) {
            "无障碍服务已开启，点击可关闭"
        } else {
            "无障碍服务已关闭，点击可打开系统设置"
        }
        centerPaint.color = if (enabled) 0xFF17352F.toInt() else 0xFF87938E.toInt()
        invalidate()
        if (enabled) startRotation() else stopRotation()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (serviceEnabled) startRotation()
    }

    override fun onDetachedFromWindow() {
        stopRotation()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val radius = min(width, height) * 0.43f
        if (radius <= 0f) return

        canvas.save()
        canvas.translate(width / 2f, height / 2f)
        for (index in 0 until BLADE_COUNT) {
            canvas.save()
            canvas.rotate(index * 360f / BLADE_COUNT)
            bladePaint.color = if (serviceEnabled) ENABLED_BLADE_COLORS[index] else DISABLED_BLADE_COLOR
            val blade = RectF(
                -radius * 0.18f,
                -radius * 0.98f,
                radius * 0.18f,
                -radius * 0.16f,
            )
            canvas.rotate(24f, 0f, -radius * 0.16f)
            canvas.drawRoundRect(blade, radius * 0.16f, radius * 0.16f, bladePaint)
            canvas.restore()
        }
        canvas.drawCircle(0f, 0f, radius * 0.15f, centerPaint)
        canvas.restore()
    }

    private fun startRotation() {
        if (!isAttachedToWindow || rotationAnimator?.isStarted == true) return
        rotationAnimator?.cancel()
        rotation = 0f
        rotationAnimator = ObjectAnimator.ofFloat(this, "rotation", 0f, 360f).apply {
            duration = ROTATION_DURATION_MS
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            start()
        }
    }

    private fun stopRotation() {
        rotationAnimator?.cancel()
        rotationAnimator = null
        rotation = 0f
    }

    private companion object {
        const val BLADE_COUNT = 4
        const val ROTATION_DURATION_MS = 1_600L
        val ENABLED_BLADE_COLORS = intArrayOf(
            0xFF247D68.toInt(),
            0xFF55A88C.toInt(),
            0xFF247D68.toInt(),
            0xFF55A88C.toInt(),
        )
        const val DISABLED_BLADE_COLOR = 0xFFADB7B2.toInt()
    }
}
