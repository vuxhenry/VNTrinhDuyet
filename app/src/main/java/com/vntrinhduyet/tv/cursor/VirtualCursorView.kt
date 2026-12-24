package com.vntrinhduyet.tv.cursor

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.View
import android.view.animation.DecelerateInterpolator

/**
 * Hardware-accelerated virtual mouse cursor overlay for Google TV D-pad browsing.
 *
 * Performance optimizations for low-spec Google TV devices:
 * - 100% GPU hardware-accelerated (no LAYER_TYPE_SOFTWARE / no fullscreen software bitmap!)
 * - Auto-hides after 3.5s of inactivity so video playback (YouTube) has zero overlay overhead
 * - Crisp offset shadow path instead of expensive software blur shadowLayer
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
            if (value) {
                revealCursor()
            } else {
                cancelAutoHide()
                visibility = GONE
            }
        }

    var isTorConnected: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                if (visibility == VISIBLE) invalidate()
            }
        }

    private var rippleRadius: Float = 0f
    private var rippleAlpha: Int = 0
    private var rippleAnimator: ValueAnimator? = null

    private val density = resources.displayMetrics.density
    private val autoHideHandler = Handler(Looper.getMainLooper())
    private var lastAutoHideScheduleMs = 0L
    private val autoHideRunnable = Runnable {
        if (isCursorActive) {
            animate().alpha(0f).setDuration(250L).withEndAction {
                if (alpha == 0f) visibility = GONE
            }.start()
        }
    }

    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(120, 0, 0, 0)
        style = Paint.Style.FILL
    }

    private val pointerFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }

    private val pointerStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#0F172A")
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * density
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }

    private val accentDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(130, 168, 85, 247)
        style = Paint.Style.FILL
    }

    private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FACC15")
        style = Paint.Style.STROKE
        strokeWidth = 3f * density
    }

    private val arrowPath = Path()

    init {
        isFocusable = false
        isClickable = false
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

    fun revealCursor() {
        val now = android.os.SystemClock.uptimeMillis()
        if (visibility != VISIBLE || alpha < 1f) {
            autoHideHandler.removeCallbacks(autoHideRunnable)
            animate().cancel()
            alpha = 1f
            visibility = VISIBLE
            lastAutoHideScheduleMs = now
            autoHideHandler.postDelayed(autoHideRunnable, AUTO_HIDE_DELAY_MS)
        } else if (now - lastAutoHideScheduleMs > 600L) {
            // Throttle rescheduling so 60Hz movement doesn't churn Handler queue every frame
            lastAutoHideScheduleMs = now
            autoHideHandler.removeCallbacks(autoHideRunnable)
            autoHideHandler.postDelayed(autoHideRunnable, AUTO_HIDE_DELAY_MS)
        }
    }

    private fun cancelAutoHide() {
        autoHideHandler.removeCallbacks(autoHideRunnable)
        animate().cancel()
    }

    fun setCursorPosition(x: Float, y: Float) {
        val maxX = (width - 1).coerceAtLeast(0).toFloat()
        val maxY = (height - 1).coerceAtLeast(0).toFloat()
        val clampedX = x.coerceIn(0f, maxX)
        val clampedY = y.coerceIn(0f, maxY)
        revealCursor()
        // Avoid redundant fullscreen overlay redraws when cursor is pinned at the edge during scrolling
        if (clampedX != cursorX || clampedY != cursorY) {
            cursorX = clampedX
            cursorY = clampedY
            invalidate()
        }
    }

    fun triggerClickRipple() {
        revealCursor()
        rippleAnimator?.cancel()
        ripplePaint.color = if (isTorConnected) {
            Color.parseColor("#C084FC")
        } else {
            Color.parseColor("#FACC15")
        }
        rippleAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 220L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                val frac = anim.animatedValue as Float
                rippleRadius = (4f + 20f * frac) * density
                rippleAlpha = ((1f - frac) * 220).toInt().coerceIn(0, 255)
                invalidate()
            }
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        if (rippleAlpha > 0) {
            ripplePaint.alpha = rippleAlpha
            canvas.drawCircle(cursorX, cursorY, rippleRadius, ripplePaint)
        }

        canvas.save()
        canvas.translate(cursorX, cursorY)

        if (isTorConnected) {
            canvas.drawCircle(2f * density, 2f * density, 7f * density, accentDotPaint)
        }

        // Fast GPU-accelerated drop shadow (no software blur)
        canvas.save()
        canvas.translate(2f * density, 2.5f * density)
        canvas.drawPath(arrowPath, shadowPaint)
        canvas.restore()

        canvas.drawPath(arrowPath, pointerFillPaint)
        canvas.drawPath(arrowPath, pointerStrokePaint)
        canvas.restore()
    }

    override fun onDetachedFromWindow() {
        cancelAutoHide()
        rippleAnimator?.cancel()
        super.onDetachedFromWindow()
    }

    companion object {
        private const val AUTO_HIDE_DELAY_MS = 3500L
    }
}
