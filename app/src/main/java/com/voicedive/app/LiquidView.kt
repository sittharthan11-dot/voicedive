package com.voicedive.app

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RuntimeShader
import android.graphics.Typeface
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.text.TextPaint
import android.text.TextUtils
import android.view.View
import android.annotation.TargetApi
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/** The tiny characters that pop out of the notification card. Order matches "kind" in liquid.agsl. */
enum class Friend { BUNNY, BEAR, KITTEN, FROG }

/**
 * Full-screen, touch-through layer that draws the liquid mic. At rest a small liquid creature
 * swirls around the mic; [notify] makes the mic flow up under the status bar, open into a card
 * and let a [Friend] pop out, then flow home.
 *
 * All positions are in "units" (about 1.1 dp). Only the area around the liquid is drawn, and
 * nothing is redrawn while it rests, to save battery.
 */
@TargetApi(Build.VERSION_CODES.TIRAMISU)
class LiquidView(ctx: Context, private val dock: View, private val onUnsupported: (String) -> Unit) : View(ctx) {
    private enum class Mode { DOCK, LISTEN, GATHER, RISE, OPEN, SHOW, HIDE, FALL }

    private class Spring(var x: Float, val k: Float, val d: Float) {
        var v = 0f
        var t = x
        fun step(dt: Float) {
            v += ((t - x) * k - v * d) * dt
            x += v * dt
        }
    }

    private class Note(val friend: Friend, val title: String, val text: String)

    private companion object {
        const val DT = 1f / 120f
        const val BALLS = 8
        const val HISTORY = 40
        const val CARD_HALF_W = 166f
        const val CARD_HALF_H = 30f
        const val PAD = 42f
        const val FRIEND = 35f
        val RING_R = floatArrayOf(16f, 14.5f, 13f, 11.5f, 10f, 8f, 6f, 4f)
        val EDGE_R = floatArrayOf(10f, 9.5f, 8.5f, 7.5f, 6.5f, 5.5f, 4.5f, 3f)
    }

