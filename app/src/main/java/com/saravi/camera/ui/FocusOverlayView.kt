package com.saravi.camera.ui

import android.content.Context
import android.graphics.*
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import com.saravi.camera.camera.SaraviCameraEngine
import com.saravi.camera.core.GridOverlayMode
import kotlin.math.abs

/**
 * Saravi v3.0.0 Pro Cinema Overlay:
 *  - Composition Grids (3x3 Rule of Thirds, Golden Ratio, Crosshair)
 *  - Live Artificial Horizon Level (glows emerald green when |tilt| <= 1.5 deg)
 *  - Corner-bracket DSLR Tap-Focus Reticle with AF LOCK badge (stays visible while adjusting blur!)
 *  - Face tracking boxes on BOTH Rear and Selfie cameras
 */
class FocusOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var faces: List<SaraviCameraEngine.NormalizedFace> = emptyList()
        set(value) { field = value; postInvalidate() }

    var activeFaceIndex: Int = 0
        set(value) { field = value; postInvalidate() }

    var gridMode: GridOverlayMode = GridOverlayMode.OFF
        set(value) { field = value; postInvalidate() }

    var showHorizonLevel: Boolean = true
        set(value) { field = value; postInvalidate() }

    var tiltDegrees: Float = 0f
        set(value) { field = value; postInvalidate() }

    var tapReticle: PointF? = null
        set(value) { field = value; postInvalidate() }

    var focusLockedBadge: String? = null
        set(value) { field = value; postInvalidate() }

    /** 0 = AF (off), 1 = SHARP SPOT (BG blur), 2 = BLUR SPOT (FG blur), 3 = TILT PLANE (linear band) */
    var focusZoneMode: Int = 0
        set(value) { field = value; postInvalidate() }

    var focusZoneRadiusNorm: Float = 0.22f
        set(value) { field = value.coerceIn(0.10f, 0.52f); postInvalidate() }

    var onTapNormalized: ((Float, Float) -> Unit)? = null
    var onDragNormalized: ((Float, Float) -> Unit)? = null
    var onDragEndNormalized: ((Float, Float) -> Unit)? = null
    var onPinchScaleRadius: ((Float) -> Unit)? = null
    private var isDragging = false
    private val featherPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                if (focusZoneMode != 0) {
                    focusZoneRadiusNorm = (focusZoneRadiusNorm * detector.scaleFactor).coerceIn(0.10f, 0.52f)
                    onPinchScaleRadius?.invoke(focusZoneRadiusNorm)
                    return true
                }
                return false
            }
        }
    )

    private val activePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFFFD60A")
        style = Paint.Style.STROKE
        strokeWidth = 4.5f
    }
    private val lockedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF34C759")
        style = Paint.Style.STROKE
        strokeWidth = 5f
    }
    private val candidatePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#AAFFFFFF")
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#55FFFFFF")
        style = Paint.Style.STROKE
        strokeWidth = 1.6f
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFFFD60A")
        textSize = 26f
        isFakeBoldText = true
        textAlign = Paint.Align.CENTER
    }
    private val zonePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#88FFD60A")
        style = Paint.Style.STROKE
        strokeWidth = 3f
        pathEffect = DashPathEffect(floatArrayOf(16f, 12f), 0f)
    }
    private val clearReticleRunnable = Runnable { tapReticle = null; focusLockedBadge = null }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        // 1. Composition Grids
        when (gridMode) {
            GridOverlayMode.THIRDS -> {
                canvas.drawLine(w / 3f, 0f, w / 3f, h, gridPaint)
                canvas.drawLine(w * 2f / 3f, 0f, w * 2f / 3f, h, gridPaint)
                canvas.drawLine(0f, h / 3f, w, h / 3f, gridPaint)
                canvas.drawLine(0f, h * 2f / 3f, w, h * 2f / 3f, gridPaint)
            }
            GridOverlayMode.GOLDEN -> {
                val phi1 = 0.382f; val phi2 = 0.618f
                canvas.drawLine(w * phi1, 0f, w * phi1, h, gridPaint)
                canvas.drawLine(w * phi2, 0f, w * phi2, h, gridPaint)
                canvas.drawLine(0f, h * phi1, w, h * phi1, gridPaint)
                canvas.drawLine(0f, h * phi2, w, h * phi2, gridPaint)
            }
            GridOverlayMode.CROSSHAIR -> {
                canvas.drawLine(w * 0.5f, h * 0.42f, w * 0.5f, h * 0.58f, gridPaint)
                canvas.drawLine(w * 0.42f, h * 0.5f, w * 0.58f, h * 0.5f, gridPaint)
            }
            GridOverlayMode.OFF -> Unit
        }

        // 2. Live Artificial Horizon Level
        if (showHorizonLevel && gridMode != GridOverlayMode.OFF) {
            val isLevel = abs(tiltDegrees) <= 1.5f
            val p = if (isLevel) lockedPaint else activePaint
            val cx = w * 0.5f; val cy = h * 0.5f
            val halfSpan = minOf(w, h) * 0.14f
            canvas.save()
            canvas.rotate(-tiltDegrees.coerceIn(-45f, 45f), cx, cy)
            canvas.drawLine(cx - halfSpan, cy, cx - halfSpan * 0.25f, cy, p)
            canvas.drawLine(cx + halfSpan * 0.25f, cy, cx + halfSpan, cy, p)
            canvas.drawCircle(cx, cy, 4f, p)
            canvas.restore()
        }

        // 3. Face Boxes
        faces.forEachIndexed { idx, f ->
            val paint = if (idx == activeFaceIndex) activePaint else candidatePaint
            val rect = RectF(f.left * w, f.top * h, f.right * w, f.bottom * h)
            canvas.drawRoundRect(rect, 14f, 14f, paint)
        }

        // 4. DSLR Corner-Bracket Tap Focus Reticle + Status Badge
        tapReticle?.let { pt ->
            val rx = pt.x * w
            val ry = pt.y * h
            val half = 58f
            val arm = 22f
            val isLocked = focusLockedBadge?.contains("LOCK") == true
            val p = if (isLocked) lockedPaint else activePaint

            // 4 crisp corner brackets
            canvas.drawLine(rx - half, ry - half, rx - half + arm, ry - half, p)
            canvas.drawLine(rx - half, ry - half, rx - half, ry - half + arm, p)
            canvas.drawLine(rx + half, ry - half, rx + half - arm, ry - half, p)
            canvas.drawLine(rx + half, ry - half, rx + half, ry - half + arm, p)
            canvas.drawLine(rx - half, ry + half, rx - half + arm, ry + half, p)
            canvas.drawLine(rx - half, ry + half, rx - half, ry + half - arm, p)
            canvas.drawLine(rx + half, ry + half, rx + half - arm, ry + half, p)
            canvas.drawLine(rx + half, ry + half, rx + half, ry + half - arm, p)
            canvas.drawCircle(rx, ry, 5f, p)

            when (focusZoneMode) {
                1, 2 -> {
                    val accent = if (focusZoneMode == 2) Color.rgb(27, 196, 185) else Color.rgb(255, 214, 10)
                    zonePaint.color = Color.argb(170, Color.red(accent), Color.green(accent), Color.blue(accent))
                    val zrx = focusZoneRadiusNorm * w
                    val zry = (focusZoneRadiusNorm * 1.18f) * h
                    // Soft feathered outer gradient ring visualizing gradual C² opacity roll-off
                    val outerR = maxOf(zrx, zry) * 1.48f
                    featherPaint.shader = RadialGradient(
                        rx, ry, outerR.coerceAtLeast(10f),
                        intArrayOf(
                            Color.argb(0, Color.red(accent), Color.green(accent), Color.blue(accent)),
                            Color.argb(46, Color.red(accent), Color.green(accent), Color.blue(accent)),
                            Color.argb(0, Color.red(accent), Color.green(accent), Color.blue(accent))
                        ),
                        floatArrayOf(0.45f, 0.72f, 1.0f),
                        Shader.TileMode.CLAMP
                    )
                    canvas.drawOval(RectF(rx - zrx * 1.45f, ry - zry * 1.45f, rx + zrx * 1.45f, ry + zry * 1.45f), featherPaint)
                    canvas.drawOval(RectF(rx - zrx, ry - zry, rx + zrx, ry + zry), zonePaint)
                }
                3 -> {
                    val bandHalfH = (focusZoneRadiusNorm * 0.72f * h).coerceAtLeast(36f)
                    val featherSpan = (bandHalfH * 0.85f).coerceAtLeast(24f)
                    val topY = (ry - bandHalfH).coerceIn(0f, h)
                    val botY = (ry + bandHalfH).coerceIn(0f, h)
                    // Soft vertical gradient bands showing progressive Tilt-Shift roll-off
                    featherPaint.shader = LinearGradient(
                        0f, (topY - featherSpan).coerceAtLeast(0f), 0f, topY,
                        Color.argb(0, 255, 214, 10), Color.argb(40, 255, 214, 10), Shader.TileMode.CLAMP
                    )
                    canvas.drawRect(0f, (topY - featherSpan).coerceAtLeast(0f), w, topY, featherPaint)
                    featherPaint.shader = LinearGradient(
                        0f, botY, 0f, (botY + featherSpan).coerceAtMost(h),
                        Color.argb(40, 255, 214, 10), Color.argb(0, 255, 214, 10), Shader.TileMode.CLAMP
                    )
                    canvas.drawRect(0f, botY, w, (botY + featherSpan).coerceAtMost(h), featherPaint)
                    zonePaint.color = Color.parseColor("#CCFFD60A")
                    canvas.drawLine(0f, topY, w, topY, zonePaint)
                    canvas.drawLine(0f, botY, w, botY, zonePaint)
                    val centerRail = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = Color.parseColor("#55FFD60A")
                        style = Paint.Style.STROKE
                        strokeWidth = 1.6f
                    }
                    canvas.drawLine(0f, ry, w, ry, centerRail)
                }
            }

            focusLockedBadge?.let { label ->
                textPaint.color = p.color
                val labelY = if (focusZoneMode == 3) (ry - (focusZoneRadiusNorm * 0.72f * h).coerceAtLeast(36f) - 14f).coerceAtLeast(48f) else (ry - half - 14f)
                canvas.drawText(label, if (focusZoneMode == 3) w * 0.5f else rx, labelY, textPaint)
            }
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (width <= 0 || height <= 0) return true
        scaleDetector.onTouchEvent(event)
        if (scaleDetector.isInProgress || event.pointerCount > 1) return true
        val nx = (event.x / width).coerceIn(0f, 1f)
        val ny = (event.y / height).coerceIn(0f, 1f)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                isDragging = false
                removeCallbacks(clearReticleRunnable)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (focusZoneMode != 0) {
                    isDragging = true
                    tapReticle = PointF(nx, ny)
                    focusLockedBadge = badgeForMode(focusZoneMode)
                    onDragNormalized?.invoke(nx, ny)
                    return true
                }
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(clearReticleRunnable)
                tapReticle = PointF(nx, ny)
                if (isDragging && focusZoneMode != 0) {
                    isDragging = false
                    focusLockedBadge = badgeForMode(focusZoneMode)
                    onDragNormalized?.invoke(nx, ny)
                    onDragEndNormalized?.invoke(nx, ny)
                } else {
                    focusLockedBadge = if (focusZoneMode != 0) badgeForMode(focusZoneMode) else "AF..."
                    onTapNormalized?.invoke(nx, ny)
                    // Keep dashed spotlight/plane visible permanently while BG / FG / TILT is active!
                    if (focusZoneMode == 0) postDelayed(clearReticleRunnable, 4200L)
                }
                return true
            }
        }
        return true
    }

    private fun badgeForMode(mode: Int): String = when (mode) {
        1 -> "SHARP SPOT"
        2 -> "BLUR SPOT"
        3 -> "FOCAL PLANE"
        else -> "AF..."
    }
}
