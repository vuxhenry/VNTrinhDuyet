package com.vntrinhduyet.tv.cursor

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import android.view.animation.DecelerateInterpolator

/**
 * High-visibility virtual mouse cursor overlay for Google TV D-pad browsing.
 * Renders a crisp arrow pointer with dark outline, subtle shadow, optional Tor accent ring,
 * and click ripple feedback.
 */
class VirtualCursorView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var cursorX: Float = 400f
        private set
    var cursorY: Float = 260f
        private set

    var isCursorActive: Boolean = true
        set(value) {
            field = value
            alpha = if (value) 1.0f else 0.30f
            invalidate()
        }

    var isTorConnected: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    private var rippleRadius: Float = 0f
    private var rippleAlpha: Int = 0
    private var rippleAnimator: ValueAnimator? = null

    private val density = resources.displayMetrics.density

    private val pointerFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
        setShadowLayer(4f * density, 1f * density, 2f * density, Color.argb(170, 0, 0, 0))
    }

    private val pointerStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#111827")
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * density
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }

    private val accentDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#A855F7") // Tor purple accent
        style = Paint.Style.FILL
    }

    private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#38BDF8")
        style = Paint.Style.STROKE
        strokeWidth = 3f * density
    }

    private val arrowPath = Path()

    init {
        isFocusable = false
        isClickable = false
        setLayerType(LAYER_TYPE_SOFTWARE, null)
        buildArrowPath()
    }

    private fun buildArrowPath() {
        val s = 1.15f * density
        arrowPath.reset()
        arrowPath.moveTo(0f, 0f)
        arrowPath.lineTo(0f, 22f * s)
        arrowPath.lineTo(5.5f * s, 17f * s)
        arrowPath.lineTo(10.5f * s, 26f * s)
        arrowPath.lineTo(14f * s, 24.2f * s)
        arrowPath.lineTo(9.2f * s, 15.2f * s)
        arrowPath.lineTo(16.5f * s, 15.2f * s)
        arrowPath.close()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (oldw == 0 && oldh == 0 && w > 0 && h > 0) {
            cursorX = w * 0.5f
            cursorY = h * 0.45f
        } else if (w > 0 && h > 0) {
            cursorX = cursorX.coerceIn(0f, (w - 1).toFloat())
            cursorY = cursorY.coerceIn(0f, (h - 1).toFloat())
        }
    }

    fun setCursorPosition(x: Float, y: Float) {
        val maxX = (width - 1).coerceAtLeast(0).toFloat()
        val maxY = (height - 1).coerceAtLeast(0).toFloat()
        cursorX = x.coerceIn(0f, maxX)
        cursorY = y.coerceIn(0f, maxY)
        invalidate()
    }

    fun centerCursor() {
        if (width > 0 && height > 0) {
            setCursorPosition(width * 0.5f, height * 0.45f)
        }
    }

    fun triggerClickRipple() {
        rippleAnimator?.cancel()
        ripplePaint.color = if (isTorConnected) {
            Color.parseColor("#C084FC")
        } else {
            Color.parseColor("#38BDF8")
        }
        rippleAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 260L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                val frac = anim.animatedValue as Float
                rippleRadius = (4f + 22f * frac) * density
                rippleAlpha = ((1f - frac) * 230).toInt().coerceIn(0, 255)
                invalidate()
            }
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        if (rippleAlpha > 0) {
            ripplePaint.alpha = rippleAlpha
            canvas.drawCircle(cursorX, cursorY, rippleRadius, ripplePaint)
        }

        canvas.save()
        canvas.translate(cursorX, cursorY)

        if (isTorConnected) {
            accentDotPaint.color = Color.argb(110, 168, 85, 247)
            canvas.drawCircle(2f * density, 2f * density, 7f * density, accentDotPaint)
        }

        canvas.drawPath(arrowPath, pointerFillPaint)
        canvas.drawPath(arrowPath, pointerStrokePaint)
        canvas.restore()
    }
}
