package com.saravi.camera.ui

import android.content.Context
import android.graphics.*
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import com.saravi.camera.camera.SaraviCameraEngine

/**
 * Apple Cinematic Mode tracking overlay:
 *  - Active tracked face/subject: crisp amber-yellow corner reticle (#FFD60A)
 *  - Candidate faces: translucent white/gray box ready for one-tap rack focus
 *  - Works identically on Rear AND mirrored Front Selfie cameras.
 */
class FocusOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var faces: List<SaraviCameraEngine.NormalizedFace> = emptyList()
        set(value) {
            field = value
            postInvalidate()
        }

    var activeFaceIndex: Int = 0
        set(value) {
            field = value
            postInvalidate()
        }

    var tapReticle: PointF? = null
        set(value) {
            field = value
            postInvalidate()
        }

    var onTapNormalized: ((Float, Float) -> Unit)? = null

    private val activePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFFFD60A")
        style = Paint.Style.STROKE
        strokeWidth = 4f
    }
    private val candidatePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#AAFFFFFF")
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        faces.forEachIndexed { idx, f ->
            val paint = if (idx == activeFaceIndex) activePaint else candidatePaint
            val rect = RectF(f.left * w, f.top * h, f.right * w, f.bottom * h)
            canvas.drawRoundRect(rect, 14f, 14f, paint)
        }
        tapReticle?.let { p ->
            val half = 48f
            val rx = p.x * w
            val ry = p.y * h
            canvas.drawRoundRect(rx - half, ry - half, rx + half, ry + half, 12f, 12f, activePaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_UP && width > 0 && height > 0) {
            val nx = (event.x / width).coerceIn(0f, 1f)
            val ny = (event.y / height).coerceIn(0f, 1f)
            tapReticle = PointF(nx, ny)
            onTapNormalized?.invoke(nx, ny)
            postDelayed({ tapReticle = null }, 1200L)
            return true
        }
        return true
    }
}
