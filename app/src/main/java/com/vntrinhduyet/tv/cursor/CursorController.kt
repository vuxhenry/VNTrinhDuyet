package com.vntrinhduyet.tv.cursor

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.webkit.WebView
import kotlin.math.min

/**
 * Translates Google TV D-pad events into smooth virtual cursor movement,
 * edge auto-scrolling, web-input detection, and reliable top-edge return to the Toolbar.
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
    private var dirX = 0
    private var dirY = 0
    private var holdStartTimeMs = 0L
    private var lastFrameTimeMs = 0L
    private var isMoving = false
    private var topEdgeStuckFrames = 0

    private val density = cursorView.resources.displayMetrics.density

    private val moveRunnable = object : Runnable {
        override fun run() {
            if (!active || (dirX == 0 && dirY == 0)) {
                isMoving = false
                return
            }

            val now = SystemClock.uptimeMillis()
            val dtSec = ((now - lastFrameTimeMs).coerceIn(8L, 48L)) / 1000f
            lastFrameTimeMs = now

            val holdSec = ((now - holdStartTimeMs) / 1000f).coerceAtLeast(0f)
            val accelFactor = 1f + min(holdSec / 0.50f, 1f) * 2.5f

            val baseSpeedDpPerSec = when (speedLevel) {
                1 -> 160f
                3 -> 340f
                else -> 240f
            }
            val stepPx = baseSpeedDpPerSec * density * accelFactor * dtSec

            val curX = cursorView.cursorX
            val curY = cursorView.cursorY
            val maxX = (cursorView.width - 1).coerceAtLeast(0).toFloat()
            val maxY = (cursorView.height - 1).coerceAtLeast(0).toFloat()

            val nextX = (curX + dirX * stepPx).coerceIn(0f, maxX)
            val nextY = (curY + dirY * stepPx).coerceIn(0f, maxY)
            cursorView.setCursorPosition(nextX, nextY)

            // Edge auto-scrolling
            val edgeMargin = 24f * density
            val scrollStep = (stepPx * 1.15f).toInt().coerceAtLeast(12)

            if (dirY > 0 && nextY >= maxY - edgeMargin) {
                if (webView.canScrollVertically(1)) {
                    webView.scrollBy(0, scrollStep)
                }
                topEdgeStuckFrames = 0
            } else if (dirY < 0 && nextY <= edgeMargin) {
                if (canPageScrollUp()) {
                    val beforeScrollY = webView.scrollY
                    webView.scrollBy(0, -scrollStep)
                    // Only count as truly at top if scrollY is already 0 and did not move
                    if (webView.scrollY == 0 && beforeScrollY == 0 && !webView.canScrollVertically(-1)) {
                        topEdgeStuckFrames++
                        if (nextY <= 4f * density && topEdgeStuckFrames >= 6) {
                            jumpToToolbar()
                            return
                        }
                    } else {
                        topEdgeStuckFrames = 0
                    }
                } else if (nextY <= 4f * density) {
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
            }

            if (dirX > 0 && nextX >= maxX - edgeMargin && webView.canScrollHorizontally(1)) {
                webView.scrollBy(scrollStep, 0)
            } else if (dirX < 0 && nextX <= edgeMargin && webView.canScrollHorizontally(-1)) {
                webView.scrollBy(-scrollStep, 0)
            }

            handler.postDelayed(this, 16L)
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
        isMoving = false
        topEdgeStuckFrames = 0
        handler.removeCallbacks(moveRunnable)
    }

    fun handleKeyEvent(event: KeyEvent): Boolean {
        if (!active) return false

        val keyCode = event.keyCode
        val action = event.action

        // Page scrolling keys on TV remotes
        if (action == KeyEvent.ACTION_DOWN) {
            when (keyCode) {
                KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                    webView.scrollBy(0, (webView.height * 0.65f).toInt())
                    return true
                }
                KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_MEDIA_REWIND -> {
                    webView.scrollBy(0, -(webView.height * 0.65f).toInt())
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
                        when (keyCode) {
                            KeyEvent.KEYCODE_DPAD_UP -> {
                                // Only jump to Toolbar if cursor is at top edge AND webpage is already scrolled to top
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
                        if (!isMoving) {
                            isMoving = true
                            val now = SystemClock.uptimeMillis()
                            holdStartTimeMs = now
                            lastFrameTimeMs = now
                            nudgeSingleStep()
                            handler.postDelayed(moveRunnable, 16L)
                        }
                    }
                    return true
                } else if (action == KeyEvent.ACTION_UP) {
                    when (keyCode) {
                        KeyEvent.KEYCODE_DPAD_UP -> if (dirY < 0) dirY = 0
                        KeyEvent.KEYCODE_DPAD_DOWN -> if (dirY > 0) dirY = 0
                        KeyEvent.KEYCODE_DPAD_LEFT -> if (dirX < 0) dirX = 0
                        KeyEvent.KEYCODE_DPAD_RIGHT -> if (dirX > 0) dirX = 0
                    }
                    if (dirX == 0 && dirY == 0) {
                        stopMovement()
                    }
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
        cursorView.triggerClickRipple()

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
