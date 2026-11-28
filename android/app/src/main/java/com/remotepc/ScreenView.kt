package com.remotepc

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Renders the remote desktop and turns touches into mouse input.
 *
 * Two gesture modes, because one gesture set cannot serve both purposes
 * unambiguously on a touch screen: TOUCH sends input to the PC, PAN moves and
 * zooms the local viewport. A single toolbar toggle switches them, which is
 * far more predictable than trying to infer intent from finger movement.
 */
class ScreenView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    enum class Mode { TOUCH, PAN }

    interface InputSink {
        fun sendInput(bytes: ByteArray)
    }

    var sink: InputSink? = null
    var mode = Mode.TOUCH
    var showCursor = true

    private val bmpLock = Any()
    private var bitmap: Bitmap? = null
    private var bmpCanvas: Canvas? = null
    private var imgW = 0
    private var imgH = 0
    private var cursorX = -1
    private var cursorY = -1

    private var scale = 1f
    private var offX = 0f
    private var offY = 0f
    private var userAdjusted = false

    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val cursorFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val cursorEdge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK; style = Paint.Style.STROKE; strokeWidth = 2f
    }
    private val cursorPath = Path()

    private val touchSlop = 12f * resources.displayMetrics.density
    private val longPressMs = 500L
    private val doubleTapMs = 300L
    private val scrollStepPx = 45f * resources.displayMetrics.density

    private var downX = 0f
    private var downY = 0f
    private var downTime = 0L
    private var moved = false
    private var dragging = false
    private var longPressFired = false
    private var lastUpTime = 0L
    private var lastUpX = 0f
    private var lastUpY = 0f
    private var lastSentMove = 0L
    private var scrollAccum = 0f
    private var twoFinger = false
    private var lastTwoY = 0f
    private var lastTwoX = 0f
    private var panLastX = 0f
    private var panLastY = 0f

    private val longPressRunnable = Runnable {
        if (!moved && !dragging) {
            longPressFired = true
            val (ix, iy) = toImage(downX, downY) ?: return@Runnable
            send(Proto.down(Proto.BTN_RIGHT, ix, iy))
            send(Proto.up(Proto.BTN_RIGHT, ix, iy))
            performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
        }
    }

    private val scaleDetector = ScaleGestureDetector(context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                val old = scale
                scale = (scale * d.scaleFactor).coerceIn(minScale() * 0.5f, 8f)
                // Zoom about the pinch focus so the content under the fingers
                // stays put, rather than about the top-left corner.
                offX = d.focusX - (d.focusX - offX) * (scale / old)
                offY = d.focusY - (d.focusY - offY) * (scale / old)
                userAdjusted = true
                invalidate()
                return true
            }
        })

    // ------------------------------------------------------------ frames --

    /** Called on the socket thread. */
    fun applyFrame(f: Proto.Frame) {
        synchronized(bmpLock) {
            var bmp = bitmap
            if (bmp == null || imgW != f.w || imgH != f.h) {
                bmp?.recycle()
                bmp = Bitmap.createBitmap(f.w, f.h, Bitmap.Config.RGB_565)
                bitmap = bmp
                bmpCanvas = Canvas(bmp)
                imgW = f.w; imgH = f.h
                post { if (!userAdjusted) fitToScreen() }
            }
            val c = bmpCanvas ?: return
            val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 }
            for (t in f.tiles) {
                val tile = try {
                    BitmapFactory.decodeByteArray(t.jpeg, t.off, t.len, opts)
                } catch (_: Throwable) { null } ?: continue
                c.drawBitmap(tile, t.x.toFloat(), t.y.toFloat(), null)
                tile.recycle()
            }
            cursorX = f.cursorX
            cursorY = f.cursorY
        }
        postInvalidateOnAnimation()
    }

    fun hasImage(): Boolean = synchronized(bmpLock) { bitmap != null }

    private fun minScale(): Float {
        if (imgW == 0 || imgH == 0 || width == 0) return 1f
        return min(width.toFloat() / imgW, height.toFloat() / imgH)
    }

    fun fitToScreen() {
        if (imgW == 0 || width == 0) return
        scale = minScale()
        offX = (width - imgW * scale) / 2f
        offY = (height - imgH * scale) / 2f
        userAdjusted = false
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        if (!userAdjusted) fitToScreen() else clampOffsets()
    }

    private fun clampOffsets() {
        if (imgW == 0) return
        val sw = imgW * scale
        val sh = imgH * scale
        offX = if (sw <= width) (width - sw) / 2f else offX.coerceIn(width - sw, 0f)
        offY = if (sh <= height) (height - sh) / 2f else offY.coerceIn(height - sh, 0f)
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Color.rgb(18, 18, 20))
        synchronized(bmpLock) {
            val bmp = bitmap ?: return
            canvas.save()
            canvas.translate(offX, offY)
            canvas.scale(scale, scale)
            canvas.drawBitmap(bmp, 0f, 0f, paint)
            canvas.restore()

            if (showCursor && cursorX >= 0 && cursorY >= 0) {
                val cx = offX + cursorX * scale
                val cy = offY + cursorY * scale
                val s = 10f * resources.displayMetrics.density
                cursorPath.reset()
                cursorPath.moveTo(cx, cy)
                cursorPath.lineTo(cx, cy + s)
                cursorPath.lineTo(cx + s * 0.28f, cy + s * 0.74f)
                cursorPath.lineTo(cx + s * 0.52f, cy + s * 1.16f)
                cursorPath.lineTo(cx + s * 0.72f, cy + s * 1.06f)
                cursorPath.lineTo(cx + s * 0.48f, cy + s * 0.66f)
                cursorPath.lineTo(cx + s * 0.76f, cy + s * 0.62f)
                cursorPath.close()
                canvas.drawPath(cursorPath, cursorFill)
                canvas.drawPath(cursorPath, cursorEdge)
            }
        }
    }

    // ----------------------------------------------------------- gestures --

    private fun toImage(vx: Float, vy: Float): Pair<Int, Int>? {
        if (imgW == 0 || scale <= 0f) return null
        val ix = ((vx - offX) / scale).toInt().coerceIn(0, imgW - 1)
        val iy = ((vy - offY) / scale).toInt().coerceIn(0, imgH - 1)
        return Pair(ix, iy)
    }

    private fun send(b: ByteArray) { sink?.sendInput(b) }

    private fun sendMoveThrottled(vx: Float, vy: Float, force: Boolean = false) {
        val now = System.currentTimeMillis()
        // ~40 moves/sec is smooth to the eye and keeps the uplink tiny.
        if (!force && now - lastSentMove < 25) return
        lastSentMove = now
        val (ix, iy) = toImage(vx, vy) ?: return
        send(Proto.move(ix, iy))
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (mode == Mode.PAN) return handlePan(event)
        return handleTouchMode(event)
    }

    private fun handlePan(e: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { panLastX = e.x; panLastY = e.y }
            MotionEvent.ACTION_MOVE -> if (!scaleDetector.isInProgress && e.pointerCount == 1) {
                offX += e.x - panLastX
                offY += e.y - panLastY
                panLastX = e.x; panLastY = e.y
                userAdjusted = true
                clampOffsets()
                invalidate()
            }
            MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP -> {
                clampOffsets(); invalidate()
            }
        }
        return true
    }

    private fun handleTouchMode(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x; downY = e.y
                downTime = System.currentTimeMillis()
                moved = false; longPressFired = false; twoFinger = false
                scrollAccum = 0f

                // A second tap landing quickly in the same spot begins a drag:
                // this is how you drag a window or select text with one finger.
                val quick = downTime - lastUpTime < doubleTapMs
                val near = abs(e.x - lastUpX) < touchSlop * 2 && abs(e.y - lastUpY) < touchSlop * 2
                if (quick && near) {
                    dragging = true
                    val (ix, iy) = toImage(e.x, e.y) ?: return true
                    send(Proto.down(Proto.BTN_LEFT, ix, iy))
                } else {
                    dragging = false
                    sendMoveThrottled(e.x, e.y, force = true)
                    postDelayed(longPressRunnable, longPressMs)
                }
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                removeCallbacks(longPressRunnable)
                if (e.pointerCount == 2) {
                    twoFinger = true
                    if (dragging) {
                        val (ix, iy) = toImage(e.x, e.y) ?: Pair(-1, -1)
                        send(Proto.up(Proto.BTN_LEFT, ix, iy))
                        dragging = false
                    }
                    lastTwoY = (e.getY(0) + e.getY(1)) / 2f
                    lastTwoX = (e.getX(0) + e.getX(1)) / 2f
                    scrollAccum = 0f
                }
            }

            MotionEvent.ACTION_MOVE -> {
                if (twoFinger && e.pointerCount >= 2) {
                    val cy = (e.getY(0) + e.getY(1)) / 2f
                    scrollAccum += cy - lastTwoY
                    lastTwoY = cy
                    lastTwoX = (e.getX(0) + e.getX(1)) / 2f
                    while (abs(scrollAccum) >= scrollStepPx) {
                        val dir = if (scrollAccum > 0) 1 else -1
                        send(Proto.scroll(dir))       // finger down = content down = wheel up
                        scrollAccum -= dir * scrollStepPx
                    }
                    return true
                }
                if (abs(e.x - downX) > touchSlop || abs(e.y - downY) > touchSlop) {
                    if (!moved) { moved = true; removeCallbacks(longPressRunnable) }
                }
                if (moved || dragging) sendMoveThrottled(e.x, e.y)
            }

            MotionEvent.ACTION_POINTER_UP -> {
                if (e.pointerCount <= 2) scrollAccum = 0f
            }

            MotionEvent.ACTION_UP -> {
                removeCallbacks(longPressRunnable)
                val dur = System.currentTimeMillis() - downTime
                val (ix, iy) = toImage(e.x, e.y) ?: Pair(-1, -1)

                if (dragging) {
                    send(Proto.up(Proto.BTN_LEFT, ix, iy))
                    dragging = false
                } else if (!twoFinger && !longPressFired && !moved && dur < longPressMs) {
                    send(Proto.move(ix, iy))
                    send(Proto.down(Proto.BTN_LEFT, ix, iy))
                    send(Proto.up(Proto.BTN_LEFT, ix, iy))
                } else if (!twoFinger && moved) {
                    sendMoveThrottled(e.x, e.y, force = true)
                }
                lastUpTime = System.currentTimeMillis()
                lastUpX = e.x; lastUpY = e.y
                twoFinger = false
            }

            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPressRunnable)
                if (dragging) {
                    val (ix, iy) = toImage(e.x, e.y) ?: Pair(-1, -1)
                    send(Proto.up(Proto.BTN_LEFT, ix, iy))
                    dragging = false
                }
                twoFinger = false
            }
        }
        return true
    }

    fun zoomBy(factor: Float) {
        val old = scale
        scale = (scale * factor).coerceIn(minScale() * 0.5f, 8f)
        offX = width / 2f - (width / 2f - offX) * (scale / old)
        offY = height / 2f - (height / 2f - offY) * (scale / old)
        userAdjusted = true
        clampOffsets()
        invalidate()
    }

    fun release() {
        synchronized(bmpLock) {
            bitmap?.recycle(); bitmap = null; bmpCanvas = null; imgW = 0; imgH = 0
        }
    }
}
