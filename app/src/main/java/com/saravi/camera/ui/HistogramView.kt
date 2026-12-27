package com.saravi.camera.ui

import android.content.Context
import android.graphics.*
import android.util.AttributeSet
import android.view.View

/**
 * Compact 64-bin Live Luma Histogram HUD for exposure monitoring.
 */
class HistogramView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var bins = IntArray(64)
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#990A0E16")
        style = Paint.Style.FILL
    }
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#DDFFD60A")
        style = Paint.Style.FILL
    }
    private val clipPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#EEFF3B30")
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#44FFFFFF")
        style = Paint.Style.STROKE
        strokeWidth = 1.5f
    }

    fun updateBins(newBins: IntArray) {
        bins = newBins
        postInvalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val r = RectF(0f, 0f, w, h)
        canvas.drawRoundRect(r, 12f, 12f, bgPaint)
        canvas.drawRoundRect(r, 12f, 12f, borderPaint)

        var maxVal = 1
        for (v in bins) if (v > maxVal) maxVal = v

        val n = bins.size
        val pad = 6f
        val barW = (w - pad * 2f) / n.toFloat()
        val usableH = h - pad * 2f
        for (i in 0 until n) {
            val frac = bins[i].toFloat() / maxVal.toFloat()
            val bh = (frac * usableH).coerceAtLeast(1f)
            val x = pad + i * barW
            val paint = if (i >= n - 2 && frac > 0.15f) clipPaint else barPaint
            canvas.drawRect(x, h - pad - bh, x + barW - 0.5f, h - pad, paint)
        }
    }
}
