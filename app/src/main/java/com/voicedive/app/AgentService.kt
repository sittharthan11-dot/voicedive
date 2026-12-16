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

class Shot(val b64: String?, val scale: Float, val w: Int, val h: Int)

/**
 * The "hands and eyes": an accessibility service with a Skydive-style bar at the
 * bottom of the screen. It listens, tries an instant shortcut, and otherwise asks
 * Gemini for a short plan of actions and carries them out.
 */
class AgentService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: AgentService? = null

        private const val MAX_CALLS = 12
        private const val MAX_ACTIONS_PER_CALL = 6
        private const val IDLE = 0xFF1E88E5.toInt()
        private const val LISTEN = 0xFFE53935.toInt()
        private const val BUSY = 0xFFFB8C00.toInt()

        private val RISKY = Regex(
            "\\b(send|delete|remove|pay|buy|purchase|order|post|publish|transfer|uninstall|erase|reset|submit|subscribe|book|call)\\b",
            RegexOption.IGNORE_CASE
        )

        private val SCREEN_CHANGERS = setOf(
            "tap", "long_press", "enter", "back", "home", "recents", "notifications",
            "open_app", "open_url", "web_search", "scroll", "swipe", "set_alarm", "set_timer"
        )

        private const val SYSTEM = """You operate an Android tablet for its owner, quickly and carefully.
Each turn you get: the owner's goal, what has been done so far, a screenshot, and a numbered list of elements on the CURRENT screen with centre coordinates in screenshot pixels.
Plan the next 1 to 5 actions you can confidently predict, so the owner waits less.
Reply with ONLY this JSON:
{"say": "very short status or answer for the owner",
 "actions": [ {action}, ... ],
 "finish": true only if the goal will certainly be complete after these actions}
Each action is an object with "do" set to one of:
 "tap", "long_press": use "id" (or "label" after the screen has changed; or "x","y" as a last resort)
 "type": "text"; optional "id"/"label" of the field (otherwise the focused field); "submit": true presses enter after
 "enter": press enter/search on the keyboard
 "scroll": "direction" up/down/left/right ("down" reveals content further down); optional "id" of the list
 "swipe": "x","y","x2","y2"
 "back", "home", "recents", "notifications"
 "open_app": "app" (app name) - fastest way to start an app
 "web_search": "query" - opens a Google search in the browser
 "open_url": "url"
 "set_alarm": "hour" (0-23), "minute", optional "label" - sets the alarm directly
 "set_timer": "seconds" - starts a timer directly
 "wait": wait 2 seconds for something to load
 "done": the goal is already complete (put the result in "say")
 "ask_user": you need information only the owner has, or the goal is unclear (put the question in "say")
Any action may add "risky": true if it sends a message, posts, deletes, pays, buys, books, calls or cannot be undone.
Rules:
- Element ids are only valid for the CURRENT screen. After an action that changes the screen (tap, open_app, enter...), refer to later elements by their visible "label" text instead of "id".
- Typical batch: [{"do":"tap","id":4},{"do":"type","text":"lo-fi music","submit":true}].
- Prefer open_app, web_search, open_url, set_alarm and set_timer over navigating by hand. For alarms and timers ALWAYS use set_alarm/set_timer, never the Clock app screens.
- Time pickers, number wheels and sliders are hard to operate: if you meet one, use ask_user instead of saving a wrong value. Never press Save/Done on a form unless every field shows the value the owner asked for.
- Never type passwords, card numbers, PINs or one-time codes: use ask_user so the owner does that part.
- If something did not work, try a different way.
- Keep "say" under 12 words."""
    }

    private lateinit var wm: WindowManager
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val shotExecutor = Executors.newSingleThreadExecutor()

    // overlay
    private var bar: LinearLayout? = null
    private lateinit var barParams: WindowManager.LayoutParams
    private var glow: GlowView? = null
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
            textSize = 17f
            gravity = Gravity.CENTER
            setLineSpacing(0f, 1.15f)
            setPadding(dp(20), dp(12), dp(20), dp(12))
            background = rounded(0xF0202124.toInt(), 22)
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
            if (!show) glow?.stopGlow()
        }
    }

    /** Shows text in the pill. hideAfterMs = 0 keeps it until replaced. */
    private fun setStatus(s: String?, hideAfterMs: Long = 0) {
        main.post {
            if (!::statusView.isInitialized) return@post
            hideStatus?.let { main.removeCallbacks(it) }
            if (s.isNullOrBlank()) {
                statusView.visibility = View.GONE
            } else {
                statusView.text = s
                statusView.visibility = View.VISIBLE
                if (hideAfterMs > 0) {
                    val r = Runnable { if (!running && !listening) statusView.visibility = View.GONE }
                    hideStatus = r
                    main.postDelayed(r, hideAfterMs)
                }
            }
        }
    }

    private fun refreshButtons() = main.post {
        if (!::stopView.isInitialized || !::micView.isInitialized) return@post
        stopView.visibility = if (running) View.VISIBLE else View.GONE
        micView.background = circle(
            when {
                listening -> LISTEN
                running -> BUSY
                else -> IDLE
            }
        )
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
            running -> stop()
            listening -> recognizer?.stopListening()
            else -> startListening()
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
        override fun onRmsChanged(rmsdB: Float) {}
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
                handleSpoken(t)
            }
        }

        override fun onError(error: Int) {
            listening = false
            refreshButtons()
            setStatus(
                if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
                    "Didn't catch that. Tap 🎤 and try again."
                else "Speech problem (code $error). Try again.",
                5000
            )
        }
    }

    private fun handleSpoken(t: String) {
        val q = pendingQuestion
        pendingQuestion = null
        if (q != null) {
            runTask("${q.first}\n(You asked: \"${q.second}\". The owner answered: \"$t\")")
            return
        }
        setStatus("“$t”")
        // Projector, the other device, scenes, or this screen.
        Router.handle(this, t) { msg ->
            if (!msg.startsWith("Working on it")) {
                setStatus(msg, 7000)
                speak(msg)
            }
        }
    }

    // ---------------------------------------------------------------- running a task

    fun runTask(goal: String) {
        if (running) return
        running = true
        cancel = false
        refreshButtons()
        setStatus("“$goal”")
        RunLog.clear()
        RunLog.add("Goal: $goal")
        val started = SystemClock.uptimeMillis()
        worker.execute {
            try {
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

    private fun pendingQuestionFree(goal: String) = !goal.contains("(You asked:")

    private fun runAgent(goal: String) {
        if (Prefs.apiKey(this).isBlank()) {
            throw Exception("Add your Gemini key in the VoiceDive app first.")
        }
        agentLoop(goal, Gemini(Prefs.apiKey(this), Prefs.model(this)))
    }

    private fun finish(msg: String) {
        RunLog.add("Done: $msg")
        setStatus(msg, 6000)
        speak(msg)
    }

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

    private fun agentLoop(goal: String, gemini: Gemini) {
        val history = ArrayList<String>()
        for (call in 1..MAX_CALLS) {
            if (cancel) throw StopException()
            val shot = takeShot()
            var els = collectElements()
            val prompt = buildString {
                append("Goal: ").append(goal).append("\n\nDone so far:\n")
                if (history.isEmpty()) append("(nothing yet)\n") else history.takeLast(14).forEach { append(it).append('\n') }
                append("\nScreen: ${shot.w}x${shot.h} screenshot pixels. Current app: ")
                append(rootInActiveWindow?.packageName ?: "unknown").append('\n')
                if (shot.b64 == null) append("(screenshot unavailable, use the element list)\n")
                append("Elements:\n")
                els.forEach { append(describe(it, shot.scale)).append('\n') }
            }

            val t0 = SystemClock.uptimeMillis()
            val reply = ask(gemini, prompt, shot.b64)
            RunLog.add("Gemini #$call (${(SystemClock.uptimeMillis() - t0) / 100 / 10.0}s): ${reply.take(400)}")

            val j = try {
                parseJson(reply)
            } catch (e: Exception) {
                history.add("(previous reply was not valid JSON)")
                continue
            }
            val say = j.optString("say").trim()
            if (say.isNotBlank()) setStatus(say)

            val actions = j.optJSONArray("actions") ?: JSONArray().put(j)
            var screenChanged = false
            var stoppedEarly = false

            for (i in 0 until min(actions.length(), MAX_ACTIONS_PER_CALL)) {
                if (cancel) throw StopException()
                val a = actions.optJSONObject(i) ?: continue
                val act = a.optString("do").ifBlank { a.optString("action") }.lowercase().trim()

                if (act == "done") {
                    finish(a.optString("say").ifBlank { say.ifBlank { "Done." } })
                    return
                }
                if (act == "ask_user") {
                    val q = a.optString("say").ifBlank { say.ifBlank { "I need a bit more detail." } }
                    pendingQuestion = Pair(goal, q)
                    RunLog.add("Asked: $q")
                    setStatus("$q\n(Tap 🎤 to answer)")
                    speak(q)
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
                if (needsConfirm(act, a, target)) {
                    if (!confirm("Allow this?\n${what}")) {
                        if (cancel) throw StopException()
                        RunLog.add("Owner said no to: $what")
                        finish("Okay, I stopped before that step.")
                        return
                    }
                }

                val result = try {
                    execute(act, a, target, shot.scale)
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

    private fun ask(g: Gemini, prompt: String, b64: String?): String {
        for (attempt in 1..5) {
            if (cancel) throw StopException()
            try {
                return g.generate(SYSTEM, prompt, b64)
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

    private fun takeShot(): Shot {
        val b = wm.currentWindowMetrics.bounds
        val sw = b.width()
        val sh = b.height()
        if (!Prefs.screenshots(this)) {
            // Screen-reading only (no picture). Needed on ColorOS 17, which stops apps that capture the screen.
            val f = min(1f, 896f / max(sw, sh))
            val outW = max(1, (sw * f).toInt())
            return Shot(null, sw.toFloat() / outW, outW, max(1, (sh * f).toInt()))
        }
        lastShotAt = SystemClock.uptimeMillis()
        // Hide our own bar and glow so they don't cover what the model needs to see.
        onMain {
            bar?.visibility = View.INVISIBLE
            glow?.visibility = View.INVISIBLE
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
                if (Prefs.bubbleShown(this)) bar?.visibility = View.VISIBLE
                glow?.visibility = View.VISIBLE
            }
        }

        val src = bmp
        val w0 = src?.width ?: sw
        val h0 = src?.height ?: sh
        val f = min(1f, 896f / max(w0, h0))
        val outW = max(1, (w0 * f).toInt())
        val outH = max(1, (h0 * f).toInt())
        val scale = sw.toFloat() / outW
        if (src == null) return Shot(null, scale, outW, outH)

        val scaled = Bitmap.createScaledBitmap(src, outW, outH, true)
        val bos = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 55, bos)
        if (scaled !== src) scaled.recycle()
        src.recycle()
        return Shot(Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP), scale, outW, outH)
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

    private fun describe(e: Element, scale: Float): String {
        val n = e.node
        val cls = n.className?.toString()?.substringAfterLast('.') ?: "View"
        val cx = (e.rect.exactCenterX() / scale).toInt()
        val cy = (e.rect.exactCenterY() / scale).toInt()
        return buildString {
            append("[${e.id}] $cls")
            if (e.label.isNotEmpty()) append(" \"${e.label}\"")
            append(" @($cx,$cy)")
            if (n.isEditable) append(" editable")
            if (n.isFocused) append(" focused")
            if (n.isClickable) append(" clickable")
            if (n.isScrollable) append(" scrollable")
            if (n.isCheckable) append(if (n.isChecked) " checked" else " unchecked")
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
    }

    // ---------------------------------------------------------------- acting

    private fun execute(action: String, a: JSONObject, target: Element?, scale: Float): String {
        return when (action) {
            "tap" -> when {
                target != null -> clickNode(target)
                else -> point(a, scale)?.let { if (tapAt(it.x, it.y, 60)) "tapped" else "failed: tap" }
                    ?: "no target given"
            }
            "long_press" -> {
                val p = target?.let { PointF(it.rect.exactCenterX(), it.rect.exactCenterY()) } ?: point(a, scale)
                    ?: return "no target given"
                if (tapAt(p.x, p.y, 800)) "long-pressed" else "failed: long press"
            }
            "type" -> typeText(target, a.optString("text"), a.optBoolean("submit"))
            "enter" -> pressEnter()
            "scroll" -> scroll(target, a.optString("direction", "down").lowercase())
            "swipe" -> {
                val p = point(a, scale) ?: return "no start point"
                if (!a.has("x2") || !a.has("y2")) return "no end point"
                val x2 = a.optDouble("x2").toFloat() * scale
                val y2 = a.optDouble("y2").toFloat() * scale
                if (swipe(p.x, p.y, x2, y2)) "swiped" else "failed: swipe"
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
                else if (Apps.webSearch(this, q, null)) "searched \"$q\"" else "failed: no browser"
            }
            "open_url" -> {
                val u = a.optString("url")
                if (u.isBlank()) "no url given" else if (Apps.view(this, u, null)) "opened $u" else "failed: can't open link"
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
            "wait" -> { sleepC(2000); "waited" }
            else -> "unknown action '$action'"
        }
    }

    private fun point(a: JSONObject, scale: Float): PointF? {
        if (!a.has("x") || !a.has("y")) return null
        return PointF(a.optDouble("x").toFloat() * scale, a.optDouble("y").toFloat() * scale)
    }

    private fun clickNode(e: Element): String {
        main.post { glow?.showTap(e.rect.exactCenterX(), e.rect.exactCenterY()) }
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

    private fun gesture(path: Path, duration: Long): Boolean {
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, duration))
            .build()
        val latch = CountDownLatch(1)
        var ok = false
        barPassThrough(true)
        try {
            val sent = dispatchGesture(g, object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    ok = true
                    latch.countDown()
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    latch.countDown()
                }
            }, null)
            if (!sent) return false
            latch.await(3, TimeUnit.SECONDS)
        } finally {
            barPassThrough(false)
        }
        return ok
    }
}
