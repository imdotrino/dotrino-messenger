package com.dotrino.messenger

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Matrix
import android.graphics.RectF
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.widget.ImageView

/**
 * An image that zooms: pinch, double tap (in and back out), and drag once it is bigger than the
 * screen. It never zooms out past fitting the screen, and it never leaves a gap on a side that
 * the picture could cover.
 */
@SuppressLint("ClickableViewAccessibility")
class ZoomImageView(context: Context) : ImageView(context) {
    private val m = Matrix()
    private var base = 1f
    private val values = FloatArray(9)
    private val scale get() = m.run { getValues(values); values[Matrix.MSCALE_X] } / base

    init { scaleType = ScaleType.MATRIX }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) { super.onSizeChanged(w, h, oldw, oldh); fit() }

    /** The whole picture, centred: the starting point and where a double tap goes back to. */
    private fun fit() {
        val d = drawable ?: return
        if (width == 0 || height == 0) return
        base = minOf(width.toFloat() / d.intrinsicWidth, height.toFloat() / d.intrinsicHeight)
        m.reset()
        m.postScale(base, base)
        m.postTranslate((width - d.intrinsicWidth * base) / 2, (height - d.intrinsicHeight * base) / 2)
        imageMatrix = m
    }

    private fun zoom(by: Float, x: Float, y: Float) {
        val next = (scale * by).coerceIn(1f, MAX)
        val f = next / scale
        m.postScale(f, f, x, y)
        keepInside()
    }

    /** Where the picture is smaller than the view it stays centred; where bigger, no gap at the edge. */
    private fun keepInside() {
        val d = drawable ?: return
        val r = RectF(0f, 0f, d.intrinsicWidth.toFloat(), d.intrinsicHeight.toFloat()).also { m.mapRect(it) }
        val dx = if (r.width() <= width) width / 2f - r.centerX() else if (r.left > 0) -r.left else if (r.right < width) width - r.right else 0f
        val dy = if (r.height() <= height) height / 2f - r.centerY() else if (r.top > 0) -r.top else if (r.bottom < height) height - r.bottom else 0f
        m.postTranslate(dx, dy)
        imageMatrix = m
    }

    private val scaler = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(g: ScaleGestureDetector): Boolean { zoom(g.scaleFactor, g.focusX, g.focusY); return true }
    })
    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDoubleTap(e: MotionEvent): Boolean { if (scale > 1.01f) fit() else zoom(2.5f, e.x, e.y); return true }
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (scale <= 1.01f) return false
            m.postTranslate(-dx, -dy); keepInside(); return true
        }
    })

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaler.onTouchEvent(event)
        if (!scaler.isInProgress) gestures.onTouchEvent(event)
        return true
    }

    /** Zoomed in: for tests and for the parent to know a drag is the picture's. */
    val zoomed get() = scale > 1.01f

    companion object { const val MAX = 6f }
}
