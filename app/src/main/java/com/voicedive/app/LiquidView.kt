package com.voicedive.app

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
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

/** What the drop is telling the owner. Each mood has its own colours and its own little act. */
enum class Mood { MESSAGE, CHARGING, SLEEP, MUSIC, LOW_BATTERY }

/**
 * Full-screen, touch-through layer that draws the drop: the liquid mic, which is also the character.
 * At rest it shows a mic with liquid swimming around it. When something happens the mic splits into
 * two eyes, the drop jumps up under the status bar, a card opens and it sits on top and acts it out.
 *
 * All positions are in "units" (about 1.1 dp). Only the area around the drop is drawn, and
 * nothing is redrawn while it rests, to save battery.
 */
@TargetApi(Build.VERSION_CODES.TIRAMISU)
class LiquidView(ctx: Context, private val dock: View, private val onUnsupported: (String) -> Unit) : View(ctx) {
    private enum class Mode { DOCK, LISTEN, GATHER, RISE, HOP, SHOW, LEAVE, FALL }

    private class Spring(var x: Float, val k: Float, val d: Float) {
        var v = 0f
        var t = x
        fun step(dt: Float) {
            v += ((t - x) * k - v * d) * dt
            x += v * dt
        }
    }

    private class Note(val mood: Mood, val title: String, val text: String, val level: Float)

    /** Splash drops, notes and z's. */
    private class Bit(var x: Float, var y: Float, var vx: Float, var vy: Float, val g: Float, val life: Float, val size: Float, val sign: String?) {
        var age = 0f
    }

    private companion object {
        const val DT = 1f / 120f
        const val BALLS = 8
        const val HISTORY = 48
        const val HOME_R = 27f
        const val SIT_R = 21f
        const val CARD_HALF_W = 166f
        const val CARD_HALF_H = 30f
        const val SEAT = 112f
        const val PAD = 40f
        val RING_R = floatArrayOf(7.5f, 7f, 6.4f, 5.6f, 4.8f, 3.9f, 3f, 2f)

        val IDLE = floatArrayOf(.13f, .84f, .82f, .29f, .27f, .93f)
        fun colours(m: Mood) = when (m) {
            Mood.MESSAGE -> floatArrayOf(.20f, .80f, 1f, .20f, .33f, .98f)
            Mood.CHARGING -> floatArrayOf(.45f, .95f, .62f, .02f, .62f, .58f)
            Mood.SLEEP -> floatArrayOf(.52f, .54f, .98f, .23f, .16f, .58f)
            Mood.MUSIC -> floatArrayOf(1f, .50f, .72f, .52f, .20f, .92f)
            Mood.LOW_BATTERY -> floatArrayOf(1f, .72f, .28f, .93f, .28f, .22f)
        }
    }

