package com.voicedive.app

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.util.Base64
import android.view.Display
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min

class StopException : Exception("stopped")

class Element(val id: Int, val node: AccessibilityNodeInfo, val rect: Rect, val label: String)

/** One look at the screen. x and y from Gemini are 0..1000; multiply by [sx]/[sy] to get screen pixels. */
class Shot(val b64: String?, val sx: Float, val sy: Float, val thumb: IntArray?)

/**
 * The "hands and eyes": an accessibility service with a Skydive-style bar at the
 * bottom of the screen. It listens, tries an instant shortcut, and otherwise asks
 * Gemini for a short plan of actions and carries them out.
 */
class AgentService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: AgentService? = null

        private const val MAX_CALLS = 15
        private const val MAX_CALLS_BIG = 45
        private const val MAX_ACTIONS_PER_CALL = 8

        /** Jobs that need many steps: they get a longer budget, a sharper picture and the smarter model. */
        private val BIG_JOB = Regex(
            "\\b(games?|chess|puzzle|level|play (?:against|with|as)|edit|trim|cut|split|clips?|timeline|reel|capcut|draw|paint|sketch|sculpt|3d|model|design|poster|build|create)\\b",
            RegexOption.IGNORE_CASE
        )
        private const val IDLE = 0xFF1E88E5.toInt()
        private const val LISTEN = 0xFFE53935.toInt()
        private const val BUSY = 0xFFFB8C00.toInt()

        private val RISKY = Regex(
            "\\b(send|delete|remove|pay|buy|purchase|order|post|publish|transfer|uninstall|erase|reset|submit|subscribe|book|call)\\b",
            RegexOption.IGNORE_CASE
        )

        private val SCREEN_CHANGERS = setOf(
            "tap", "long_press", "enter", "back", "home", "recents", "notifications",
            "open_app", "open_url", "web_search", "scroll", "swipe", "set_alarm", "set_timer", "save_note",
            "screenshot", "set_progress", "media",
            "double_tap", "drag", "pinch", "rotate", "pan", "draw", "touches"
        )

        private const val SYSTEM = """You operate an Android tablet for its owner, quickly and carefully.
Each turn you get: the owner's goal, what has been done so far, a screenshot, and a numbered list of elements on the CURRENT screen with their centres.
ALL positions, given and returned, are normalized: x 0-1000 from left to right, y 0-1000 from top to bottom of the screenshot.
Plan the next 1 to 8 actions you can confidently predict, so the owner waits less.
Reply with ONLY this JSON:
{"say": "very short status or answer for the owner",
 "plan": ["short step", ...] only for jobs of 4+ steps: the whole plan; send it once, again only if it changes,
 "step": number of the plan step you are on (starting at 1),
 "notes": anything you must remember for later turns (which side you play, clip lengths, where a tool is). It replaces your previous notes,
 "actions": [ {action}, ... ],
 "finish": true only if the goal will certainly be complete after these actions}
Each action is an object with "do" set to one of:
 "tap", "long_press" (optional "ms"): use "id" (or "label" after the screen has changed; or "x","y" as a last resort)
 "type": "text"; optional "id"/"label" of the field (otherwise the focused field); "submit": true presses enter after
 "enter": press enter/search on the keyboard
 "scroll": "direction" up/down/left/right ("down" reveals content further down); optional "id" of the list
 "swipe": "x","y","x2","y2" - a quick flick
 "drag": "x","y","x2","y2", optional "hold" ms before moving (400 to pick up a clip or icon, 0 for a slider, handle, camera or game piece), optional "ms" moving time
 "double_tap": "id" or "x","y"
 "pinch": "x","y", "scale" (2 = spread fingers/zoom in, 0.5 = zoom out)
 "rotate": "x","y", "degrees" - two-finger twist
 "pan": "x","y","x2","y2" - drag with two fingers
 "draw": "strokes": [[x,y,x,y,...], ...] - draws freehand lines, one list per stroke; use many points for curves
 "touches": "fingers": [{"x","y","x2","y2","ms"}, ...] - up to 5 fingers at the same time, e.g. joystick plus button; without x2,y2 the finger just holds
 "back", "home", "recents", "notifications"
 "open_app": "app" (app name) - fastest way to start an app
 "web_search": "query", optional "browser" (e.g. "Brave") - opens a Google search (in the browser already open if any)
 "open_url": "url", optional "browser"
 "screenshot": takes a screenshot (saved to Photos)
 "paste": pastes the clipboard into the focused field (or "id")
 "set_progress": "id" of a slider/seek bar, "percent" 0-100 - e.g. jump to a point in a video
 "media": "key" play_pause|play|pause|next|previous|forward|rewind - controls whatever is playing
 "set_alarm": "hour" (0-23), "minute", optional "label" - sets the alarm directly
 "set_timer": "seconds" - starts a timer directly
 "save_note": "title", "text" - saves text as a note (Google Keep or another notes app); use it to collect information
 "copy": "text" - copies text to the clipboard
 "wait": optional "ms" (default 2000) - for loading, or for an opponent to move
 "done": the goal is already complete (put the result in "say")
 "ask_user": you need information only the owner has, or the goal is unclear (put the question in "say")
Any action may add "risky": true if it sends a message, posts, deletes, pays, buys, books, calls or cannot be undone.
Rules:
- Element ids are only valid for the CURRENT screen. After an action that changes the screen (tap, open_app, enter...), refer to later elements by their visible "label" text instead of "id".
- Typical batch: [{"do":"tap","id":4},{"do":"type","text":"lo-fi music","submit":true}].
- Prefer open_app, web_search, open_url, set_alarm and set_timer over navigating by hand. For alarms and timers ALWAYS use set_alarm/set_timer, never the Clock app screens.
- Time pickers, number wheels and sliders are hard to operate: if you meet one, use ask_user instead of saving a wrong value. Never press Save/Done on a form unless every field shows the value the owner asked for.
- Never type passwords, card numbers, PINs or one-time codes: use ask_user so the owner does that part.
- If something did not work, try a different way. NEVER repeat the exact same action on the same screen: if a tap didn't change anything, scroll, go back, wait for loading, or pick another element.
- Don't ask the owner to do something you have a tool for (screenshots, copy, paste, notes, media, seeking).
- To jump in a video: tap the video once to show its controls, then set_progress on the seek bar (percent = minute / total minutes * 100).
- Use ask_user only for information you can't find, never just to confirm. Prefer finishing the task.
- To gather information from pages, read the text in the element list (you don't need to open things twice), then put everything together with save_note.
- Games, video editors and 3D apps show few or no elements. Then work from the screenshot with "x","y": find the exact centre of what you want before tapping it.
- "Screen changed" tells you whether your last actions had any visible effect. If it says no, your position or gesture was wrong: look again and aim differently.
- If the owner says something while you work, it overrides the goal and the plan.
- Keep "say" under 12 words."""

        private const val GAME_TIPS = """
This is a game. You see it only every few seconds, so quick-reflex play isn't possible: pause between moves whenever the game allows it.
- First work out the rules, whose turn it is and which side is the owner's. Keep that in "notes", with the board if there is one.
- Board and card games: check that the move is legal, make ONE move, then "wait" for the opponent. Many boards want tap piece, then tap square.
- Never buy anything, watch ads for rewards or use real money. Stop when the game or level ends."""

        private const val VIDEO_TIPS = """
This is video editing. Work in this order: import, trim, split and delete, order, speed, text and music, then export.
- To cut: move the playhead by dragging the timeline (it scrolls under a fixed centre line in most phone editors), check the time shown, tap the clip, then Split. To trim: tap the clip, then drag its edge handle with "hold" 0.
- "pinch" on the timeline zooms it, so cuts can be more exact. Check the time counter after each cut. Use the app's Undo at once if the wrong thing was cut.
- Before exporting, jump to the start and check the total length. Never pick a paid effect or start a subscription."""

        private const val MODEL_TIPS = """
This is drawing or 3D work. Build big simple shapes first, then details, then colour.
- In 3D apps: one-finger "drag" on empty space usually turns the camera, "pinch" zooms, "pan" moves the view. Look from the front and the side before you say it's finished.
- Prefer the app's own shapes, mirror/symmetry and number boxes over freehand. Use Undo at once if a stroke went wrong."""
    }

    private lateinit var wm: WindowManager
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val shotExecutor = Executors.newSingleThreadExecutor()

    // overlay
    private var bar: LinearLayout? = null
    private lateinit var barParams: WindowManager.LayoutParams
    private var glow: GlowView? = null
    private var liquid: LiquidView? = null
    private var chargeWatch: android.content.BroadcastReceiver? = null
    private lateinit var statusView: TextView
    private lateinit var micView: TextView
    private lateinit var stopView: TextView
    private lateinit var confirmRow: LinearLayout
    private var hideStatus: Runnable? = null

    private var tts: TextToSpeech? = null
    private var recognizer: SpeechRecognizer? = null

    @Volatile private var running = false
    @Volatile private var cancel = false
    @Volatile private var listening = false
    @Volatile private var confirmLatch: CountDownLatch? = null
    @Volatile private var confirmAnswer = false
    @Volatile private var lastEventAt = 0L
    private var pendingQuestion: Pair<String, String>? = null
    private var pendingAt = 0L

    // ---------------------------------------------------------------- lifecycle

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Prefs.addServiceEvent(this, "screen control started")
        wm = getSystemService(WindowManager::class.java)
        // Each step is guarded: a failure here must never crash the service,
        // or Android switches VoiceDive's accessibility off again.
        // Staged start, each step logged, so we can see which one (if any) makes the system stop us.
        safe("settings") { Prefs.migrate(this) }
        safe("speech") { tts = TextToSpeech(this) { _ -> } }
        Prefs.addServiceEvent(this, "step: basics ok")
        main.postDelayed({
            if (instance !== this) return@postDelayed
            safe("overlay") { buildOverlay() }
            Prefs.addServiceEvent(this, "step: floating mic added")
        }, 1500)
        main.postDelayed({
            if (instance !== this) return@postDelayed
            safe("link") { Link.start(this) }
            safe("charging") { watchCharging() }
            Prefs.addServiceEvent(this, "step: phone-tab link started")
        }, 6000)
    }

    private fun safe(what: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Throwable) {
            val msg = "Startup step '$what' failed: ${e.javaClass.simpleName}: ${e.message}"
            RunLog.add(msg)
            Prefs.saveStartupError(this, msg + "\n" + e.stackTraceToString().take(3000))
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        lastEventAt = SystemClock.uptimeMillis()
    }

    override fun onInterrupt() {
        stop()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        Prefs.addServiceEvent(this, "system unbound screen control")
        if (lastShotAt > 0 && SystemClock.uptimeMillis() - lastShotAt < 6000 && Prefs.screenshots(this)) {
            Prefs.setScreenshots(this, false)
            Prefs.addServiceEvent(this, "stopped right after a screenshot -> screenshots turned OFF on this device")
        }
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        Prefs.addServiceEvent(this, "screen control stopped")
        instance = null
        cancel = true
        try {
            bar?.let { wm.removeView(it) }
            glow?.let { wm.removeView(it) }
            liquid?.let { wm.removeView(it) }
            chargeWatch?.let { unregisterReceiver(it) }
        } catch (e: Exception) {
        }
        recognizer?.destroy()
        tts?.shutdown()
        super.onDestroy()
    }

    /** Volume Down = emergency stop while a task runs. */
    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (running && event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (event.action == KeyEvent.ACTION_DOWN) stop()
            return true
        }
        return false
    }

    // ---------------------------------------------------------------- overlay UI

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun circle(color: Int) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
        setStroke(dp(3), 0x66FFFFFF)
    }

    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
        cornerRadius = dp(radius).toFloat()
        setColor(color)
    }

    private fun pill(label: String, color: Int, size: Float, onClick: () -> Unit) = TextView(this).apply {
        text = label
        setTextColor(Color.WHITE)
        textSize = size
        setTypeface(typeface, Typeface.BOLD)
        gravity = Gravity.CENTER
        setPadding(dp(22), dp(12), dp(22), dp(12))
        background = rounded(color, 28)
        setOnClickListener { onClick() }
    }

    private fun wrap() = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
    )

    private fun buildOverlay() {
        val screenW = wm.currentWindowMetrics.bounds.width()

        // Bottom-centre bar.
        statusView = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 16f
            gravity = Gravity.START
            setLineSpacing(dp(3).toFloat(), 1.1f)
            setPadding(dp(18), dp(12), dp(18), dp(12))
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xCC15161B.toInt(), 0xF2202228.toInt())
            ).apply { cornerRadius = dp(20).toFloat() }
            maxWidth = min((screenW * 0.9f).toInt(), dp(640))
            visibility = View.GONE
        }
        confirmRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            addView(pill("Yes, do it", 0xFF2E7D32.toInt(), 18f) { answer(true) })
            addView(pill("No", 0xFFC62828.toInt(), 18f) { answer(false) },
                wrap().apply { leftMargin = dp(14) })
        }
        micView = TextView(this).apply {
            text = "🎤"
            textSize = 26f
            gravity = Gravity.CENTER
            background = circle(IDLE)
            elevation = dp(6).toFloat()
            setOnClickListener { onMicTapped() }
            setOnLongClickListener {
                setBubbleShown(false)
                android.widget.Toast.makeText(
                    this@AgentService, "Mic hidden. Show it again from the VoiceDive app.", android.widget.Toast.LENGTH_LONG
                ).show()
                true
            }
        }
        stopView = pill("■  Stop", 0xFFC62828.toInt(), 16f) { stop() }.apply { visibility = View.GONE }

        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(micView, LinearLayout.LayoutParams(dp(66), dp(66)))
            addView(stopView, wrap().apply { leftMargin = dp(12) })
        }

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(statusView, wrap())
            addView(confirmRow, wrap().apply { topMargin = dp(10) })
            addView(controls, wrap().apply { topMargin = dp(10) })
        }
        barParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(28)
        }
        wm.addView(col, barParams)
        bar = col
        if (Prefs.bubbleShown(this)) {
            setStatus("VoiceDive is on. Tap 🎤 to speak, hold it to hide.", 5000)
        } else {
            col.visibility = View.GONE
        }
        if (Prefs.liquid(this)) safe("liquid mic") { addLiquid() }
    }

    private fun layerParams() = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        setFitInsetsTypes(0)
    }

    /** Draws the liquid mic over the plain button, which stays underneath to take the taps. Android 13+. */
    private fun addLiquid() {
        if (liquid != null || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val v = LiquidView(this, micView) { why ->
            RunLog.add("Liquid mic unavailable: $why")
            removeLiquid()
        }
        v.visibility = if (Prefs.bubbleShown(this)) View.VISIBLE else View.GONE
        wm.addView(v, layerParams())
        liquid = v
        micView.text = ""
        micView.contentDescription = "Talk to VoiceDive"
        refreshButtons()
    }

    private fun removeLiquid() {
        val v = liquid ?: return
        liquid = null
        try {
            wm.removeView(v)
        } catch (e: Exception) {
        }
        micView.text = "🎤"
        refreshButtons()
    }

    fun setLiquid(on: Boolean) {
        Prefs.setLiquid(this, on)
        main.post { safe("liquid mic") { if (on) addLiquid() else removeLiquid() } }
    }

    /** Shows a card with a tiny friend. Returns false if the liquid mic isn't running. */
    fun showFriend(friend: Friend, title: String, text: String): Boolean {
        val v = liquid ?: return false
        if (!Prefs.bubbleShown(this)) return false
        main.post { v.notify(friend, title, text) }
        return true
    }

    private fun watchCharging() {
        val r = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: android.content.Context, i: Intent) {
                // Give Android a moment to estimate the charging time.
                main.postDelayed({
                    if (instance !== this@AgentService) return@postDelayed
                    val bm = getSystemService(android.os.BatteryManager::class.java)
                    val pct = bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
                    val mins = (bm.computeChargeTimeRemaining() / 60_000).toInt()
                    val left = when {
                        pct >= 100 -> "Full. Nothing left to drink"
                        mins >= 60 -> "$pct%, full in ${mins / 60} h ${mins % 60} min"
                        mins > 0 -> "$pct%, full in $mins min"
                        else -> "$pct% and filling up"
                    }
                    showFriend(Friend.BEAR, "Charging", left)
                }, 1500)
            }
        }
        registerReceiver(r, android.content.IntentFilter(Intent.ACTION_POWER_CONNECTED))
        chargeWatch = r
    }

    /** Full-screen, touch-through glow layer; created the first time a task runs. */
    private fun ensureGlow() {
        if (glow != null) return
        try {
            val g = GlowView(this)
            val gp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                setFitInsetsTypes(0)
            }
            wm.addView(g, gp)
            glow = g

        } catch (e: Throwable) {
            RunLog.add("Glow unavailable: ${e.message}")
        }
    }

    /** Show or hide the floating mic (VoiceDive keeps working from its app). */
    fun setBubbleShown(show: Boolean) {
        Prefs.setBubbleShown(this, show)
        main.post {
            bar?.visibility = if (show) View.VISIBLE else View.GONE
            liquid?.visibility = if (show) View.VISIBLE else View.GONE
            if (!show) glow?.stopGlow()
        }
    }

    /** Shows text in the pill. hideAfterMs = 0 keeps it until replaced. */
    private val feed = ArrayDeque<String>()

    private fun renderFeed(): CharSequence {
        val sb = android.text.SpannableStringBuilder()
        feed.forEachIndexed { i, line ->
            val start = sb.length
            sb.append(line)
            val newest = i == feed.size - 1
            if (newest) {
                sb.setSpan(android.text.style.StyleSpan(Typeface.BOLD), start, sb.length, 0)
            } else {
                sb.setSpan(android.text.style.ForegroundColorSpan(0x99FFFFFF.toInt()), start, sb.length, 0)
                sb.setSpan(android.text.style.RelativeSizeSpan(0.85f), start, sb.length, 0)
                sb.append("\n")
            }
        }
        return sb
    }

    private fun setStatus(s: String?, hideAfterMs: Long = 0) {
        main.post {
            if (!::statusView.isInitialized) return@post
            hideStatus?.let { main.removeCallbacks(it) }
            if (s.isNullOrBlank()) {
                feed.clear()
                statusView.visibility = View.GONE
            } else {
                val last = feed.lastOrNull()
                // Live speech and "Listening…" update in place instead of stacking up.
                if (last != null && (last == "Listening…" || (last.startsWith("“") && s.startsWith("“")) ||
                        last.startsWith("Gemini free limit") && s.startsWith("Gemini free limit"))) {
                    feed.removeLast()
                }
                if (feed.lastOrNull() != s) feed.addLast(s)
                while (feed.size > 3) feed.removeFirst()
                statusView.text = renderFeed()
                statusView.visibility = View.VISIBLE
                if (hideAfterMs > 0) {
                    val r = Runnable {
                        if (!running && !listening) {
                            statusView.visibility = View.GONE
                            feed.clear()
                        }
                    }
                    hideStatus = r
                    main.postDelayed(r, hideAfterMs)
                }
            }
        }
    }

    private fun refreshButtons() = main.post {
        if (!::stopView.isInitialized || !::micView.isInitialized) return@post
        stopView.visibility = if (running) View.VISIBLE else View.GONE
        val lq = liquid
        if (lq != null) {
            micView.background = null
            micView.elevation = 0f
            lq.setState(listening, running)
        } else {
            micView.background = circle(
                when {
                    listening -> LISTEN
                    running -> BUSY
                    else -> IDLE
                }
            )
        }
        if (running) {
            ensureGlow()
            glow?.startGlow()
        } else {
            glow?.stopGlow()
        }
    }

    private fun speak(s: String) {
        if (Prefs.speak(this)) tts?.speak(s, TextToSpeech.QUEUE_FLUSH, null, "vd")
    }

    /** Runs on the main thread and waits for it (used from the worker). */
    private fun onMain(block: () -> Unit) {
        val l = CountDownLatch(1)
        main.post {
            try {
                block()
            } finally {
                l.countDown()
            }
        }
        l.await(1, TimeUnit.SECONDS)
    }

    /** Let our own touches pass through the bar while we tap the screen. */
    private fun barPassThrough(on: Boolean) = onMain {
        val b = bar ?: return@onMain
        barParams.flags = if (on) barParams.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        else barParams.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        try {
            wm.updateViewLayout(b, barParams)
        } catch (e: Exception) {
        }
    }

    fun stop() {
        cancel = true
        handsFreeActive = false
        activeGemini?.abort()
        confirmLatch?.countDown()
        if (listening) {
            recognizer?.cancel()
            listening = false
        }
        tts?.stop()
        setStatus("Stopped.", 3000)
        refreshButtons()
    }

    // ---------------------------------------------------------------- voice

    private fun onMicTapped() {
        when {
            listening -> recognizer?.stopListening()
            running -> {
                // Talk to it while it works. ■ Stop or Volume Down ends the task.
                tts?.stop()
                startListening()
            }
            else -> {
                handsFreeActive = Prefs.handsFree(this)
                misses = 0
                startListening()
            }
        }
    }

    private fun startListening() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            setStatus("Open the VoiceDive app and tap \"Allow microphone\".", 6000)
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            setStatus("No speech engine found. Update the Google app, or type the task in the VoiceDive app.", 8000)
            return
        }
        if (recognizer == null) {
            recognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
                setRecognitionListener(listener)
            }
        }
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        listening = true
        refreshButtons()
        setStatus("Listening…")
        recognizer?.startListening(i)
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {
            liquid?.setVoice((rmsdB + 2f) / 12f)
        }
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onPartialResults(partialResults: Bundle?) {
            val t = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
            if (!t.isNullOrBlank()) setStatus("“$t”")
        }

        override fun onResults(results: Bundle?) {
            listening = false
            refreshButtons()
            val t = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
            if (t.isNullOrBlank()) {
                setStatus("Didn't catch that. Tap 🎤 and try again.", 5000)
            } else {
                misses = 0
                handleSpoken(t)
            }
        }

        override fun onError(error: Int) {
            listening = false
            refreshButtons()
            if (running) {
                setStatus("Didn't catch that, carrying on.")
                return
            }
            // Hands-free: silence twice in a row ends the conversation.
            if (handsFreeActive && (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT)) {
                misses++
                if (misses < 2) {
                    main.postDelayed({ if (!running && !listening) startListening() }, 300)
                    return
                }
                handsFreeActive = false
                setStatus("Hands-free paused. Tap 🎤 to talk again.", 5000)
                return
            }
            setStatus(
                if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
                    "Didn't catch that. Tap 🎤 and try again."
                else "Speech problem (code $error). Try again.",
                5000
            )
        }
    }

    private fun handleSpoken(t: String) {
        val lower = t.lowercase().trim()
        if (running) {
            if (lower in setOf("stop", "stop it", "cancel", "abort", "quit")) stop() else steerTask(t)
            return
        }
        if (lower in setOf("stop", "stop listening", "that's all", "thats all", "thank you", "thanks", "bye", "goodbye")) {
            handsFreeActive = false
            setStatus("Okay. Tap 🎤 when you need me.", 4000)
            return
        }
        val q = pendingQuestion
        pendingQuestion = null
        // An answer to VoiceDive's question, unless it's old or clearly a new command.
        if (q != null && SystemClock.uptimeMillis() - pendingAt < 90_000 && !Router.isNewCommand(this, t)) {
            val base = q.first.substringBefore("\n(You asked:")
            runTask("$base\n(You asked: \"${q.second}\". The owner answered: \"$t\")")
            return
        }
        setStatus("“$t”")
        // Projector, the other device, scenes, or this screen.
        Router.handle(this, t) { msg ->
            if (!msg.startsWith("Working on it")) {
                setStatus(msg, 7000)
                speak(msg)
                listenAgainAfter(msg)
            }
        }
    }

    // ---------------------------------------------------------------- running a task

    fun runTask(goal: String) {
        if (running) {
            steerTask(goal)
            return
        }
        running = true
        cancel = false
        refreshButtons()
        setStatus("“$goal”")
        RunLog.newTask()
        RunLog.add("Goal: $goal")
        val started = SystemClock.uptimeMillis()
        worker.execute {
            try {
                val quick = if (pendingQuestionFree(goal)) quickScreenCommand(goal) else null
                if (quick != null) {
                    RunLog.add("Quick: $quick")
                    finish(quick)
                    return@execute
                }
                val hit = if (pendingQuestionFree(goal)) Shortcuts.match(this, goal) else null
                if (hit != null) {
                    RunLog.add("Shortcut: ${hit.say}")
                    if (hit.action()) {
                        finish(hit.say)
                    } else {
                        RunLog.add("Shortcut failed, asking Gemini")
                        runAgent(goal)
                    }
                } else {
                    runAgent(goal)
                }
            } catch (e: StopException) {
                RunLog.add("Stopped by owner")
                setStatus("Stopped.", 3000)
            } catch (e: Exception) {
                RunLog.add("ERROR: ${e.javaClass.simpleName}: ${e.message}")
                setStatus("Problem: ${e.message}\n(Full details: VoiceDive app → Last run log)")
                speak("Sorry, something went wrong.")
            } finally {
                RunLog.add("Total time: ${(SystemClock.uptimeMillis() - started) / 100 / 10.0}s")
                Prefs.saveLog(this, RunLog.text())
                running = false
                refreshButtons()
            }
        }
    }

    /** Simple screen commands handled instantly, no AI: back, home, scroll, pause, screenshot… */
    private fun quickScreenCommand(goal: String): String? {
        val s = Shortcuts.normalize(goal).removePrefix("now ").trim()
        fun media(code: Int, say: String): String {
            val am = getSystemService(android.media.AudioManager::class.java)
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
            return say
        }
        return when {
            Regex("^(?:go )?back$|^go back(?: a page| once)?$|^previous (?:page|screen)$").matches(s) -> {
                performGlobalAction(GLOBAL_ACTION_BACK); "Went back."
            }
            Regex("^(?:go )?home$|^go to (?:the )?home ?screen$|^close (?:this|the|all)(?: window| app| apps)?$|^minimi[sz]e(?: this)?$").matches(s) -> {
                performGlobalAction(GLOBAL_ACTION_HOME); "Went to the home screen."
            }
            Regex("^(?:show )?recent(?:s| apps)$").matches(s) -> {
                performGlobalAction(GLOBAL_ACTION_RECENTS); "Showing recent apps."
            }
            Regex("^(?:open |show )?(?:the )?notifications$").matches(s) -> {
                performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS); "Showing notifications."
            }
            Regex("^(?:take a |take )?screenshot$").matches(s) -> {
                performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT); "Screenshot taken."
            }
            Regex("^scroll(?: down)?$|^(?:go )?down$").matches(s) -> { scroll(null, "down"); "Scrolled down." }
            Regex("^scroll up$|^(?:go )?up$").matches(s) -> { scroll(null, "up"); "Scrolled up." }
            Regex("^(?:pause|stop)(?: the| this)?(?: video| music| song)?$").matches(s) ->
                media(KeyEvent.KEYCODE_MEDIA_PAUSE, "Paused.")
            Regex("^(?:play|resume|continue)(?: the| this)?(?: video| music| song)?$").matches(s) ->
                media(KeyEvent.KEYCODE_MEDIA_PLAY, "Playing.")
            Regex("^(?:next|skip)(?: video| song| track)?$").matches(s) -> media(KeyEvent.KEYCODE_MEDIA_NEXT, "Next.")
            Regex("^previous(?: video| song| track)$").matches(s) -> media(KeyEvent.KEYCODE_MEDIA_PREVIOUS, "Previous.")
            else -> null
        }
    }

    private fun pendingQuestionFree(goal: String) = !goal.contains("(You asked:")

    private fun runAgent(goal: String) {
        if (Prefs.apiKey(this).isBlank()) {
            throw Exception("Add your Gemini key in the VoiceDive app first.")
        }
        val simple = goal.split(" ").size <= 6 && !Regex("\\b(and|then|after|all|every|consolidate|compare)\\b").containsMatchIn(goal.lowercase())
        val model = if (simple && !BIG_JOB.containsMatchIn(goal) && Prefs.model(this) == Prefs.DEFAULT_MODEL) Prefs.FAST_MODEL else Prefs.model(this)
        RunLog.add("Model: $model")
        agentLoop(goal, Gemini(Prefs.apiKey(this), model))
    }

    private fun finish(msg: String) {
        RunLog.add("Done: $msg")
        setStatus(msg, 6000)
        speak(msg)
        listenAgainAfter(msg)
    }

    /** Hands-free: after the spoken reply, start listening again. */
    private fun listenAgainAfter(msg: String) {
        if (!Prefs.handsFree(this) || !handsFreeActive) return
        val delay = 900L + (if (Prefs.speak(this)) 65L * msg.length else 0L)
        main.postDelayed({ if (!running && !listening && handsFreeActive) startListening() }, delay)
    }

    @Volatile private var handsFreeActive = false
    private var misses = 0

    private fun sleepC(ms: Long) {
        var left = ms
        while (left > 0) {
            if (cancel) throw StopException()
            val s = min(100L, left)
            Thread.sleep(s)
            left -= s
        }
    }

    /** Wait until the screen stops changing (or 2.5 s), instead of a fixed pause. */
    private fun waitSettle() {
        val start = SystemClock.uptimeMillis()
        sleepC(250)
        while (SystemClock.uptimeMillis() - start < 2500) {
            if (SystemClock.uptimeMillis() - lastEventAt > 350) return
            sleepC(80)
        }
    }

    private val ACTION_KEYS = listOf(
        "open_app" to "app", "web_search" to "query", "open_url" to "url", "type" to "text",
        "save_note" to "text", "copy" to "text", "tap" to "id", "scroll" to "direction",
        "set_alarm" to "hour", "set_timer" to "seconds", "done" to "say", "ask_user" to "say"
    )

    /** Accepts {"do":"open_app","app":"Keep"} and also the sloppy {"open_app":"Keep"}. */
    private fun actionName(a: JSONObject): String {
        val named = a.optString("do").ifBlank { a.optString("action") }.lowercase().trim()
        if (named.isNotEmpty()) return named
        for ((k, field) in ACTION_KEYS) {
            if (a.has(k)) {
                if (!a.has(field) && a.opt(k) !is Boolean) a.put(field, a.opt(k))
                return k
            }
        }
        return ""
    }

    private fun screenPrint(els: List<Element>): String =
        (rootInActiveWindow?.packageName?.toString() ?: "") + "|" + els.take(40).joinToString("|") { it.label }

    private fun agentLoop(goal: String, firstGemini: Gemini) {
        var gemini = firstGemini
        val history = ArrayList<String>()
        var lastSig = ""
        var repeats = 0
        val tips = tipsFor(goal)
        var budget = if (BIG_JOB.containsMatchIn(goal)) MAX_CALLS_BIG else MAX_CALLS
        var plan: List<String> = emptyList()
        var planStep = 0
        var notes = ""
        var lastThumb: IntArray? = null
        var view = 0
        val said = ArrayList<String>()
        steer.clear()
        var call = 0
        while (true) {
            if (cancel) throw StopException()
            holdWhileListening()
            if (call >= budget) {
                if (!confirm("This is taking many steps. Keep going?")) {
                    if (cancel) throw StopException()
                    break
                }
                budget += 20
            }
            call++
            while (true) said.add(steer.poll() ?: break)
            var els = collectElements()
            // Games, editors and 3D apps draw their own screen: hardly any labelled elements to go by.
            val visual = els.count { it.label.isNotEmpty() } < 12 || tips.isNotEmpty()
            val shot = takeShot(visual)
            val changed = visiblyChanged(lastThumb, shot.thumb)
            if (changed != false) view++
            lastThumb = shot.thumb ?: lastThumb
            val prompt = buildString {
                append("Goal: ").append(goal).append('\n')
                if (said.isNotEmpty()) {
                    append("While you worked, the owner said (newest last, this overrides the goal):\n")
                    said.forEach { append("- \"").append(it).append("\"\n") }
                }
                append(tips)
                if (plan.isNotEmpty()) {
                    append("\nYour plan (you are on step $planStep):\n")
                    plan.forEachIndexed { i, p -> append("${i + 1}. $p\n") }
                }
                if (notes.isNotEmpty()) append("\nYour notes: ").append(notes).append('\n')
                if (call > 1 && changed != null) append("\nScreen changed since your last actions: ").append(if (changed) "yes" else "NO").append('\n')
                append("\nDone so far:\n")
                if (history.isEmpty()) append("(nothing yet)\n") else history.takeLast(14).forEach { append(it).append('\n') }
                append("\nCurrent app: ")
                append(rootInActiveWindow?.packageName ?: "unknown").append('\n')
                if (shot.b64 == null) append("(screenshot unavailable, use the element list)\n")
                append("Elements:\n")
                els.forEach { append(describe(it, shot)).append('\n') }
            }

            val t0 = SystemClock.uptimeMillis()
            val reply = askOrStop(gemini, prompt, shot.b64)
            RunLog.add("Gemini #$call (${(SystemClock.uptimeMillis() - t0) / 100 / 10.0}s): ${reply.take(400)}")

            // The owner spoke while Gemini was thinking: this answer is already out of date.
            holdWhileListening()
            if (steer.isNotEmpty()) {
                history.add("(the owner changed the instructions; the last plan was not carried out)")
                continue
            }

            val j = try {
                parseJson(reply)
            } catch (e: Exception) {
                history.add("(previous reply was not valid JSON)")
                continue
            }
            j.optJSONArray("plan")?.let { arr ->
                if (arr.length() > 0) {
                    plan = (0 until min(arr.length(), 15)).map { arr.optString(it) }
                    if (plan.size >= 4) budget = max(budget, MAX_CALLS_BIG)
                }
            }
            planStep = j.optInt("step", planStep).coerceIn(0, plan.size)
            if (j.has("notes")) notes = j.optString("notes").take(1200)
            val say = j.optString("say").trim()
            if (say.isNotBlank()) setStatus(if (plan.size >= 4 && planStep > 0) "$planStep/${plan.size}  $say" else say)

            val actions = j.optJSONArray("actions") ?: JSONArray().put(j)
            var screenChanged = false
            var stoppedEarly = false

            for (i in 0 until min(actions.length(), MAX_ACTIONS_PER_CALL)) {
                if (cancel) throw StopException()
                holdWhileListening()
                if (steer.isNotEmpty()) {
                    stoppedEarly = true
                    break
                }
                val a = actions.optJSONObject(i) ?: continue
                val act = actionName(a)

                if (act == "done") {
                    finish(a.optString("say").ifBlank { say.ifBlank { "Done." } })
                    return
                }
                if (act == "ask_user") {
                    val q = a.optString("say").ifBlank { say.ifBlank { "I need a bit more detail." } }
                    pendingQuestion = Pair(goal, q)
                    pendingAt = SystemClock.uptimeMillis()
                    RunLog.add("Asked: $q")
                    setStatus("$q\n(Tap 🎤 to answer)")
                    speak(q)
                    listenAgainAfter(q)
                    return
                }

                // Find the element this action refers to.
                var target: Element? = null
                if (a.has("id") && !screenChanged) target = els.firstOrNull { it.id == a.optInt("id", -1) }
                val label = a.optString("label").trim()
                if (target == null && label.isNotEmpty()) {
                    if (screenChanged) els = collectElements()
                    target = findByLabel(els, label)
                }
                val needsTarget = (act == "tap" || act == "long_press") && !a.has("x")
                if (needsTarget && target == null) {
                    history.add("Could not find \"${label.ifEmpty { a.optString("id") }}\" on screen; stopped that plan.")
                    stoppedEarly = true
                    break
                }

                val what = describeAction(act, a, target)

                // Stuck-detection: the same action on an unchanged screen.
                // On self-drawn screens the same tap can be right twice in one plan, and the picture tells if it worked.
                val sig = what + "#" + screenPrint(els) + if (visual && shot.thumb != null) "#$view.$i" else ""
                if (sig == lastSig) {
                    repeats++
                    RunLog.add("Repeat detected ($repeats): $what")
                    history.add("NOTE: \"$what\" was already done on this same screen and changed nothing. Do something different.")
                    if (repeats >= 2) {
                        val strong = "gemini-3.8-flash"
                        if (Prefs.model(this) != strong && !gemini.isModel(strong)) {
                            gemini = Gemini(Prefs.apiKey(this), strong)
                            RunLog.add("Switching to $strong for the rest of this task")
                            setStatus("Thinking harder…")
                            repeats = 0
                        } else {
                            finish("I got stuck on this screen. Try telling me the next step.")
                            return
                        }
                    }
                    stoppedEarly = true
                    break
                }
                lastSig = sig

                if (needsConfirm(act, a, target)) {
                    if (!confirm("Allow this?\n${what}")) {
                        if (cancel) throw StopException()
                        RunLog.add("Owner said no to: $what")
                        finish("Okay, I stopped before that step.")
                        return
                    }
                }

                val result = try {
                    execute(act, a, target, shot)
                } catch (e: StopException) {
                    throw e
                } catch (e: Exception) {
                    "failed: ${e.message}"
                }
                history.add("${history.size + 1}. $what -> $result")
                RunLog.add("Did: $what -> $result")
                if (result.startsWith("failed") || result.startsWith("no ") || result.startsWith("unknown")) {
                    stoppedEarly = true
                    break
                }
                if (act in SCREEN_CHANGERS || (act == "type" && a.optBoolean("submit"))) {
                    waitSettle()
                    screenChanged = true
                } else {
                    sleepC(150)
                }
            }

            if (j.optBoolean("finish") && !stoppedEarly) {
                finish(say.ifBlank { "Done." })
                return
            }
        }
        finish("I couldn't finish that in time. Try saying it more simply.")
    }

    private fun tipsFor(goal: String): String {
        val g = goal.lowercase()
        fun has(words: String) = Regex("\\b(?:$words)\\b").containsMatchIn(g)
        return when {
            has("youtube|spotify|movie|song|music") && !has("edit|trim|cut|games?") -> ""
            has("trim|timeline|reel|capcut|inshot|kinemaster|clips?|edit (?:a |the |my |this )?video") -> VIDEO_TIPS
            has("sculpt|3d|paint|sketch|draw|nomad|blender|tinkercad") -> MODEL_TIPS
            has("games?|chess|ludo|puzzle|solitaire|sudoku|wordle|2048|level|play (?:against|with|as)") -> GAME_TIPS
            else -> ""
        }
    }

    // ---- talking while it works

    private val steer = java.util.concurrent.ConcurrentLinkedQueue<String>()

    /** The owner said something during a task: finish the current touch, then follow it. */
    private fun steerTask(t: String) {
        RunLog.add("Owner said while working: $t")
        steer.add(t)
        setStatus("Got it: “$t”")
    }

    /** Hands off the screen while the owner is talking. */
    private fun holdWhileListening() {
        val start = SystemClock.uptimeMillis()
        while (listening && SystemClock.uptimeMillis() - start < 15_000) sleepC(100)
    }

    /** null = can't tell. The top strip is ignored because of the clock. */
    private fun visiblyChanged(a: IntArray?, b: IntArray?): Boolean? {
        if (a == null || b == null) return null
        return (THUMB * 2 until THUMB * THUMB).any { kotlin.math.abs(a[it] - b[it]) > 9 }
    }

    private val THUMB = 48

    private fun thumbOf(bmp: Bitmap): IntArray {
        val t = Bitmap.createScaledBitmap(bmp, THUMB, THUMB, true)
        val px = IntArray(THUMB * THUMB)
        t.getPixels(px, 0, THUMB, 0, 0, THUMB, THUMB)
        if (t !== bmp) t.recycle()
        for (i in px.indices) px[i] = (Color.red(px[i]) * 3 + Color.green(px[i]) * 6 + Color.blue(px[i])) / 10
        return px
    }

    @Volatile private var activeGemini: Gemini? = null

    private fun ask(g: Gemini, prompt: String, b64: String?): String {
        activeGemini = g
        for (attempt in 1..5) {
            if (cancel) throw StopException()
            try {
                return g.generate(SYSTEM, prompt, b64)
            } catch (e: StopException) {
                throw e
            } catch (e: RateLimitException) {
                RunLog.add("Free limit hit, waiting ${e.waitSeconds}s")
                for (left in e.waitSeconds downTo 1) {
                    setStatus("Gemini free limit reached. Waiting ${left}s…")
                    sleepC(1000)
                }
            }
        }
        throw Exception("Gemini's free limit is used up for now. Try again in a minute.")
    }

    private fun askOrStop(g: Gemini, prompt: String, b64: String?): String = try {
        ask(g, prompt, b64)
    } catch (e: StopException) {
        throw e
    } catch (e: Exception) {
        if (cancel) throw StopException() else throw e
    }

    private fun parseJson(text: String): JSONObject {
        val s = text.indexOf('{')
        val e = text.lastIndexOf('}')
        return JSONObject(text.substring(s, e + 1))
    }

    private fun findByLabel(els: List<Element>, label: String): Element? {
        val q = label.lowercase()
        val exact = els.filter { it.label.lowercase() == q }
        val pool = exact.ifEmpty { els.filter { it.label.lowercase().contains(q) } }
        return pool.firstOrNull { it.node.isClickable || it.node.isEditable } ?: pool.firstOrNull()
    }

    private fun needsConfirm(action: String, a: JSONObject, target: Element?): Boolean {
        if (a.optBoolean("risky")) return true
        val acting = action == "tap" || action == "long_press" || action == "enter" ||
            (action == "type" && a.optBoolean("submit"))
        return acting && target != null && RISKY.containsMatchIn(target.label)
    }

    private fun confirm(question: String): Boolean {
        val latch = CountDownLatch(1)
        confirmAnswer = false
        confirmLatch = latch
        main.post {
            if (!::statusView.isInitialized) return@post
            statusView.text = question
            statusView.visibility = View.VISIBLE
            confirmRow.visibility = View.VISIBLE
        }
        speak(question.replace('\n', ' '))
        var waited = 0
        while (!latch.await(250, TimeUnit.MILLISECONDS)) {
            if (cancel) break
            waited += 250
            if (waited > 60_000) break
        }
        main.post { if (::confirmRow.isInitialized) confirmRow.visibility = View.GONE }
        confirmLatch = null
        return confirmAnswer && !cancel
    }

    private fun answer(yes: Boolean) {
        confirmAnswer = yes
        confirmLatch?.countDown()
    }

    // ---------------------------------------------------------------- seeing

    @Volatile private var lastShotAt = 0L

    private fun takeShot(sharp: Boolean = false): Shot {
        val b = wm.currentWindowMetrics.bounds
        val sw = b.width()
        val sh = b.height()
        if (!Prefs.screenshots(this)) {
            // Screen-reading only (no picture). Needed on ColorOS 17, which stops apps that capture the screen.
            return Shot(null, sw / 1000f, sh / 1000f, null)
        }
        lastShotAt = SystemClock.uptimeMillis()
        // Hide our own bar and glow so they don't cover what the model needs to see.
        onMain {
            bar?.visibility = View.INVISIBLE
            glow?.visibility = View.INVISIBLE
            liquid?.visibility = View.INVISIBLE
        }
        val latch = CountDownLatch(1)
        var bmp: Bitmap? = null
        try {
            Thread.sleep(60)
            takeScreenshot(Display.DEFAULT_DISPLAY, shotExecutor,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(r: AccessibilityService.ScreenshotResult) {
                        try {
                            val hw = Bitmap.wrapHardwareBuffer(r.hardwareBuffer, r.colorSpace)
                            bmp = hw?.copy(Bitmap.Config.ARGB_8888, false)
                            hw?.recycle()
                            r.hardwareBuffer.close()
                        } catch (e: Exception) {
                        }
                        latch.countDown()
                    }

                    override fun onFailure(errorCode: Int) {
                        latch.countDown()
                    }
                })
            latch.await(4, TimeUnit.SECONDS)
        } catch (e: Exception) {
        } finally {
            onMain {
                if (Prefs.bubbleShown(this)) {
                    bar?.visibility = View.VISIBLE
                    liquid?.visibility = View.VISIBLE
                }
                glow?.visibility = View.VISIBLE
            }
        }

        val src = bmp
        val w0 = src?.width ?: sw
        val h0 = src?.height ?: sh
        val f = min(1f, (if (sharp) 1408f else 896f) / max(w0, h0))
        val outW = max(1, (w0 * f).toInt())
        val outH = max(1, (h0 * f).toInt())
        if (src == null) return Shot(null, sw / 1000f, sh / 1000f, null)

        val scaled = Bitmap.createScaledBitmap(src, outW, outH, true)
        val bos = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, if (sharp) 70 else 55, bos)
        val thumb = thumbOf(scaled)
        if (scaled !== src) scaled.recycle()
        src.recycle()
        return Shot(Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP), sw / 1000f, sh / 1000f, thumb)
    }

    private fun collectElements(): List<Element> {
        val out = ArrayList<Element>()
        val roots = try {
            windows.mapNotNull { it.root }
        } catch (e: Exception) {
            emptyList()
        }.ifEmpty { listOfNotNull(rootInActiveWindow) }

        fun walk(n: AccessibilityNodeInfo, depth: Int) {
            if (out.size >= 120 || depth > 40 || !n.isVisibleToUser) return
            val r = Rect()
            n.getBoundsInScreen(r)
            val label = listOf(n.text, n.contentDescription, n.hintText)
                .firstOrNull { !it.isNullOrBlank() }?.toString()?.replace('\n', ' ')?.take(60) ?: ""
            val useful = n.isClickable || n.isLongClickable || n.isEditable || n.isScrollable ||
                n.isCheckable || label.isNotEmpty()
            if (useful && !r.isEmpty) out.add(Element(out.size + 1, n, r, label))
            for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, depth + 1) }
        }

        for (r in roots) {
            if (r.packageName?.toString() == packageName) continue
            walk(r, 0)
        }
        return out
    }

    private fun describe(e: Element, shot: Shot): String {
        val n = e.node
        val cls = n.className?.toString()?.substringAfterLast('.') ?: "View"
        val cx = (e.rect.exactCenterX() / shot.sx).toInt()
        val cy = (e.rect.exactCenterY() / shot.sy).toInt()
        return buildString {
            append("[${e.id}] $cls")
            if (e.label.isNotEmpty()) append(" \"${e.label}\"")
            append(" @($cx,$cy)")
            if (n.isEditable) append(" editable")
            if (n.isFocused) append(" focused")
            if (n.isClickable) append(" clickable")
            if (n.isScrollable) append(" scrollable")
            if (n.isCheckable) append(if (n.isChecked) " checked" else " unchecked")
            n.rangeInfo?.let { r -> append(" slider ${r.current.toInt()}/${r.max.toInt()}") }
        }
    }

    private fun describeAction(action: String, a: JSONObject, target: Element?): String = buildString {
        append(action)
        if (target != null) append(" \"${target.label.ifEmpty { "#" + target.id }}\"")
        a.optString("text").takeIf { it.isNotBlank() }?.let { append(" \"$it\"") }
        a.optString("query").takeIf { it.isNotBlank() }?.let { append(" \"$it\"") }
        a.optString("url").takeIf { it.isNotBlank() }?.let { append(" $it") }
        a.optString("direction").takeIf { it.isNotBlank() }?.let { append(" $it") }
        a.optString("app").takeIf { it.isNotBlank() }?.let { append(" $it") }
        if (target == null && a.has("x")) append(" at (${a.optInt("x")},${a.optInt("y")})")
        if (a.has("x2")) append(" to (${a.optInt("x2")},${a.optInt("y2")})")
        if (a.has("scale")) append(" x${a.optDouble("scale")}")
        if (a.has("degrees")) append(" ${a.optInt("degrees")}°")
        a.optJSONArray("strokes")?.let { append(" ${it.length()} strokes ${it.toString().hashCode()}") }
        a.optJSONArray("fingers")?.let { append(" $it") }
    }

    // ---------------------------------------------------------------- acting

    private fun execute(action: String, a: JSONObject, target: Element?, shot: Shot): String {
        return when (action) {
            "tap" -> when {
                target != null -> clickNode(target)
                else -> point(a, shot)?.let { if (tapAt(it.x, it.y, 60)) "tapped" else "failed: tap" }
                    ?: "no target given"
            }
            "long_press" -> {
                val p = target?.let { PointF(it.rect.exactCenterX(), it.rect.exactCenterY()) } ?: point(a, shot)
                    ?: return "no target given"
                if (tapAt(p.x, p.y, a.optLong("ms", 800).coerceIn(500, 10_000))) "long-pressed" else "failed: long press"
            }
            "type" -> typeText(target, a.optString("text"), a.optBoolean("submit"))
            "enter" -> pressEnter()
            "scroll" -> scroll(target, a.optString("direction", "down").lowercase())
            "swipe" -> {
                val p = point(a, shot) ?: return "no start point"
                if (!a.has("x2") || !a.has("y2")) return "no end point"
                val q = at(a.optDouble("x2"), a.optDouble("y2"), shot)
                if (swipe(p.x, p.y, q.x, q.y)) "swiped" else "failed: swipe"
            }
            "double_tap" -> {
                val p = target?.let { PointF(it.rect.exactCenterX(), it.rect.exactCenterY()) } ?: point(a, shot)
                    ?: return "no target given"
                main.post { glow?.showTap(p.x, p.y) }
                fun dot(start: Long) = GestureDescription.StrokeDescription(Path().apply { moveTo(p.x, p.y) }, start, 50)
                if (strokes(listOf(dot(0), dot(160)))) "double-tapped" else "failed: double tap"
            }
            "drag" -> {
                val p = target?.let { PointF(it.rect.exactCenterX(), it.rect.exactCenterY()) } ?: point(a, shot)
                    ?: return "no start point"
                if (!a.has("x2") || !a.has("y2")) return "no end point"
                val q = at(a.optDouble("x2"), a.optDouble("y2"), shot)
                val ok = drag(p, q, a.optLong("hold", 0).coerceIn(0, 3000), a.optLong("ms", 700).coerceIn(150, 8000))
                if (ok) "dragged" else "failed: drag"
            }
            "pinch" -> {
                val p = point(a, shot) ?: return "no centre point"
                val f = a.optDouble("scale", 2.0).coerceIn(0.1, 10.0).toFloat()
                if (twoFingers(p, f, 0f)) "pinched" else "failed: pinch"
            }
            "rotate" -> {
                val p = point(a, shot) ?: return "no centre point"
                if (twoFingers(p, 1f, a.optDouble("degrees", 90.0).coerceIn(-170.0, 170.0).toFloat())) "rotated" else "failed: rotate"
            }
            "pan" -> {
                val p = point(a, shot) ?: return "no start point"
                if (!a.has("x2") || !a.has("y2")) return "no end point"
                val q = at(a.optDouble("x2"), a.optDouble("y2"), shot)
                val gap = dp(50).toFloat()
                fun finger(dx: Float) = GestureDescription.StrokeDescription(
                    line(PointF(p.x + dx, p.y), PointF(q.x + dx, q.y)), 0, 600
                )
                if (strokes(listOf(finger(-gap), finger(gap)))) "moved the view" else "failed: pan"
            }
            "draw" -> drawStrokes(a.optJSONArray("strokes") ?: return "no strokes given", shot)
            "touches" -> {
                val f = a.optJSONArray("fingers") ?: return "no fingers given"
                val list = (0 until min(f.length(), 5)).mapNotNull { k ->
                    val o = f.optJSONObject(k) ?: return@mapNotNull null
                    val p = point(o, shot) ?: return@mapNotNull null
                    val q = if (o.has("x2") && o.has("y2")) at(o.optDouble("x2"), o.optDouble("y2"), shot) else p
                    GestureDescription.StrokeDescription(line(p, q), 0, o.optLong("ms", 500).coerceIn(50, 10_000))
                }
                if (list.isEmpty()) "no fingers given" else if (strokes(list)) "touched" else "failed: touches"
            }
            "back" -> { performGlobalAction(GLOBAL_ACTION_BACK); "went back" }
            "home" -> { performGlobalAction(GLOBAL_ACTION_HOME); "went home" }
            "recents" -> { performGlobalAction(GLOBAL_ACTION_RECENTS); "opened recent apps" }
            "notifications" -> { performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS); "opened notifications" }
            "open_app" -> {
                val app = Apps.find(this, a.optString("app"))
                    ?: return "no app called \"${a.optString("app")}\". Installed: " +
                        Apps.list(this).joinToString(", ") { it.first }.take(500)
                if (Apps.launch(this, app.second)) "opened ${app.first}" else "failed: couldn't open ${app.first}"
            }
            "web_search" -> {
                val q = a.optString("query").ifBlank { a.optString("text") }
                if (q.isBlank()) "no query given"
                else if (Apps.webSearch(this, q, browserFor(a))) "searched \"$q\"" else "failed: no browser"
            }
            "open_url" -> {
                val u = a.optString("url")
                if (u.isBlank()) "no url given" else if (Apps.view(this, u, browserFor(a))) "opened $u" else "failed: can't open link"
            }
            "screenshot" -> {
                if (performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)) "took a screenshot (saved to Photos)" else "failed: screenshot"
            }
            "paste" -> {
                val n = target?.node?.takeIf { it.isEditable } ?: findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                    ?: return "no text field to paste into"
                if (n.performAction(AccessibilityNodeInfo.ACTION_PASTE)) "pasted" else "failed: paste"
            }
            "set_progress" -> {
                val n = target?.node ?: return "no seek bar given (use its id)"
                val r = n.rangeInfo ?: return "that element isn't a slider/seek bar"
                val pct = a.optDouble("percent", -1.0)
                val value = if (pct >= 0) r.min + (r.max - r.min) * (pct / 100.0).toFloat() else a.optDouble("value").toFloat()
                val args = Bundle().apply {
                    putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, value.coerceIn(r.min, r.max))
                }
                if (n.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id, args)) "moved to $value"
                else "failed: this seek bar can't be set directly; tap on it instead"
            }
            "media" -> {
                val code = when (a.optString("key")) {
                    "play_pause" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                    "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
                    "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
                    "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
                    "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
                    "forward" -> KeyEvent.KEYCODE_MEDIA_FAST_FORWARD
                    "rewind" -> KeyEvent.KEYCODE_MEDIA_REWIND
                    else -> return "unknown media key"
                }
                val am = getSystemService(android.media.AudioManager::class.java)
                am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
                am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
                "sent media ${a.optString("key")}"
            }
            "set_alarm" -> {
                if (!a.has("hour")) return "no hour given"
                val h = a.optInt("hour")
                val m = a.optInt("minute", 0)
                if (h !in 0..23 || m !in 0..59) return "no valid time given"
                if (Shortcuts.setAlarm(this, h, m, a.optString("label"))) "alarm set for %02d:%02d".format(h, m)
                else "failed: no clock app accepted the alarm"
            }
            "set_timer" -> {
                val secs = a.optInt("seconds", 0)
                if (secs <= 0) "no timer length given"
                else if (Shortcuts.setTimer(this, secs)) "timer set for ${secs}s" else "failed: no clock app accepted the timer"
            }
            "save_note" -> {
                val text = a.optString("text")
                if (text.isBlank()) return "no note text given"
                val i = Intent(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_SUBJECT, a.optString("title", "VoiceDive note"))
                    .putExtra(Intent.EXTRA_TEXT, text)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val keep = Intent(i).setPackage("com.google.android.keep")
                val notesPkg = Apps.find(this, "notes")?.second
                if (Apps.start(this, keep)) "opened Google Keep with the note (tap Save/back to keep it)"
                else if (notesPkg != null && Apps.start(this, Intent(i).setPackage(notesPkg))) "opened Notes with the note"
                else if (Apps.start(this, Intent.createChooser(i, "Save note").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)))
                    "opened a notes app picker with the note"
                else "failed: no notes app"
            }
            "copy" -> {
                val text = a.optString("text")
                onMain {
                    getSystemService(android.content.ClipboardManager::class.java)
                        .setPrimaryClip(android.content.ClipData.newPlainText("VoiceDive", text))
                }
                "copied ${text.length} characters"
            }
            "wait" -> { sleepC(a.optLong("ms", 2000).coerceIn(200, 15_000)); "waited" }
            else -> "unknown action '$action'"
        }
    }

    private val BROWSERS = setOf(
        "com.android.chrome", "com.brave.browser", "org.mozilla.firefox", "com.microsoft.emmx",
        "com.opera.browser", "com.heytap.browser", "com.coloros.browser", "com.sec.android.app.sbrowser",
        "com.vivaldi.browser", "com.duckduckgo.mobile.android"
    )

    /** Which browser to use: the one named, else the browser already open, else the default. */
    private fun browserFor(a: JSONObject): String? {
        val named = a.optString("browser").ifBlank { a.optString("app") }
        if (named.isNotBlank()) Apps.find(this, named)?.let { return it.second }
        val current = rootInActiveWindow?.packageName?.toString()
        return if (current != null && current in BROWSERS) current else null
    }

    private fun point(a: JSONObject, shot: Shot): PointF? {
        if (!a.has("x") || !a.has("y")) return null
        return at(a.optDouble("x"), a.optDouble("y"), shot)
    }

    private fun isWebContent(node: AccessibilityNodeInfo): Boolean {
        var n: AccessibilityNodeInfo? = node
        var depth = 0
        while (n != null && depth < 30) {
            if (n.className?.toString()?.contains("WebView") == true) return true
            n = n.parent
            depth++
        }
        return false
    }

    private fun clickNode(e: Element): String {
        main.post { glow?.showTap(e.rect.exactCenterX(), e.rect.exactCenterY()) }
        // Web pages often ignore accessibility clicks: tap them like a finger.
        if (isWebContent(e.node) && tapAt(e.rect.exactCenterX(), e.rect.exactCenterY(), 60)) return "tapped (touch, web page)"
        var n: AccessibilityNodeInfo? = e.node
        while (n != null && !n.isClickable) n = n.parent
        if (n != null && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return "tapped"
        return if (tapAt(e.rect.exactCenterX(), e.rect.exactCenterY(), 60)) "tapped (by touch)" else "failed: tap"
    }

    private fun typeText(target: Element?, text: String, submit: Boolean): String {
        var node: AccessibilityNodeInfo? = target?.node
        if (node == null || !node.isEditable) {
            if (target != null) {
                clickNode(target)
                sleepC(400)
            }
            node = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        }
        if (node == null || !node.isEditable) {
            // Some apps open a search screen first; give it a moment and look again.
            sleepC(500)
            node = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                ?: collectElements().firstOrNull { it.node.isEditable }?.node
        }
        if (node == null || !node.isEditable) return "no editable text field found"
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        // Type progressively so it looks (and behaves) like real typing; fields with suggestions react too.
        if (text.length in 2..200) {
            val steps = min(text.length, 40)
            for (k in 1 until steps) {
                if (cancel) throw StopException()
                val part = Bundle().apply {
                    putCharSequence(
                        AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                        text.substring(0, text.length * k / steps)
                    )
                }
                node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, part)
                Thread.sleep(35)
            }
        }
        if (!node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return "failed: typing"
        if (submit) {
            sleepC(200)
            return "typed, " + pressEnter()
        }
        return "typed"
    }

    private fun pressEnter(): String {
        val n = findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return "no focused text field"
        val ok = n.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        return if (ok) "pressed enter" else "failed: enter"
    }

    private fun scroll(target: Element?, dir: String): String {
        var n: AccessibilityNodeInfo? = target?.node
        while (n != null && !n.isScrollable) n = n.parent
        if (n != null) {
            val act = if (dir == "down" || dir == "right") AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            if (n.performAction(act)) return "scrolled $dir"
        }
        val b = wm.currentWindowMetrics.bounds
        val cx = b.width() / 2f
        val cy = b.height() / 2f
        val dy = b.height() * 0.3f
        val dx = b.width() * 0.3f
        val ok = when (dir) {
            "up" -> swipe(cx, cy - dy, cx, cy + dy)
            "left" -> swipe(cx - dx, cy, cx + dx, cy)
            "right" -> swipe(cx + dx, cy, cx - dx, cy)
            else -> swipe(cx, cy + dy, cx, cy - dy)
        }
        return if (ok) "scrolled $dir" else "failed: scroll"
    }

    private fun tapAt(x: Float, y: Float, duration: Long): Boolean {
        main.post { glow?.showTap(x, y) }
        return gesture(Path().apply { moveTo(x, y) }, duration)
    }

    private fun swipe(x1: Float, y1: Float, x2: Float, y2: Float): Boolean =
        gesture(Path().apply { moveTo(x1, y1); lineTo(x2, y2) }, 300)

    private fun gesture(path: Path, duration: Long): Boolean =
        strokes(listOf(GestureDescription.StrokeDescription(path, 0, duration)))

    /** A 0..1000 position as a point on the screen, kept just inside the edges (gestures outside are rejected). */
    private fun at(x: Double, y: Double, shot: Shot) = PointF(
        (x.coerceIn(1.0, 999.0) * shot.sx).toFloat(), (y.coerceIn(1.0, 999.0) * shot.sy).toFloat()
    )

    private fun line(p: PointF, q: PointF) = Path().apply {
        moveTo(p.x, p.y)
        if (p != q) lineTo(q.x, q.y)
    }

    /** Press, optionally hold until the app "picks it up", then move and let go. */
    private fun drag(p: PointF, q: PointF, hold: Long, ms: Long): Boolean {
        main.post { glow?.showTap(p.x, p.y) }
        if (hold == 0L) return gesture(line(p, q), ms)
        val first = GestureDescription.StrokeDescription(line(p, p), 0, hold, true)
        if (!strokes(listOf(first))) return false
        return strokes(listOf(first.continueStroke(line(p, q), 0, ms, false)))
    }

    /** Pinch and twist around a point: two fingers on opposite sides. */
    private fun twoFingers(c: PointF, scale: Float, degrees: Float): Boolean {
        val b = wm.currentWindowMetrics.bounds
        val far = min(b.width(), b.height()) * 0.28f
        val near = max(far / max(scale, 1f / scale), dp(24).toFloat())
        val from = if (scale > 1f) near else far
        val to = if (scale > 1f) far else if (scale < 1f) near else far
        fun finger(side: Int) = Path().apply {
            for (i in 0..24) {
                val t = i / 24f
                val r = (from + (to - from) * t) * side
                val a = Math.toRadians((degrees * t).toDouble())
                val x = (c.x + r * kotlin.math.cos(a).toFloat()).coerceIn(1f, b.width() - 2f)
                val y = (c.y + r * kotlin.math.sin(a).toFloat()).coerceIn(1f, b.height() - 2f)
                if (i == 0) moveTo(x, y) else lineTo(x, y)
            }
        }
        return strokes(listOf(1, -1).map { GestureDescription.StrokeDescription(finger(it), 0, 600) })
    }

    private fun drawStrokes(all: JSONArray, shot: Shot): String {
        var drawn = 0
        for (k in 0 until min(all.length(), 60)) {
            if (cancel) throw StopException()
            if (steer.isNotEmpty()) break
            val s = all.optJSONArray(k) ?: continue
            val pts = (0 until min(s.length() / 2, 200)).map { at(s.optDouble(it * 2, 500.0), s.optDouble(it * 2 + 1, 500.0), shot) }
            if (pts.isEmpty()) continue
            var len = 0f
            val path = Path().apply {
                moveTo(pts[0].x, pts[0].y)
                for (i in 1 until pts.size) {
                    lineTo(pts[i].x, pts[i].y)
                    len += kotlin.math.hypot(pts[i].x - pts[i - 1].x, pts[i].y - pts[i - 1].y)
                }
            }
            val density = resources.displayMetrics.density
            if (gesture(path, (len / density * 0.9f).toLong().coerceIn(80, 4000))) drawn++
            sleepC(60)
        }
        return if (drawn == 0) "failed: drawing" else "drew $drawn of ${all.length()} strokes"
    }

    private fun strokes(list: List<GestureDescription.StrokeDescription>): Boolean {
        val b = GestureDescription.Builder()
        list.forEach { b.addStroke(it) }
        val latch = CountDownLatch(1)
        var ok = false
        barPassThrough(true)
        try {
            val sent = dispatchGesture(b.build(), object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    ok = true
                    latch.countDown()
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    latch.countDown()
                }
            }, null)
            if (!sent) return false
            latch.await(3000 + list.maxOf { it.startTime + it.duration }, TimeUnit.MILLISECONDS)
        } finally {
            barPassThrough(false)
        }
        return ok
    }
}
