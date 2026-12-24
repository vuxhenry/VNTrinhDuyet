package com.vntrinhduyet.tv.cursor

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import android.view.animation.DecelerateInterpolator

/**
 * Ultra-lightweight 36dp x 36dp GPU-cached virtual cursor for Google TV.
 *
 * Zero-redraw architecture:
 * - Drawn ONCE into a tiny 36dp x 36dp hardware GPU texture (~5 KB VRAM vs 8-32 MB fullscreen).
 * - Movement updates ONLY `translationX` and `translationY` on the RenderNode:
 *   NEVER calls `invalidate()` or `onDraw()` during D-pad movement or scrolling!
 * - Auto-hides after 3.5s of inactivity for zero overlay cost during video playback.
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

    private var boundsWidth: Int = 1280
    private var boundsHeight: Int = 720
    private var initializedPosition = false

    val containerWidth: Int get() = boundsWidth
    val containerHeight: Int get() = boundsHeight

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
                invalidate() // Only redraws the tiny 36dp texture when Tor status changes
            }
        }

    private val density = resources.displayMetrics.density
    private val autoHideHandler = Handler(Looper.getMainLooper())
    private var lastAutoHideScheduleMs = 0L
    private val autoHideRunnable = Runnable {
        if (isCursorActive) {
            animate().alpha(0f).setDuration(220L).withEndAction {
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
        color = Color.argb(145, 168, 85, 247)
        style = Paint.Style.FILL
    }

    private val arrowPath = Path()
    private val tipOffsetPx = 4f * density

    init {
        isFocusable = false
        isClickable = false
        // Cache ONLY this tiny 36dp x 36dp cursor in a GPU texture — 0ms RenderNode translation!
        setLayerType(LAYER_TYPE_HARDWARE, null)
        buildArrowPath()
    }

    private fun buildArrowPath() {
        val s = 1.12f * density
        arrowPath.reset()
        arrowPath.moveTo(tipOffsetPx, tipOffsetPx)
        arrowPath.lineTo(tipOffsetPx, tipOffsetPx + 21f * s)
        arrowPath.lineTo(tipOffsetPx + 5.2f * s, tipOffsetPx + 16.2f * s)
        arrowPath.lineTo(tipOffsetPx + 10f * s, tipOffsetPx + 24.8f * s)
        arrowPath.lineTo(tipOffsetPx + 13.4f * s, tipOffsetPx + 23f * s)
        arrowPath.lineTo(tipOffsetPx + 8.8f * s, tipOffsetPx + 14.5f * s)
        arrowPath.lineTo(tipOffsetPx + 15.8f * s, tipOffsetPx + 14.5f * s)
        arrowPath.close()
    }

    fun updateBounds(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        boundsWidth = width
        boundsHeight = height
        if (!initializedPosition) {
            initializedPosition = true
            setCursorPosition(width * 0.5f, height * 0.45f)
        } else {
            setCursorPosition(cursorX, cursorY)
        }
    }

    fun revealCursor() {
        val now = SystemClock.uptimeMillis()
        if (visibility != VISIBLE || alpha < 1f) {
            autoHideHandler.removeCallbacks(autoHideRunnable)
            animate().cancel()
            alpha = 1f
            visibility = VISIBLE
            lastAutoHideScheduleMs = now
            autoHideHandler.postDelayed(autoHideRunnable, AUTO_HIDE_DELAY_MS)
        } else if (now - lastAutoHideScheduleMs > 700L) {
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
        val maxX = (boundsWidth - 1).coerceAtLeast(0).toFloat()
        val maxY = (boundsHeight - 1).coerceAtLeast(0).toFloat()
        val clampedX = x.coerceIn(0f, maxX)
        val clampedY = y.coerceIn(0f, maxY)
        revealCursor()
        if (clampedX != cursorX || clampedY != cursorY || translationX != clampedX - tipOffsetPx) {
            cursorX = clampedX
            cursorY = clampedY
            // Pure GPU RenderNode translation — ZERO onDraw() / ZERO invalidate()!
            translationX = clampedX - tipOffsetPx
            translationY = clampedY - tipOffsetPx
        }
    }

    fun triggerClickPulse() {
        revealCursor()
        animate().cancel()
        scaleX = 0.80f
        scaleY = 0.80f
        animate()
            .scaleX(1.0f)
            .scaleY(1.0f)
            .setDuration(140L)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    override fun onDraw(canvas: Canvas) {
        if (isTorConnected) {
            canvas.drawCircle(tipOffsetPx + 2f * density, tipOffsetPx + 2f * density, 6f * density, accentDotPaint)
        }

        canvas.save()
        canvas.translate(1.8f * density, 2.2f * density)
        canvas.drawPath(arrowPath, shadowPaint)
        canvas.restore()

        canvas.drawPath(arrowPath, pointerFillPaint)
        canvas.drawPath(arrowPath, pointerStrokePaint)
    }

    override fun onDetachedFromWindow() {
        cancelAutoHide()
        super.onDetachedFromWindow()
    }

    companion object {
        private const val AUTO_HIDE_DELAY_MS = 3500L
    }
}
