package com.saravi.camera.ui

import android.content.Context
import android.graphics.*
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View

/**
 * Interactive 2D Photographic Styles control pad modeled after iPhone 16/17 Pro:
 *   X-axis -> Color Intensity [-1 .. +1]
 *   Y-axis -> Tone (Shadows/Contrast) [+1 top .. -1 bottom]
 */
class StylePadView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var tone: Float = 0f
        set(value) {
            field = value.coerceIn(-1f, 1f)
            invalidate()
        }

    var colorIntensity: Float = 0f
        set(value) {
            field = value.coerceIn(-1f, 1f)
            invalidate()
        }

    var onChanged: ((tone: Float, color: Float) -> Unit)? = null

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF141923")
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#33FFFFFF")
        strokeWidth = 2f
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFFFD60A")
    }
    private val dotRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 4f
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#99FFFFFF")
        textSize = 24f
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val r = 24f
        canvas.drawRoundRect(0f, 0f, w, h, r, r, bgPaint)

        // Grid crosshairs
        for (i in 1..3) {
            val gx = w * i / 4f
            val gy = h * i / 4f
            canvas.drawLine(gx, 0f, gx, h, gridPaint)
            canvas.drawLine(0f, gy, w, gy, gridPaint)
        }

        canvas.drawText("TONE +", 16f, 28f, labelPaint)
        canvas.drawText("COLOR +", w - 108f, h - 14f, labelPaint)

        val px = ((colorIntensity + 1f) * 0.5f) * (w - 36f) + 18f
        val py = ((1f - tone) * 0.5f) * (h - 36f) + 18f
        canvas.drawCircle(px, py, 16f, dotPaint)
        canvas.drawCircle(px, py, 16f, dotRingPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                val nx = (event.x / width.coerceAtLeast(1)).coerceIn(0f, 1f)
                val ny = (event.y / height.coerceAtLeast(1)).coerceIn(0f, 1f)
                colorIntensity = nx * 2f - 1f
                tone = 1f - ny * 2f
                onChanged?.invoke(tone, colorIntensity)
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
