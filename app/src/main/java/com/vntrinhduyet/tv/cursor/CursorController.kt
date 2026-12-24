package com.vntrinhduyet.tv.cursor

import android.animation.ObjectAnimator
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Choreographer
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.animation.DecelerateInterpolator
import android.webkit.WebView
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.pow

/**
 * VSync-synchronized (Choreographer) Google TV D-pad virtual cursor & smooth scrolling controller.
 *
 * Smoothness optimizations:
 * - Drives cursor & edge-scrolling on exact hardware VSync ticks (zero Handler.postDelayed judder)
 * - Sub-pixel fractional scroll accumulator for uniform frame-to-frame motion
 * - Gentle kinetic deceleration (glide) when releasing D-pad after scrolling
 * - Only jumps to Toolbar when webpage is truly scrolled to the very top
 */
class CursorController(
    private val cursorView: VirtualCursorView,
    private val webView: WebView,
    private val onRequestToolbarFocus: () -> Unit,
    private val onWebInputFocusChanged: (Boolean) -> Unit
) {
    var speedLevel: Int = 2 // 1 = Slow, 2 = Normal, 3 = Fast

    private var active: Boolean = false
    val isActive: Boolean get() = active

    private val handler = Handler(Looper.getMainLooper())
    private val choreographer = Choreographer.getInstance()

    private var dirX = 0
    private var dirY = 0
    private var holdStartTimeNanos = 0L
    private var lastFrameTimeNanos = 0L
    private var isLoopRunning = false
    private var topEdgeStuckFrames = 0

    // Sub-pixel scroll accumulators & kinetic glide velocity (px/sec)
    private var scrollRemX = 0f
    private var scrollRemY = 0f
    private var scrollVelX = 0f
    private var scrollVelY = 0f
    private var pageScrollAnimator: ObjectAnimator? = null

    private val density = cursorView.resources.displayMetrics.density

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!active) {
                isLoopRunning = false
                return
            }

            val dtSec = if (lastFrameTimeNanos == 0L) {
                1f / 60f
            } else {
                ((frameTimeNanos - lastFrameTimeNanos) / 1_000_000_000f).coerceIn(0.004f, 0.04f)
            }
            lastFrameTimeNanos = frameTimeNanos

            val hasInput = (dirX != 0 || dirY != 0)
            var keepRunning = false

            if (hasInput) {
                keepRunning = true
                val holdSec = ((frameTimeNanos - holdStartTimeNanos) / 1_000_000_000f).coerceAtLeast(0f)
                // Smooth quadratic ease-in acceleration
                val t = min(holdSec / 0.55f, 1f)
                val accelFactor = 1f + (t * t * 2.4f)

                val baseSpeedDpPerSec = when (speedLevel) {
                    1 -> 165f
                    3 -> 340f
                    else -> 245f
                }
                val speedPxPerSec = baseSpeedDpPerSec * density * accelFactor
                val stepPx = speedPxPerSec * dtSec

                val curX = cursorView.cursorX
                val curY = cursorView.cursorY
                val maxX = (cursorView.containerWidth - 1).coerceAtLeast(0).toFloat()
                val maxY = (cursorView.containerHeight - 1).coerceAtLeast(0).toFloat()

                val nextX = (curX + dirX * stepPx).coerceIn(0f, maxX)
                val nextY = (curY + dirY * stepPx).coerceIn(0f, maxY)
                cursorView.setCursorPosition(nextX, nextY)

                // Smooth VSync edge scrolling with sub-pixel precision
                val edgeMargin = 26f * density
                val targetScrollSpeed = speedPxPerSec * 1.45f

                if (dirY > 0 && nextY >= maxY - edgeMargin) {
                    if (webView.canScrollVertically(1)) {
                        scrollVelY = lerp(scrollVelY, targetScrollSpeed, 0.28f)
                        applySubPixelScrollY(scrollVelY * dtSec)
                    } else {
                        scrollVelY = 0f
                    }
                    topEdgeStuckFrames = 0
                } else if (dirY < 0 && nextY <= edgeMargin) {
                    if (canPageScrollUp()) {
                        val beforeScrollY = webView.scrollY
                        scrollVelY = lerp(scrollVelY, -targetScrollSpeed, 0.28f)
                        applySubPixelScrollY(scrollVelY * dtSec)
                        if (webView.scrollY == 0 && beforeScrollY == 0 && !webView.canScrollVertically(-1)) {
                            scrollVelY = 0f
                            topEdgeStuckFrames++
                            if (nextY <= 4f * density && topEdgeStuckFrames >= 6) {
                                jumpToToolbar()
                                return
                            }
                        } else {
                            topEdgeStuckFrames = 0
                        }
                    } else if (nextY <= 4f * density) {
                        scrollVelY = 0f
                        topEdgeStuckFrames++
                        if (topEdgeStuckFrames >= 6) {
                            jumpToToolbar()
                            return
                        }
                    } else {
                        topEdgeStuckFrames = 0
                    }
                } else {
                    topEdgeStuckFrames = 0
                    scrollVelY = 0f
                }

                if (dirX > 0 && nextX >= maxX - edgeMargin && webView.canScrollHorizontally(1)) {
                    scrollVelX = lerp(scrollVelX, targetScrollSpeed, 0.28f)
                    applySubPixelScrollX(scrollVelX * dtSec)
                } else if (dirX < 0 && nextX <= edgeMargin && webView.canScrollHorizontally(-1)) {
                    scrollVelX = lerp(scrollVelX, -targetScrollSpeed, 0.28f)
                    applySubPixelScrollX(scrollVelX * dtSec)
                } else {
                    scrollVelX = 0f
                }
            } else {
                // Smooth kinetic glide (deceleration) when D-pad is released after scrolling
                val damping = 0.82f.pow(dtSec * 60f)
                if (abs(scrollVelY) > 25f) {
                    scrollVelY *= damping
                    val canContinue = if (scrollVelY > 0) webView.canScrollVertically(1) else canPageScrollUp()
                    if (canContinue) {
                        applySubPixelScrollY(scrollVelY * dtSec)
                        keepRunning = true
                    } else {
                        scrollVelY = 0f
                        scrollRemY = 0f
                    }
                } else {
                    scrollVelY = 0f
                    scrollRemY = 0f
                }

                if (abs(scrollVelX) > 25f) {
                    scrollVelX *= damping
                    val canContinue = if (scrollVelX > 0) webView.canScrollHorizontally(1) else webView.canScrollHorizontally(-1)
                    if (canContinue) {
                        applySubPixelScrollX(scrollVelX * dtSec)
                        keepRunning = true
                    } else {
                        scrollVelX = 0f
                        scrollRemX = 0f
                    }
                } else {
                    scrollVelX = 0f
                    scrollRemX = 0f
                }
            }

            if (keepRunning) {
                choreographer.postFrameCallback(this)
            } else {
                isLoopRunning = false
                lastFrameTimeNanos = 0L
            }
        }
    }

    private fun applySubPixelScrollY(deltaPx: Float) {
        scrollRemY += deltaPx
        val intDelta = scrollRemY.toInt()
        if (intDelta != 0) {
            scrollRemY -= intDelta
            webView.scrollBy(0, intDelta)
        }
    }

    private fun applySubPixelScrollX(deltaPx: Float) {
        scrollRemX += deltaPx
        val intDelta = scrollRemX.toInt()
        if (intDelta != 0) {
            scrollRemX -= intDelta
            webView.scrollBy(intDelta, 0)
        }
    }

    private fun lerp(a: Float, b: Float, f: Float): Float = a + (b - a) * f

    private fun ensureLoopRunning() {
        if (!isLoopRunning) {
            isLoopRunning = true
            lastFrameTimeNanos = 0L
            choreographer.postFrameCallback(frameCallback)
        }
    }

    private fun smoothScrollByPage(deltaY: Int) {
        pageScrollAnimator?.cancel()
        val startY = webView.scrollY
        val targetY = (startY + deltaY).coerceAtLeast(0)
        pageScrollAnimator = ObjectAnimator.ofInt(webView, "scrollY", startY, targetY).apply {
            duration = 280L
            interpolator = DecelerateInterpolator(1.8f)
            start()
        }
    }

    private fun canPageScrollUp(): Boolean {
        return webView.scrollY > 0 || webView.canScrollVertically(-1)
    }

    private fun jumpToToolbar() {
        stopMovement()
        setActive(false)
        onRequestToolbarFocus()
    }

    fun setActive(enabled: Boolean) {
        active = enabled
        cursorView.isCursorActive = enabled
        if (!enabled) {
            stopMovement()
        }
    }

    fun stopMovement() {
        dirX = 0
        dirY = 0
        scrollVelX = 0f
        scrollVelY = 0f
        scrollRemX = 0f
        scrollRemY = 0f
        topEdgeStuckFrames = 0
        isLoopRunning = false
        lastFrameTimeNanos = 0L
        choreographer.removeFrameCallback(frameCallback)
        pageScrollAnimator?.cancel()
    }

    fun handleKeyEvent(event: KeyEvent): Boolean {
        if (!active) return false

        val keyCode = event.keyCode
        val action = event.action

        // Smooth page scrolling keys on TV remotes
        if (action == KeyEvent.ACTION_DOWN) {
            when (keyCode) {
                KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                    smoothScrollByPage((webView.height * 0.65f).toInt())
                    return true
                }
                KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_MEDIA_REWIND -> {
                    smoothScrollByPage(-(webView.height * 0.65f).toInt())
                    return true
                }
            }
        }

        // D-pad movement
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (action == KeyEvent.ACTION_DOWN) {
                    if (event.repeatCount == 0) {
                        pageScrollAnimator?.cancel()
                        when (keyCode) {
                            KeyEvent.KEYCODE_DPAD_UP -> {
                                if (cursorView.cursorY <= 8f * density && !canPageScrollUp()) {
                                    jumpToToolbar()
                                    return true
                                }
                                dirY = -1
                            }
                            KeyEvent.KEYCODE_DPAD_DOWN -> dirY = 1
                            KeyEvent.KEYCODE_DPAD_LEFT -> dirX = -1
                            KeyEvent.KEYCODE_DPAD_RIGHT -> dirX = 1
                        }
                        holdStartTimeNanos = System.nanoTime()
                        nudgeSingleStep()
                        ensureLoopRunning()
                    }
                    return true
                } else if (action == KeyEvent.ACTION_UP) {
                    when (keyCode) {
                        KeyEvent.KEYCODE_DPAD_UP -> if (dirY < 0) dirY = 0
                        KeyEvent.KEYCODE_DPAD_DOWN -> if (dirY > 0) dirY = 0
                        KeyEvent.KEYCODE_DPAD_LEFT -> if (dirX < 0) dirX = 0
                        KeyEvent.KEYCODE_DPAD_RIGHT -> if (dirX > 0) dirX = 0
                    }
                    // Let Choreographer smoothly glide scrollVel to 0 if scrolling was active
                    return true
                }
            }

            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    performClickAtCursor()
                    return true
                } else if (action == KeyEvent.ACTION_UP) {
                    return true
                }
            }
        }

        return false
    }

    private fun nudgeSingleStep() {
        val nudgePx = when (speedLevel) {
            1 -> 6f * density
            3 -> 14f * density
            else -> 10f * density
        }
        cursorView.setCursorPosition(
            cursorView.cursorX + dirX * nudgePx,
            cursorView.cursorY + dirY * nudgePx
        )
    }

    fun performClickAtCursor() {
        val x = cursorView.cursorX
        val y = cursorView.cursorY
        cursorView.triggerClickPulse()

        if (!webView.hasFocus()) {
            webView.requestFocus()
        }

        val downTime = SystemClock.uptimeMillis()
        val downEvent = MotionEvent.obtain(
            downTime,
            downTime,
            MotionEvent.ACTION_DOWN,
            x,
            y,
            0
        ).apply {
            source = InputDevice.SOURCE_TOUCHSCREEN
        }

        val upEvent = MotionEvent.obtain(
            downTime,
            downTime + 55L,
            MotionEvent.ACTION_UP,
            x,
            y,
            0
        ).apply {
            source = InputDevice.SOURCE_TOUCHSCREEN
        }

        webView.dispatchTouchEvent(downEvent)
        handler.postDelayed({
            webView.dispatchTouchEvent(upEvent)
            downEvent.recycle()
            upEvent.recycle()

            handler.postDelayed({
                checkWebInputFocus()
            }, 170L)
        }, 55L)
    }

    private fun checkWebInputFocus() {
        val js = """
            (function() {
                var el = document.activeElement;
                if (!el) return false;
                var tag = (el.tagName || '').toUpperCase();
                if (tag === 'TEXTAREA') return !el.disabled && !el.readOnly;
                if (tag === 'INPUT') {
                    var t = (el.type || 'text').toLowerCase();
                    var nonText = ['button','submit','reset','checkbox','radio','file','image','range','color','hidden'];
                    return nonText.indexOf(t) === -1 && !el.disabled && !el.readOnly;
                }
                return !!el.isContentEditable;
            })();
        """.trimIndent()
        webView.evaluateJavascript(js) { result ->
            val isEditable = result?.trim()?.equals("true", ignoreCase = true) == true
            onWebInputFocusChanged(isEditable)
        }
    }
}
