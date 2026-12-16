package com.voicedive.app

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.view.View

/** Full-screen, touch-through layer: glowing edge while working, and a ring where it taps. */
class GlowView(ctx: Context) : View(ctx) {
    private val density = ctx.resources.displayMetrics.density
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 6 * density
    }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4 * density
        color = Color.WHITE
    }
    private val ringFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFF1E88E5.toInt()
    }
    private val rect = RectF()
    private var glowing = false
    private var phase = 0f
    private var ringX = 0f
    private var ringY = 0f
    private var ringStart = 0L

    private val anim = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 1400
        repeatCount = ValueAnimator.INFINITE
        repeatMode = ValueAnimator.REVERSE
        addUpdateListener {
            phase = it.animatedValue as Float
            invalidate()
        }
    }

    fun startGlow() {
        glowing = true
        if (!anim.isStarted) anim.start()
        invalidate()
    }

    fun stopGlow() {
        glowing = false
        anim.cancel()
        invalidate()
    }

    /** x, y in screen pixels. */
    fun showTap(x: Float, y: Float) {
        val loc = IntArray(2)
        getLocationOnScreen(loc)
        ringX = x - loc[0]
        ringY = y - loc[1]
        ringStart = SystemClock.uptimeMillis()
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        edge.shader = LinearGradient(
            0f, 0f, w.toFloat(), h.toFloat(),
            intArrayOf(0xFF42A5F5.toInt(), 0xFFAB47BC.toInt(), 0xFFFF7043.toInt(), 0xFF42A5F5.toInt()),
            null, Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(c: Canvas) {
        super.onDraw(c)
        if (glowing) {
            val inset = edge.strokeWidth / 2
            rect.set(inset, inset, width - inset, height - inset)
            edge.alpha = (110 + 145 * phase).toInt()
            c.drawRoundRect(rect, 28 * density, 28 * density, edge)
        }
        val t = (SystemClock.uptimeMillis() - ringStart) / 700f
        if (ringStart > 0 && t < 1f) {
            val r = (16 + 28 * t) * density
            ringFill.alpha = ((1 - t) * 90).toInt()
            ring.alpha = ((1 - t) * 255).toInt()
            c.drawCircle(ringX, ringY, r, ringFill)
            c.drawCircle(ringX, ringY, r, ring)
            postInvalidateOnAnimation()
        }
    }
}