    private val unit = ctx.resources.displayMetrics.density * 1.1f
    private val shader = RuntimeShader(ctx.assets.open("liquid.agsl").bufferedReader().use { it.readText() })
    private val paint = Paint().apply { shader = this@LiquidView.shader }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG)
    private val signPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 15.5f * unit
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(196, 204, 220)
        textSize = 14.5f * unit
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
    private var txt = 0f
    private var theta = 0f
    private var peek = 0f
    private var happyFor = 0f
    private var beat = 0f

    private var homeX = 0f
    private var homeY = 0f
    private var cardX = 0f
    private var cardY = 0f
    private var x = 0f
    private var y = 0f
    private var fromX = 0f
    private var fromY = 0f
    private var placed = false
    private var cardOpen = false
    private var cardA = 0f
    private var ring = 1f

    private val rad = Spring(HOME_R, 220f, 17f)
    private val hw = Spring(20f, 150f, 15f)
    private val hh = Spring(20f, 190f, 17f)
    /** Card dips when the drop lands on it. */
    private val dip = Spring(0f, 260f, 14f)
    /** Above 0 = flattened, below 0 = tall. */
    private val squash = Spring(0f, 300f, 13f)
    private val stretch = Spring(0f, 420f, 34f)
    private val amp = Spring(0f, 90f, 14f)
    private val lookX = Spring(0f, 170f, 21f)
    private val lookY = Spring(0f, 170f, 21f)
    private val open = Spring(1f, 520f, 38f)
    private val happy = Spring(0f, 300f, 30f)
    private val mic = Spring(1f, 190f, 24f)
    private val tilt = Spring(0f, 120f, 14f)
    private val tipX = Spring(0f, 150f, 9f)
    private val tipY = Spring(-1.42f, 190f, 12f)
    private val fill = Spring(0f, 14f, 6.5f)
    private val col = IDLE.copyOf()
    private var dirX = 0f
    private var dirY = -1f

    private val bx = FloatArray(BALLS)
    private val by = FloatArray(BALLS)
    private val br = FloatArray(BALLS)
    private val ba = FloatArray(BALLS)
    private val histX = FloatArray(HISTORY)
    private val histY = FloatArray(HISTORY)
    private var histAt = 0
    private val bits = ArrayList<Bit>()
    private val uniB = FloatArray(BALLS * 4)
    private val loc = IntArray(2)
    private val own = IntArray(2)

    private var lastFrame = 0L
    private var carry = 0f
    private var awakeUntil = 0L

    /** Now and then, only while the screen is on, it opens its eyes and has a look around. */
    private val lookAround = object : Runnable {
        override fun run() {
            if (isShown && power.isInteractive) {
                wake(5000)
                peek = 3.6f
            }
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
        if (isListening && mode == Mode.SHOW) go(Mode.LEAVE)
        wake(6000)
    }

    /** Loudness of the owner's voice, 0..1, while listening. */
    fun setVoice(level: Float) {
        voice = level.coerceIn(0f, 1f)
    }

    /** A job went well: a happy little hop. */
    fun cheer() {
        happyFor = 1.7f
        wake(4000)
    }

    /** [level] is the battery level 0..1 for the battery moods. */
    fun notify(mood: Mood, title: String, text: String, level: Float = -1f) {
        next = Note(mood, title, text, level)
        if (mode == Mode.SHOW) go(Mode.LEAVE)
        wake(1000)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        wake(8000)
        peek = 4f
        postDelayed(lookAround, 30_000)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(lookAround)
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
        fromX = x
        fromY = y
    }

    private fun mix(a: Float, b: Float, t: Float) = a + (b - a) * t
    private fun clamp01(v: Float) = v.coerceIn(0f, 1f)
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
        cardY = max(bar / unit, 24f) + 94f
        if (!placed && dock.width > 0 && width > 0) {
            placed = true
            if (mode == Mode.DOCK || mode == Mode.LISTEN) {
                x = homeX
                y = homeY
                bx.fill(x)
                by.fill(y)
                histX.fill(x)
                histY.fill(y)
            }
        }
    }

    private fun splash(px: Float, py: Float, n: Int, force: Float) {
        for (i in 0 until n) {
            val a = PI.toFloat() * (1.12f + 0.76f * (i + 0.5f) / n)
            val f = force * (0.75f + 0.5f * ((i * 7) % 5) / 5f)
            bits.add(Bit(px + cos(a) * 14f, py, cos(a) * f, sin(a) * f, 620f, 0.55f, 2.6f - (i % 3) * 0.6f, null))
        }
    }

    private fun sign(s: String, size: Float, vx: Float, vy: Float, life: Float, dx: Float, dy: Float) {
        bits.add(Bit(x + dx, y + dy, vx, vy, 0f, life, size, s))
    }

    private fun top() = cardY - hh.x + dip.x

    /** The centre of the drop when it sits on the card, with its bottom touching the edge. */
    private fun seatY() = top() - rad.x * (1 - squash.x) * 0.97f + 1f

    private fun step() {
        val dt = DT
        time += dt
        mt += dt
        peek = max(0f, peek - dt)
        happyFor = max(0f, happyFor - dt)
        amp.t = if (mode == Mode.LISTEN) voice else 0f
        amp.step(dt)
        val ox = x
        val oy = y
        var lx = 0f
        var ly = 0f
        var op = 1f
        var hp = 0f
        var tl = 0f
        var eyes = true

        when (mode) {
            Mode.DOCK, Mode.LISTEN -> {
                val f = 1 - exp(-dt * 16f)
                x += (homeX - x) * f
                y += (homeY - y) * f
                rad.t = HOME_R + (if (mode == Mode.LISTEN) 1.5f + amp.x * 6f else 0f)
                when {
                    mode == Mode.LISTEN -> {
                        // All ears: wide eyes, leaning in with your voice.
                        ly = -0.25f - amp.x * 0.3f
                        lx = sin(time * 1.3f) * 0.18f
                        tl = sin(time * 1.7f) * 0.07f
                    }
                    happyFor > 0f -> {
                        hp = 1f
                        y = homeY - kotlin.math.abs(sin((1.7f - happyFor) * PI.toFloat() / 0.425f)) * 9f * (happyFor / 1.7f)
                        tl = sin(time * 9f) * 0.1f
                    }
                    working -> {
                        // Thinking: the eyes follow the liquid around.
                        lx = cos(theta) * 0.75f
                        ly = sin(theta) * 0.6f
                    }
                    peek > 0f -> {
                        val t = 3.6f - peek
                        lx = if (t < 0.7f) 0f else if (t < 1.5f) -0.85f else if (t < 2.4f) 0.85f else 0f
                        ly = if (t in 0.7f..2.4f) -0.15f else 0f
                        if (t > 2.6f) hp = 1f
                    }
                    else -> eyes = false
                }
                if (listening && mode == Mode.DOCK) go(Mode.LISTEN)
                else if (!listening && mode == Mode.LISTEN) go(Mode.DOCK)
                else if (!listening && next != null && mt > 0.25f) {
                    note = next
                    next = null
                    fill.x = 0f
                    fill.t = 0f
                    fill.v = 0f
                    go(Mode.GATHER)
                }
            }
            Mode.GATHER -> {
                // Something's up there! Look, crouch...
                lx = (cardX - x).coerceIn(-1f, 1f) * 0.35f
                ly = -0.95f
                if (mt > 0.26f) squash.t = 0.30f
                y = homeY + 6f * clamp01((mt - 0.26f) / 0.2f)
                if (mt > 0.56f) {
                    squash.t = 0f
                    squash.v = -5f
                    go(Mode.RISE)
                }
            }
            Mode.RISE -> {
                // ...and jump, in a curve.
                val t = ease(clamp01(mt / 0.72f))
                rad.t = SIT_R + 1f
                x = mix(fromX, cardX, t) + sin(t * PI.toFloat()) * 70f
                y = mix(fromY, cardY, t)
                ly = -0.5f
                if (mt >= 0.72f) {
                    // The card opens out of the splash and throws the drop up again.
                    cardOpen = true
                    hw.x = 20f; hw.v = 900f; hw.t = CARD_HALF_W
                    hh.x = 13f; hh.v = 60f; hh.t = CARD_HALF_H
                    dip.v = -90f
                    squash.v = 4f
                    splash(x, y, 7, 210f)
                    go(Mode.HOP)
                }
            }
            Mode.HOP -> {
                val t = clamp01(mt / 0.52f)
                rad.t = SIT_R
                x = mix(fromX, cardX + SEAT, t)
                val end = cardY - CARD_HALF_H - SIT_R * 0.97f + 1f
                y = mix(fromY, end, t) - 4 * t * (1 - t) * 26f
                lx = 0.4f
                ly = if (t < 0.5f) -0.3f else 0.6f
                if (mt > 0.12f) txt = clamp01(txt + dt * 5f)
                if (t >= 1f) {
                    dip.v = 150f
                    squash.v = 7.5f
                    splash(x, top(), 4, 110f)
                    beat = 0f
                    go(Mode.SHOW)
                }
            }
            Mode.SHOW -> {
                txt = clamp01(txt + dt * 5f)
                rad.t = SIT_R
                val old = beat
                beat += dt
                fun every(p: Float, from: Float = 0.6f) = beat > from && ((beat - from) / p).toInt() != ((old - from) / p).toInt()
                val hopLen = 0.42f
                var hop = 0f
                fun jump(at: Float, h: Float) {
                    val t = (beat - at) / hopLen
                    if (t in 0f..1f) hop = max(hop, 4 * t * (1 - t) * h)
                    if (old - at < hopLen && beat - at >= hopLen) {
                        squash.v = 6f
                        dip.v = 90f
                    }
                    if (old < at - 0.12f && beat >= at - 0.12f) squash.v = 4f
                }
                when (note?.mood ?: Mood.MESSAGE) {
                    Mood.MESSAGE -> {
                        // Reads the message along the lines, then looks at you.
                        if (beat < 0.45f) { lx = 0f; ly = 0f }
                        else if (beat < 2.5f) {
                            val t = ((beat - 0.45f) / 1.02f) % 1f
                            lx = mix(-1f, 0.05f, t)
                            ly = if (beat < 1.47f) 0.62f else 0.9f
                            tl = -0.16f
                        } else if (beat < 3.9f) {
                            hp = 1f
                            tl = sin(time * 10f) * 0.08f
                        }
                        jump(2.55f, 15f)
                        jump(3.0f, 9f)
                    }
                    Mood.CHARGING -> {
                        // Drinks itself full, enjoys every sip.
                        fill.t = max(note?.level ?: 0.6f, 0.08f)
                        ly = 0.12f
                        if (beat > 0.5f && beat < 2.6f) {
                            op = 0.06f
                            tl = sin(time * 5f) * 0.07f
                            if (every(0.42f)) squash.v = 2.4f
                        } else if (beat >= 2.6f) hp = 1f
                        jump(2.7f, 13f)
                    }
                    Mood.SLEEP -> {
                        // Yawns, sinks down, sleeps.
                        val tired = clamp01((beat - 0.7f) / 1.1f)
                        op = mix(1f, 0f, tired)
                        ly = mix(0f, 0.5f, tired)
                        tl = 0.20f * tired
                        squash.t = (0.13f + sin(beat * 2.3f) * 0.045f) * tired
                        if (every(0.95f, 1.7f)) sign("z", 10f + ((beat / 0.95f).toInt() % 3) * 2.5f, 9f, -20f, 1.7f, 13f, -20f)
                    }
                    Mood.MUSIC -> {
                        // Dances on the beat.
                        val b = beat * 2f
                        val side = if (b.toInt() % 2 == 0) 1f else -1f
                        lx = side * 0.55f
                        tl = side * 0.22f
                        hp = if (b.toInt() % 8 >= 4) 1f else 0f
                        hop = kotlin.math.abs(sin(b * PI.toFloat())) * 6f
                        if (every(0.5f, 0.5f)) { squash.v = 5f; dip.v = 45f }
                        if (every(0.75f, 0.4f)) sign(if (b.toInt() % 4 < 2) "\u266A" else "\u266B", 15f, side * 16f, -34f, 1.3f, side * 20f, -16f)
                    }
                    Mood.LOW_BATTERY -> {
                        // Running empty: droops, looks at you for help.
                        fill.t = max(note?.level ?: 0.15f, 0.08f)
                        op = 0.5f + 0.1f * sin(beat * 2f)
                        ly = if (beat % 2.4f < 1.3f) 0.55f else -0.1f
                        tl = sin(beat * 1.6f) * 0.10f
                        squash.t = 0.12f
                        if (every(1.3f, 0.8f)) bits.add(Bit(x + 15f, y - 9f, 26f, -34f, 260f, 0.7f, 2.4f, null))
                    }
                }
                if (note?.mood != Mood.SLEEP && note?.mood != Mood.LOW_BATTERY) squash.t = 0f
                x = cardX + SEAT
                y = seatY() - hop
                if (mt > 6f || listening || next != null && mt > 1.5f) go(Mode.LEAVE)
            }
            Mode.LEAVE -> {
                // Bye: the card is pulled back in as it dives.
                op = 1f
                txt = clamp01(txt - dt * 9f)
                squash.t = if (mt < 0.2f) 0.25f else 0f
                y = seatY()
                x = cardX + SEAT
                lx = -0.3f
                ly = 0.8f
                if (mt > 0.2f) {
                    squash.v = -5f
                    cardOpen = false
                    hw.t = 20f
                    hh.t = 6f
                    go(Mode.FALL)
                }
            }
            Mode.FALL -> {
                val t = clamp01(mt / 0.82f)
                val e = if (t < 0.5f) 2 * t * t else 1 - (-2 * t + 2).pow(2) / 2
                rad.t = mix(SIT_R, HOME_R, e)
                x = mix(fromX, homeX, e) + sin(e * PI.toFloat()) * 26f
                y = mix(fromY, homeY, e * e) - sin(clamp01(t * 2.4f) * PI.toFloat()) * 22f
                ly = 0.6f
                if (mt >= 0.82f) {
                    squash.v = 7f
                    splash(homeX, homeY + 12f, 6, 170f)
                    note = null
                    peek = 0.9f
                    wake(4000)
                    go(Mode.DOCK)
                }
            }
        }

        // Blinks, sometimes twice.
        val bl = time % 3.4f
        if (bl < 0.10f || time % 10.2f in 0.24f..0.34f) op = min(op, 0f)

        lookX.t = lx; lookY.t = ly; open.t = op; happy.t = hp; tilt.t = tl
        mic.t = if (eyes) 0f else 1f
        for (s in arrayOf(lookX, lookY, open, happy, mic, tilt, rad, hw, hh, dip, squash, fill)) s.step(dt)
        if (squash.x > 0.42f) { squash.x = 0.42f; squash.v = min(squash.v, 0f) }
        if (squash.x < -0.3f) { squash.x = -0.3f; squash.v = max(squash.v, 0f) }
        cardA = clamp01(cardA + dt * (if (cardOpen) 12f else -5.5f))

        // Stretch along the way it flies; the tip and the liquid lag behind.
        val vx = (x - ox) / dt
        val vy = (y - oy) / dt
        val speed = hypot(vx, vy)
        val flying = mode == Mode.RISE || mode == Mode.FALL || mode == Mode.HOP
        stretch.t = if (flying) min(speed / 2300f, 0.42f) else 0f
        stretch.step(dt)
        if (speed > 60f && flying) {
            val f = 1 - exp(-dt * 26f)
            dirX += (vx / speed - dirX) * f
            dirY += (vy / speed - dirY) * f
        }
        tipX.t = (-vx / 900f).coerceIn(-0.55f, 0.55f) + tilt.x * 0.9f + sin(time * 1.7f) * 0.10f
        tipY.t = -1.42f + sin(time * 2.6f) * 0.06f + (if (flying) (-vy / 2600f).coerceIn(-0.25f, 0.5f) else 0f) + squash.x * 0.35f
        tipX.step(dt)
        tipY.step(dt)

        val want = note?.let { if (mode == Mode.GATHER || mode == Mode.FALL && mt > 0.35f) null else colours(it.mood) } ?: IDLE
        val cf = 1 - exp(-dt * 7f)
        for (i in col.indices) col[i] += (want[i] - col[i]) * cf

        histAt = (histAt + HISTORY - 1) % HISTORY
        histX[histAt] = x
        histY[histAt] = y
        theta += dt * when {
            mode == Mode.LISTEN -> 3.2f + amp.x * 4f
            working -> 5f
            else -> 1.9f
        }
        val orbit = mode == Mode.DOCK && mt > 0.12f || mode == Mode.LISTEN
        ring += ((if (orbit) 1f else 0f) - ring) * (1 - exp(-dt * (if (orbit) 5f else 16f)))
        for (i in 0 until BALLS) {
            val fade = 1f - i / (BALLS - 0.5f)
            if (mode == Mode.RISE || mode == Mode.FALL || mode == Mode.HOP) {
                val h = (histAt + min(HISTORY - 1, 2 + i * 3)) % HISTORY
                bx[i] = histX[h]
                by[i] = histY[h]
                br[i] = rad.x * mix(0.78f, 0.16f, i / 7f)
                ba[i] = fade * 0.85f * clamp01(speed / 420f)
            } else {
                val a = theta - i * 0.19f
                val rr = rad.x + 9.5f + amp.x * 5f + sin(time * 3f + i * 0.8f) * 1.3f
                val f = if (ring < 0.05f || i > 0 && br[i] < 0.3f) 1f else 1 - exp(-dt * 22f)
                bx[i] += (x + cos(a) * rr - bx[i]) * f
                by[i] += (y + sin(a) * rr - by[i]) * f
                br[i] = RING_R[i] * ring * (1 + amp.x * 0.35f)
                ba[i] = fade * ring
            }
        }

        val it = bits.iterator()
        while (it.hasNext()) {
            val b = it.next()
            b.age += dt
            b.vy += b.g * dt
            b.x += (b.vx + (if (b.sign != null) sin(b.age * 5f) * 9f else 0f)) * dt
            b.y += b.vy * dt
            if (b.age > b.life) it.remove()
        }
    }

    // ------------------------------------------------------------ drawing

    private fun busy() = mode != Mode.DOCK || next != null || listening || working || peek > 0f || happyFor > 0f || bits.isNotEmpty()

    /** Settled as a plain mic, so it can hold still. */
    private fun settled() = mic.x > 0.995f && kotlin.math.abs(squash.x) < 0.01f && cardA <= 0f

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
        if (busy() || now < awakeUntil || !settled()) postInvalidateOnAnimation() else lastFrame = 0L
    }

    private fun render(c: Canvas) {
        // Squash and stretch: M = (stretch along the flight direction) x (flatten), passed as its inverse.
        val s = 1 + stretch.x
        val dl = max(hypot(dirX, dirY), 0.001f)
        val ux = dirX / dl
        val uy = dirY / dl
        val a = 1 / s
        val b = s.pow(0.7f)
        val m00 = a * ux * ux + b * uy * uy
        val m01 = (a - b) * ux * uy
        val m11 = a * uy * uy + b * ux * ux
        val sy = 1 - squash.x
        val sx = 1 / sy.pow(0.6f)
        shader.setFloatUniform("unit", unit)
        shader.setFloatUniform("T", time)
        shader.setFloatUniform("body", x, y, rad.x, if (mode == Mode.DOCK && mic.x > 0.5f) 0.7f else 1f)
        shader.setFloatUniform("inv", m00 / sx, m01 / sx, m01 / sy, m11 / sy)
        shader.setFloatUniform("tip", tipX.x, min(tipY.x, -0.95f))
        for (i in 0 until BALLS) {
            uniB[i * 4] = bx[i]
            uniB[i * 4 + 1] = by[i]
            uniB[i * 4 + 2] = max(br[i], 0.01f)
            uniB[i * 4 + 3] = ba[i]
        }
        shader.setFloatUniform("B", uniB)
        shader.setFloatUniform("colA", col[0], col[1], col[2])
        shader.setFloatUniform("colB", col[3], col[4], col[5])
        shader.setFloatUniform("face", lookX.x, lookY.x, clamp01(open.x), clamp01(happy.x))
        shader.setFloatUniform("face2", clamp01(mic.x), tilt.x)
        val battery = note?.let { it.mood == Mood.CHARGING || it.mood == Mood.LOW_BATTERY } == true && (mode == Mode.HOP || mode == Mode.SHOW)
        shader.setFloatUniform("fill", if (battery) clamp01(fill.x) else -1f)
        val cy = cardY + dip.x
        shader.setFloatUniform("card", cardX, cy, max(hw.x, 1f), max(hh.x, 1f))
        shader.setFloatUniform("cardA", cardA)

        val reach = rad.x * (1.75f + stretch.x)
        var l = x - reach
        var t = y - reach
        var r = x + reach
        var bt = y + reach
        for (i in 0 until BALLS) {
            l = min(l, bx[i] - br[i])
            t = min(t, by[i] - br[i])
            r = max(r, bx[i] + br[i])
            bt = max(bt, by[i] + br[i])
        }
        if (cardA > 0f) {
            l = min(l, cardX - hw.x)
            r = max(r, cardX + hw.x)
            t = min(t, cy - hh.x)
            bt = max(bt, cy + hh.x)
        }
        c.drawRect((l - PAD) * unit, (t - PAD) * unit, (r + PAD) * unit, (bt + PAD) * unit, paint)

        val n = note
        if (n != null && txt > 0f) {
            val alpha = (txt * 255).roundToInt()
            titlePaint.alpha = alpha
            textPaint.alpha = alpha
            val left = (cardX - CARD_HALF_W + 22f) * unit
            val room = (CARD_HALF_W * 2 - 44f) * unit
            c.drawText(TextUtils.ellipsize(n.title, titlePaint, room, TextUtils.TruncateAt.END).toString(), left, (cy - 4f) * unit, titlePaint)
            c.drawText(TextUtils.ellipsize(n.text, textPaint, room, TextUtils.TruncateAt.END).toString(), left, (cy + 15f) * unit, textPaint)
        }

        fun light(v: Float) = ((v * 0.65f + 0.35f) * 255).roundToInt().coerceIn(0, 255)
        val tint = Color.rgb(light(col[0]), light(col[1]), light(col[2]))
        for (q in bits) {
            val fade = clamp01(min(q.age / 0.12f, (q.life - q.age) / 0.3f))
            if (q.sign != null) {
                signPaint.color = tint
                signPaint.alpha = (fade * 255).roundToInt()
                signPaint.textSize = q.size * unit
                c.drawText(q.sign, q.x * unit, q.y * unit, signPaint)
            } else {
                dot.color = tint
                dot.alpha = (fade * 255).roundToInt()
                c.drawCircle(q.x * unit, q.y * unit, q.size * unit, dot)
            }
        }
    }
}