    private val unit = ctx.resources.displayMetrics.density * 1.1f
    private val shader = RuntimeShader(ctx.assets.open("liquid.agsl").bufferedReader().use { it.readText() })
    private val paint = Paint().apply { shader = this@LiquidView.shader }
    private val white = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 2.8f
        strokeCap = Paint.Cap.ROUND
    }
    private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 15.5f * unit
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 15f * unit
    }
    private val micCup = Path().apply {
        moveTo(-9f, -1f)
        cubicTo(-9f, 11f, 9f, 11f, 9f, -1f)
        moveTo(0f, 8f)
        lineTo(0f, 13f)
    }
    private val power = ctx.getSystemService(PowerManager::class.java)

    private var mode = Mode.DOCK
    private var mt = 0f
    private var time = 0f
    private var next: Note? = null
    private var note: Note? = null
    private var listening = false
    private var working = false
    private var voice = 0f
    private var bon = 0f
    private var txt = 0f
    private var eyes = 1f
    private var theta = 0f

    private var homeX = 0f
    private var homeY = 0f
    private var cardX = 0f
    private var cardY = 0f
    private var coreX = 0f
    private var coreY = 0f
    private var placed = false

    private val rad = Spring(29f, 220f, 15f)
    private val hw = Spring(26f, 120f, 13f)
    private val hh = Spring(26f, 170f, 15f)
    private val pop = Spring(0f, 210f, 13f)
    private val amp = Spring(0f, 90f, 14f)
    private val bx = FloatArray(BALLS)
    private val by = FloatArray(BALLS)
    private val br = FloatArray(BALLS) { 8f }
    private val histX = FloatArray(HISTORY)
    private val histY = FloatArray(HISTORY)
    private var histAt = 0
    private val uniB = FloatArray((BALLS + 1) * 4)
    private val loc = IntArray(2)
    private val own = IntArray(2)

    private var lastFrame = 0L
    private var carry = 0f
    private var awakeUntil = 0L

    /** A short swim now and then, only while the screen is on. */
    private val stretch = object : Runnable {
        override fun run() {
            if (isShown && power.isInteractive) wake(4500)
            postDelayed(this, 30_000)
        }
    }

    // ------------------------------------------------------------ control (main thread)

    fun wake(ms: Long) {
        awakeUntil = max(awakeUntil, SystemClock.uptimeMillis() + ms)
        invalidate()
    }

    fun setState(isListening: Boolean, isWorking: Boolean) {
        listening = isListening
        working = isWorking
        if (isListening && mode == Mode.SHOW) go(Mode.HIDE)
        wake(6000)
    }

    /** Loudness of the owner's voice, 0..1, while listening. */
    fun setVoice(level: Float) {
        voice = level.coerceIn(0f, 1f)
    }

    fun notify(friend: Friend, title: String, text: String) {
        next = Note(friend, title, text)
        if (mode == Mode.SHOW) go(Mode.HIDE)
        wake(1000)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        wake(8000)
        postDelayed(stretch, 30_000)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(stretch)
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        placed = false
        wake(1500)
    }

    // ------------------------------------------------------------ motion

    private fun go(m: Mode) {
        mode = m
        mt = 0f
    }

    private fun mix(a: Float, b: Float, t: Float) = a + (b - a) * t
    private fun clamp01(x: Float) = x.coerceIn(0f, 1f)
    private fun ease(t: Float) = if (t < 0.5f) 4 * t * t * t else 1 - (-2 * t + 2).pow(3) / 2

    private fun locate() {
        getLocationOnScreen(own)
        dock.getLocationOnScreen(loc)
        if (dock.width > 0) {
            homeX = (loc[0] - own[0] + dock.width / 2f) / unit
            homeY = (loc[1] - own[1] + dock.height / 2f) / unit
        }
        val bar = rootWindowInsets?.getInsetsIgnoringVisibility(android.view.WindowInsets.Type.statusBars())?.top ?: 0
        cardX = width / unit / 2f
        cardY = max(bar / unit, 24f) + 92f
        if (!placed && dock.width > 0 && width > 0) {
            placed = true
            if (mode == Mode.DOCK || mode == Mode.LISTEN) {
                coreX = homeX
                coreY = homeY
                bx.fill(coreX)
                by.fill(coreY)
                histX.fill(coreX)
                histY.fill(coreY)
            }
        }
    }

    /** Point on the card's rounded outline, s in turns, relative to the card's centre. */
    private fun outline(turn: Float, w: Float, h: Float, out: FloatArray) {
        val r = min(h, 27f)
        val a = max(2 * (w - r), 0f)
        val b = max(2 * (h - r), 0f)
        val c = (PI * r / 2).toFloat()
        var s = (((turn % 1f) + 1f) % 1f) * (2 * a + 2 * b + 4 * c)
        fun arc(cx: Float, cy: Float, from: Double) {
            val t = s / r + from
            out[0] = cx + (cos(t) * r).toFloat()
            out[1] = cy + (sin(t) * r).toFloat()
        }
        if (s <= a) { out[0] = -w + r + s; out[1] = -h; return }
        s -= a
        if (s <= c) return arc(w - r, -h + r, -PI / 2)
        s -= c
        if (s <= b) { out[0] = w; out[1] = -h + r + s; return }
        s -= b
        if (s <= c) return arc(w - r, h - r, 0.0)
        s -= c
        if (s <= a) { out[0] = w - r - s; out[1] = h; return }
        s -= a
        if (s <= c) return arc(-w + r, h - r, PI / 2)
        s -= c
        if (s <= b) { out[0] = -w; out[1] = h - r - s; return }
        s -= b
        arc(-w + r, -h + r, PI)
    }

    private val pt = FloatArray(2)

    private fun step() {
        val dt = DT
        time += dt
        mt += dt
        amp.t = if (mode == Mode.LISTEN) voice else 0f
        amp.step(dt)

        when (mode) {
            Mode.DOCK, Mode.LISTEN -> {
                val f = 1 - exp(-dt * 14f)
                coreX += (homeX - coreX) * f
                coreY += (homeY - coreY) * f
                rad.t = 29f + (if (mode == Mode.LISTEN) 1f + amp.x * 7f else 0f)
                if (listening && mode == Mode.DOCK) go(Mode.LISTEN)
                else if (!listening && mode == Mode.LISTEN) go(Mode.DOCK)
                else if (!listening && next != null && mt > 0.2f) {
                    note = next
                    next = null
                    go(Mode.GATHER)
                }
            }
            Mode.GATHER -> {
                rad.t = 36f
                coreY += (homeY + 9f - coreY) * min(1f, dt * 10f)
                if (mt > 0.34f) {
                    go(Mode.RISE)
                    rad.t = 25f
                }
            }
            Mode.RISE -> {
                val t = ease(clamp01(mt / 0.78f))
                coreX = mix(homeX, cardX, t) + sin(t * PI.toFloat()) * 64f
                coreY = mix(homeY + 9f, cardY, t)
                if (mt >= 0.78f) {
                    go(Mode.OPEN)
                    hw.x = 24f; hw.v = 500f
                    hh.x = 24f; hh.v = -60f
                    pop.x = 0f; pop.v = 0f
                }
            }
            Mode.OPEN, Mode.SHOW -> {
                hw.t = CARD_HALF_W
                hh.t = CARD_HALF_H
                bon = 1f
                rad.t = 19f
                coreX = mix(cardX, cardX - 137f, ease(if (mode == Mode.OPEN) clamp01(mt / 0.45f) else 1f))
                coreY = cardY
                if (mode == Mode.SHOW || mt > 0.3f) txt = clamp01(txt + dt * 5f)
                if (mode == Mode.OPEN) {
                    if (mt > 0.62f) go(Mode.SHOW)
                } else {
                    pop.t = 1f
                    if (mt > 5.2f || listening) go(Mode.HIDE)
                }
            }
            Mode.HIDE -> {
                pop.t = 0f
                txt = clamp01(txt - dt * 6f)
                if (mt > 0.38f) {
                    hw.t = 22f
                    hh.t = 22f
                    coreX = mix(coreX, cardX, clamp01(dt * 13f))
                    rad.t = 26f
                }
                if (mt > 0.8f) {
                    bon = 0f
                    go(Mode.FALL)
                }
            }
            Mode.FALL -> {
                val t = ease(clamp01(mt / 0.72f))
                coreX = mix(cardX, homeX, t) - sin(t * PI.toFloat()) * 64f
                coreY = mix(cardY, homeY, t)
                if (mt >= 0.72f) {
                    go(Mode.DOCK)
                    rad.v = 150f
                    wake(5000)
                }
            }
        }
        rad.step(dt)
        hw.step(dt)
        hh.step(dt)
        pop.step(dt)
        if (pop.x < 0f) {
            pop.x = 0f
            pop.v *= -0.2f
        }

        histAt = (histAt + HISTORY - 1) % HISTORY
        histX[histAt] = coreX
        histY[histAt] = coreY

        val travel = mode == Mode.RISE || mode == Mode.FALL
        theta += dt * when {
            mode == Mode.LISTEN -> 3.6f + amp.x * 4f
            working -> 5.2f
            else -> 1.9f
        }
        val follow = 1 - exp(-dt * (if (travel) 160f else 15f))
        val grow = 1 - exp(-dt * 12f)
        for (i in 0 until BALLS) {
            val x: Float
            val y: Float
            val r: Float
            if (travel) {
                val h = (histAt + min(HISTORY - 1, ((i + 1) * 1.5f).roundToInt())) % HISTORY
                x = histX[h]
                y = histY[h]
                r = 22f - i * 2f
            } else if (bon > 0f) {
                outline(time * 0.085f - i * 0.0095f, hw.x, hh.x, pt)
                x = cardX + pt[0]
                y = cardY + pt[1]
                r = EDGE_R[i]
            } else {
                val a = theta - i * 0.31f
                val ring = rad.x + 8f + amp.x * 5f + sin(time * 3f + i) * 1.4f
                x = coreX + cos(a) * ring
                y = coreY + sin(a) * ring
                r = RING_R[i] * (1 + amp.x * 0.2f)
            }
            bx[i] += (x - bx[i]) * follow
            by[i] += (y - by[i]) * follow
            br[i] += (r - br[i]) * grow
        }
        eyes += ((if (travel || mode == Mode.GATHER) 0f else 1f) - eyes) * grow
    }

    // ------------------------------------------------------------ drawing

    private fun busy() = mode != Mode.DOCK || next != null || listening || working

    private fun blinking(period: Float) = time % period < 0.13f

    override fun onDraw(c: Canvas) {
        super.onDraw(c)
        if (!c.isHardwareAccelerated) {
            post { onUnsupported("no hardware drawing") }
            return
        }
        locate()
        if (!placed) {
            postInvalidateOnAnimation()
            return
        }
        val now = SystemClock.uptimeMillis()
        val awake = busy() || now < awakeUntil
        // With system animations turned off, jump between resting poses instead of moving.
        val calm = !ValueAnimator.areAnimatorsEnabled()
        val gap = if (lastFrame == 0L) 0.016f else ((now - lastFrame) / 1000f).coerceIn(0.001f, 0.05f)
        lastFrame = now
        carry += gap
        if (calm && (mode != Mode.DOCK && mode != Mode.SHOW && mode != Mode.LISTEN || next != null)) carry += 0.4f
        while (carry >= DT) {
            step()
            carry -= DT
        }
        render(c)
        // Never fall asleep mid-blink.
        if (awake || blinking(4.3f)) postInvalidateOnAnimation() else lastFrame = 0L
    }

    private fun render(c: Canvas) {
        shader.setFloatUniform("unit", unit)
        shader.setFloatUniform("T", time)
        uniB[0] = coreX
        uniB[1] = coreY
        uniB[2] = rad.x
        for (i in 0 until BALLS) {
            uniB[i * 4 + 4] = bx[i]
            uniB[i * 4 + 5] = by[i]
            uniB[i * 4 + 6] = br[i]
        }
        shader.setFloatUniform("B", uniB)
        shader.setFloatUniform("bx", cardX, cardY, hw.x, hh.x)
        shader.setFloatUniform("bon", bon)
        val dx = bx[0] - bx[1]
        val dy = by[0] - by[1]
        val len = max(hypot(dx, dy), 0.001f)
        shader.setFloatUniform("eye", bx[0], by[0], br[0], eyes)
        shader.setFloatUniform("lookd", dx / len, dy / len)
        shader.setFloatUniform("lblink", if (blinking(4.3f)) 1f else 0f)
        poseFriend()

        var l = coreX - rad.x
        var t = coreY - rad.x
        var r = coreX + rad.x
        var b = coreY + rad.x
        for (i in 0 until BALLS) {
            l = min(l, bx[i] - br[i])
            t = min(t, by[i] - br[i])
            r = max(r, bx[i] + br[i])
            b = max(b, by[i] + br[i])
        }
        if (bon > 0f) {
            l = min(l, cardX - hw.x)
            r = max(r, cardX + hw.x)
            t = min(t, cardY - hh.x - FRIEND * 1.7f)
            b = max(b, cardY + hh.x)
        }
        c.drawRect((l - PAD) * unit, (t - PAD) * unit, (r + PAD) * unit, (b + PAD) * unit, paint)

        // Mic
        c.save()
        c.translate(coreX * unit, coreY * unit)
        val s = unit * rad.x / 29f
        c.scale(s, s)
        c.drawRoundRect(-4.5f, -13f, 4.5f, 3f, 4.5f, 4.5f, white)
        c.drawPath(micCup, stroke)
        c.restore()

        // Card text, clear of the friend on the right
        val n = note
        if (n != null && txt > 0f) {
            val a = (txt * 255).roundToInt()
            titlePaint.alpha = a
            textPaint.alpha = a
            val x = (cardX - 116f) * unit
            val room = 262f * unit
            c.drawText(TextUtils.ellipsize(n.title, titlePaint, room, TextUtils.TruncateAt.END).toString(), x, (cardY - 4f) * unit, titlePaint)
            c.drawText(TextUtils.ellipsize(n.text, textPaint, room, TextUtils.TruncateAt.END).toString(), x, (cardY + 15f) * unit, textPaint)
        }
    }

    private fun poseFriend() {
        val f = note?.friend ?: Friend.BEAR
        val p = pop.x
        val t = if (mode == Mode.SHOW) mt else 9f
        val on = bon > 0f && p > 0.02f
        shader.setFloatUniform(
            "ch", cardX + 92f, cardY - hh.x + 3f + (1 - p) * 62f,
            if (on) FRIEND else 0f, 1 - (pop.v * 0.018f).coerceIn(-0.16f, 0.16f)
        )
        var blink = if (blinking(3.7f)) 1f else 0f
        var smile = 0f
        var tiltX = sin(time * 2f) * 0.05f
        var tiltY = sin(time * 1.1f) * 0.22f
        var lx = -0.36f; var ly = 0.05f; var lz = 0.42f
        var rx = 0.36f; var ry = 0.05f; var rz = 0.42f
        when (f) {
            Friend.BUNNY -> {
                rx = 0.6f; ry = 0.42f + sin(time * 3f) * 0.03f; rz = 0.36f
                if (t < 2.6f) {
                    lx = -0.74f + sin(time * 9f) * 0.13f; ly = 0.5f; lz = 0.25f
                    smile = 1f
                    tiltX += 0.1f
                } else tiltX -= 0.06f
            }
            Friend.BEAR -> {
                lx = -0.3f; ly = 0.02f; lz = 0.6f
                rx = 0.3f; ry = -0.02f; rz = 0.6f
                if (t % 2.6f > 1.7f) blink = 1f
                tiltX = sin(time * 2.4f) * 0.09f
                tiltY = sin(time * 1.2f) * 0.12f
            }
            Friend.KITTEN -> {
                blink = if (t < 1.2f) max(blink, 0.45f) else 1f
                tiltX = -0.06f - (sin(time * 1.1f) + 1) / 2 * 0.16f
                tiltY = 0.08f
            }
            Friend.FROG -> {
                val q = sin(time * 6.5f)
                tiltX = q * 0.15f
                tiltY = sin(time * 3.25f) * 0.25f
                lx = -0.5f; ly = 0.12f + q * 0.14f; lz = 0.36f
                rx = 0.5f; ry = 0.12f - q * 0.14f; rz = 0.36f
                smile = 1f
            }
        }
        shader.setFloatUniform("kind", f.ordinal.toFloat())
        shader.setFloatUniform("blink", blink)
        shader.setFloatUniform("smile", smile)
        shader.setFloatUniform("hl", lx, ly, lz)
        shader.setFloatUniform("hr", rx, ry, rz)
        shader.setFloatUniform("tilt", tiltX, tiltY)
        shader.setFloatUniform("grip", ((p - 0.72f) * 6f).coerceIn(0f, 1f))
    }
}
