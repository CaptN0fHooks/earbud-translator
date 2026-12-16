package com.captn0fhooks.earbudtranslator

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View

/**
 * Animated EQ-style meter. Feed it band levels (0..1) from the Rust spectrum
 * analyzer; bars jump up instantly and fall back smoothly.
 */
class EqView(context: Context, barColor: Int, private val bands: Int = 12) : View(context) {

    var barColor: Int = barColor
        set(v) { field = v; postInvalidateOnAnimation() }

    private val target = FloatArray(bands)
    private val shown = FloatArray(bands)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val density = resources.displayMetrics.density

    /** Called from any thread. */
    fun push(levels: FloatArray?) {
        if (levels == null) return
        synchronized(target) {
            for (i in 0 until bands) target[i] = maxOf(target[i], levels.getOrElse(i) { 0f })
        }
        postInvalidateOnAnimation()
    }

    fun clear() {
        synchronized(target) { target.fill(0f) }
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        var moving = false
        synchronized(target) {
            for (i in 0 until bands) {
                shown[i] = if (target[i] > shown[i]) target[i] else maxOf(target[i], shown[i] - 0.06f)
                target[i] *= 0.82f // decay so bars fall when sound stops
                if (shown[i] > 0.01f) moving = true
            }
        }
        val gap = 3 * density
        val barW = (width - gap * (bands - 1)) / bands
        val minH = 3 * density
        for (i in 0 until bands) {
            val h = minH + (height - minH) * shown[i].coerceIn(0f, 1f)
            val left = i * (barW + gap)
            rect.set(left, height - h, left + barW, height.toFloat())
            // Faint when quiet, full color when loud.
            paint.color = barColor
            paint.alpha = (70 + 185 * shown[i].coerceIn(0f, 1f)).toInt()
            canvas.drawRoundRect(rect, barW / 3, barW / 3, paint)
        }
        if (moving) postInvalidateOnAnimation()
    }
}
