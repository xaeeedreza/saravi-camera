package com.saravi.camera.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs

/**
 * Smooth Apple-style haptic zoom wheel dial spanning 0.5x/1.0x -> 10.0x identically
 * on BOTH Rear and Front Selfie cameras!
 */
class ZoomWheelView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var minZoom: Float = 1.0f
    var maxZoom: Float = 10.0f
    var currentZoom: Float = 1.0f
        set(value) {
            field = value.coerceIn(minZoom, maxZoom)
            invalidate()
        }

    var onZoomChanged: ((Float) -> Unit)? = null

    private var lastTouchX = 0f
    private var lastTickStep = -1

    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#99FFFFFF")
        strokeWidth = 3f
    }
    private val centerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFFFD60A")
        strokeWidth = 5f
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFFFD60A")
        textSize = 30f
        textAlign = Paint.Align.CENTER
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val cx = w * 0.5f

        val tickCount = 36
        val spacing = w / tickCount
        val phase = ((currentZoom - minZoom) * 10f) % 1f
        for (i in -tickCount / 2..tickCount / 2) {
            val x = cx + (i - phase) * spacing
            val isMajor = abs(i) % 5 == 0
            val top = if (isMajor) h * 0.48f else h * 0.62f
            canvas.drawLine(x, top, x, h - 8f, tickPaint)
        }
        canvas.drawLine(cx, h * 0.36f, cx, h - 4f, centerPaint)
        canvas.drawText(String.format("%.1fx", currentZoom), cx, h * 0.30f, textPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                lastTouchX = event.x
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.x - lastTouchX
                lastTouchX = event.x
                val deltaZoom = -dx / (width.coerceAtLeast(1) * 0.22f)
                currentZoom = (currentZoom + deltaZoom).coerceIn(minZoom, maxZoom)
                val step = (currentZoom * 10f).toInt()
                if (step != lastTickStep) {
                    lastTickStep = step
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                }
                onZoomChanged?.invoke(currentZoom)
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
