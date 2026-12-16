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
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.util.Base64
import android.view.Display
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class StopException : Exception("stopped")

class Element(val id: Int, val node: AccessibilityNodeInfo, val rect: Rect, val label: String)

class Shot(val b64: String?, val scale: Float, val w: Int, val h: Int)

/**
 * The "hands and eyes": an accessibility service that shows a floating mic,
 * listens, looks at the screen, asks Gemini for the next step and carries it out.
 */
class AgentService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: AgentService? = null

        private const val MAX_STEPS = 25
        private const val IDLE = 0xFF1E88E5.toInt()
        private const val LISTEN = 0xFFE53935.toInt()
        private const val BUSY = 0xFFFB8C00.toInt()

        private val RISKY = Regex(
            "\\b(send|delete|remove|pay|buy|purchase|order|post|publish|transfer|uninstall|erase|reset|submit|subscribe|book|call)\\b",
            RegexOption.IGNORE_CASE
        )

        private const val SYSTEM = """You are VoiceDive, an agent that operates an Android tablet for its owner.
Each turn you get the owner's goal, the steps taken so far, a screenshot, and a numbered list of on-screen elements with their centre coordinates in screenshot pixels.
Choose exactly ONE next action. Reply with ONLY a JSON object with these keys:
{"thought": "short reasoning",
 "action": "tap" | "long_press" | "type" | "enter" | "scroll" | "swipe" | "back" | "home" | "recents" | "notifications" | "open_app" | "wait" | "done" | "ask_user",
 "id": element number to act on (prefer this over x/y),
 "x": number, "y": number (only if no element fits; screenshot pixels),
 "x2": number, "y2": number (end point for swipe),
 "text": "text to type",
 "submit": true to press enter after typing,
 "direction": "up" | "down" | "left" | "right" (for scroll; "down" reveals content further down),
 "app": "app name for open_app",
 "risky": true if this action sends a message, posts, deletes, pays, buys, books, calls or otherwise cannot be undone,
 "say": "one short sentence for the owner (required for done and ask_user)"}
Rules:
- Use open_app to launch apps instead of hunting on the home screen.
- To type, use "type" with the id of the text field.
- When the goal is complete, use "done" and say briefly what you did.
- If you need information only the owner has, or the goal is unclear, use "ask_user".
- Never type passwords, card numbers, PINs or one-time codes: use "ask_user" and tell the owner to do that part.
- If the last step did not change anything, try a different approach.
- Keep "say" very short."""
    }

    private lateinit var wm: WindowManager
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val shotExecutor = Executors.newSingleThreadExecutor()

    private var root: LinearLayout? = null
    private lateinit var params: WindowManager.LayoutParams
    private lateinit var statusView: TextView
    private lateinit var micView: TextView
    private lateinit var stopView: TextView
    private lateinit var confirmRow: LinearLayout

    private var tts: TextToSpeech? = null
    private var recognizer: SpeechRecognizer? = null

    @Volatile private var running = false
    @Volatile private var cancel = false
    @Volatile private var listening = false
    @Volatile private var confirmLatch: CountDownLatch? = null
    @Volatile private var confirmAnswer = false
    private var pendingQuestion: Pair<String, String>? = null

    // ---------------------------------------------------------------- lifecycle

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        wm = getSystemService(WindowManager::class.java)
        tts = TextToSpeech(this) { _ -> }
        buildOverlay()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {
        stop()
    }

    override fun onDestroy() {
        instance = null
        cancel = true
        try {
            root?.let { wm.removeView(it) }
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
    }

    private fun rounded(color: Int) = GradientDrawable().apply {
        cornerRadius = dp(14).toFloat()
        setColor(color)
    }

    private fun pill(label: String, color: Int, onClick: () -> Unit) = TextView(this).apply {
        text = label
        setTextColor(Color.WHITE)
        textSize = 15f
        gravity = Gravity.CENTER
        setPadding(dp(16), dp(8), dp(16), dp(8))
        background = rounded(color)
        setOnClickListener { onClick() }
    }

    private fun buildOverlay() {
        statusView = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 14f
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = rounded(0xE6222222.toInt())
            maxWidth = dp(280)
            visibility = View.GONE
        }
        confirmRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
            addView(pill("Yes", 0xFF2E7D32.toInt()) { answer(true) })
            addView(pill("No", 0xFFC62828.toInt()) { answer(false) },
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { leftMargin = dp(8) })
        }
        micView = TextView(this).apply {
            text = "🎤"
            textSize = 24f
            gravity = Gravity.CENTER
            background = circle(IDLE)
        }
        stopView = pill("■ Stop", 0xFFC62828.toInt()) { stop() }.apply { visibility = View.GONE }

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(statusView)
            addView(confirmRow, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) })
            addView(micView, LinearLayout.LayoutParams(dp(58), dp(58)).apply { topMargin = dp(6) })
            addView(stopView, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) })
        }
        root = col

        params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(8)
            y = dp(220)
        }

        micView.setOnTouchListener(object : View.OnTouchListener {
            var sx = 0f
            var sy = 0f
            var px = 0
            var py = 0
            var moved = false
            override fun onTouch(v: View, e: MotionEvent): Boolean {
                when (e.action) {
                    MotionEvent.ACTION_DOWN -> {
                        sx = e.rawX; sy = e.rawY; px = params.x; py = params.y; moved = false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = e.rawX - sx
                        val dy = e.rawY - sy
                        if (abs(dx) > dp(8) || abs(dy) > dp(8)) moved = true
                        if (moved) {
                            params.x = px + dx.toInt()
                            params.y = py + dy.toInt()
                            wm.updateViewLayout(col, params)
                        }
                    }
                    MotionEvent.ACTION_UP -> if (!moved) {
                        v.performClick()
                        onMicTapped()
                    }
                }
                return true
            }
        })

        wm.addView(col, params)
        setStatus("VoiceDive is on. Tap 🎤 and speak.")
        main.postDelayed({ if (!running && !listening) setStatus(null) }, 4000)
    }

    private fun setStatus(s: String?) = main.post {
        if (s.isNullOrBlank()) {
            statusView.visibility = View.GONE
        } else {
            statusView.text = s
            statusView.visibility = View.VISIBLE
        }
    }

    private fun refreshButtons() = main.post {
        stopView.visibility = if (running) View.VISIBLE else View.GONE
        micView.background = circle(
            when {
                listening -> LISTEN
                running -> BUSY
                else -> IDLE
            }
        )
    }

    private fun speak(s: String) {
        if (Prefs.speak(this)) tts?.speak(s, TextToSpeech.QUEUE_FLUSH, null, "vd")
    }

    fun stop() {
        cancel = true
        confirmLatch?.countDown()
        if (listening) {
            recognizer?.cancel()
            listening = false
        }
        tts?.stop()
        setStatus("Stopped.")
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
            setStatus("Open the VoiceDive app and tap \"Allow microphone\".")
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            setStatus("No speech engine found. Install or update the Google app, or type the task in the VoiceDive app.")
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
                setStatus("Didn't catch that. Tap 🎤 and try again.")
            } else {
                setStatus("“$t”")
                handleSpoken(t)
            }
        }

        override fun onError(error: Int) {
            listening = false
            refreshButtons()
            setStatus(
                if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
                    "Didn't catch that. Tap 🎤 and try again."
                else "Speech problem (code $error). Try again."
            )
        }
    }

    private fun handleSpoken(t: String) {
        val q = pendingQuestion
        pendingQuestion = null
        val goal = if (q != null) "${q.first}\n(You asked: \"${q.second}\". The owner answered: \"$t\")" else t
        runTask(goal)
    }

    // ---------------------------------------------------------------- agent loop

    fun runTask(goal: String) {
        if (running) return
        val key = Prefs.apiKey(this)
        if (key.isBlank()) {
            setStatus("Add your Gemini key in the VoiceDive app first.")
            return
        }
        running = true
        cancel = false
        refreshButtons()
        worker.execute {
            try {
                agentLoop(goal, Gemini(key, Prefs.model(this)))
            } catch (e: StopException) {
                setStatus("Stopped.")
            } catch (e: Exception) {
                setStatus("Problem: ${e.message}")
                speak("Sorry, something went wrong.")
            } finally {
                running = false
                refreshButtons()
            }
        }
    }

    private fun sleepC(ms: Long) {
        var left = ms
        while (left > 0) {
            if (cancel) throw StopException()
            val s = min(200L, left)
            Thread.sleep(s)
            left -= s
        }
    }

    private fun agentLoop(goal: String, gemini: Gemini) {
        val history = ArrayList<String>()
        setStatus("Working on it…")
        for (step in 1..MAX_STEPS) {
            if (cancel) throw StopException()
            val shot = takeShot()
            val els = collectElements()
            val prompt = buildString {
                append("Goal: ").append(goal).append("\n\nSteps so far:\n")
                if (history.isEmpty()) append("(none)\n") else history.takeLast(12).forEach { append(it).append('\n') }
                append("\nScreen: ${shot.w}x${shot.h} screenshot pixels. Current app: ")
                append(rootInActiveWindow?.packageName ?: "unknown").append('\n')
                if (shot.b64 == null) append("(screenshot unavailable, use the element list)\n")
                append("Elements:\n")
                els.forEach { append(describe(it, shot.scale)).append('\n') }
            }

            val reply = ask(gemini, prompt, shot.b64)
            val j = try {
                parseJson(reply)
            } catch (e: Exception) {
                history.add("$step. (unreadable reply, ignored)")
                continue
            }
            val action = j.optString("action").lowercase().trim()
            val say = j.optString("say").trim()
            val target = els.firstOrNull { it.id == j.optInt("id", -1) }
            if (say.isNotBlank()) setStatus(say)

            if (action == "done") {
                val m = say.ifBlank { "Done." }
                setStatus(m); speak(m)
                return
            }
            if (action == "ask_user") {
                val q = say.ifBlank { "I need a bit more detail." }
                pendingQuestion = Pair(goal, q)
                setStatus("$q\n(Tap 🎤 to answer)")
                speak(q)
                return
            }

            val what = describeAction(action, j, target)
            if (needsConfirm(action, j, target)) {
                if (!confirm("Allow this? ${say.ifBlank { what }}")) {
                    if (cancel) throw StopException()
                    setStatus("Okay, I stopped before: $what")
                    speak("Okay, I won't do that.")
                    return
                }
            }

            val result = try {
                execute(action, j, target, shot.scale)
            } catch (e: StopException) {
                throw e
            } catch (e: Exception) {
                "failed: ${e.message}"
            }
            history.add("$step. $what -> $result")
            sleepC(1200)
        }
        setStatus("I stopped after $MAX_STEPS steps.")
        speak("I stopped after $MAX_STEPS steps.")
    }

    private fun ask(g: Gemini, prompt: String, b64: String?): String {
        for (attempt in 1..5) {
            if (cancel) throw StopException()
            try {
                return g.generate(SYSTEM, prompt, b64)
            } catch (e: RateLimitException) {
                setStatus("Free limit hit, waiting ${e.waitSeconds}s…")
                sleepC(e.waitSeconds * 1000L)
            }
        }
        throw Exception("Gemini free limit reached. Try again in a minute.")
    }

    private fun parseJson(text: String): JSONObject {
        val s = text.indexOf('{')
        val e = text.lastIndexOf('}')
        return JSONObject(text.substring(s, e + 1))
    }

    private fun needsConfirm(action: String, j: JSONObject, target: Element?): Boolean {
        if (j.optBoolean("risky")) return true
        val acting = action == "tap" || action == "long_press" || action == "enter" ||
            (action == "type" && j.optBoolean("submit"))
        return acting && target != null && RISKY.containsMatchIn(target.label)
    }

    private fun confirm(question: String): Boolean {
        val latch = CountDownLatch(1)
        confirmAnswer = false
        confirmLatch = latch
        main.post {
            statusView.text = question
            statusView.visibility = View.VISIBLE
            confirmRow.visibility = View.VISIBLE
        }
        speak(question)
        var waited = 0
        while (!latch.await(250, TimeUnit.MILLISECONDS)) {
            if (cancel) break
            waited += 250
            if (waited > 60_000) break
        }
        main.post { confirmRow.visibility = View.GONE }
        confirmLatch = null
        return confirmAnswer && !cancel
    }

    private fun answer(yes: Boolean) {
        confirmAnswer = yes
        confirmLatch?.countDown()
    }

    // ---------------------------------------------------------------- seeing

    private fun takeShot(): Shot {
        val b = wm.currentWindowMetrics.bounds
        val sw = b.width()
        val sh = b.height()
        val latch = CountDownLatch(1)
        var bmp: Bitmap? = null
        try {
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
            latch.await(5, TimeUnit.SECONDS)
        } catch (e: Exception) {
        }

        val src = bmp
        val w0 = src?.width ?: sw
        val h0 = src?.height ?: sh
        val f = min(1f, 1024f / max(w0, h0))
        val outW = max(1, (w0 * f).toInt())
        val outH = max(1, (h0 * f).toInt())
        val scale = sw.toFloat() / outW
        if (src == null) return Shot(null, scale, outW, outH)

        val scaled = Bitmap.createScaledBitmap(src, outW, outH, true)
        val bos = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 60, bos)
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
            if (out.size >= 150 || depth > 40 || !n.isVisibleToUser) return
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
            if (n.isClickable) append(" clickable")
            if (n.isScrollable) append(" scrollable")
            if (n.isCheckable) append(if (n.isChecked) " checked" else " unchecked")
        }
    }

    private fun describeAction(action: String, j: JSONObject, target: Element?): String = buildString {
        append(action)
        if (target != null) append(" [${target.id}] \"${target.label}\"")
        j.optString("text").takeIf { it.isNotBlank() }?.let { append(" text=\"$it\"") }
        j.optString("direction").takeIf { it.isNotBlank() }?.let { append(" $it") }
        j.optString("app").takeIf { it.isNotBlank() }?.let { append(" \"$it\"") }
        if (target == null && j.has("x")) append(" at (${j.optInt("x")},${j.optInt("y")})")
    }

    // ---------------------------------------------------------------- acting

    private fun execute(action: String, j: JSONObject, target: Element?, scale: Float): String {
        return when (action) {
            "tap" -> when {
                target != null -> clickNode(target)
                else -> point(j, scale)?.let { if (tapAt(it.x, it.y, 60)) "tapped" else "tap failed" }
                    ?: "no target given"
            }
            "long_press" -> when {
                target != null && target.node.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK) -> "long-pressed"
                target != null -> if (tapAt(target.rect.exactCenterX(), target.rect.exactCenterY(), 800)) "long-pressed" else "failed"
                else -> point(j, scale)?.let { if (tapAt(it.x, it.y, 800)) "long-pressed" else "failed" }
                    ?: "no target given"
            }
            "type" -> typeText(target, j.optString("text"), j.optBoolean("submit"))
            "enter" -> pressEnter()
            "scroll" -> scroll(target, j.optString("direction", "down").lowercase())
            "swipe" -> {
                val a = point(j, scale) ?: return "no start point"
                if (!j.has("x2") || !j.has("y2")) return "no end point"
                val x2 = j.optDouble("x2").toFloat() * scale
                val y2 = j.optDouble("y2").toFloat() * scale
                if (swipe(a.x, a.y, x2, y2)) "swiped" else "swipe failed"
            }
            "back" -> { performGlobalAction(GLOBAL_ACTION_BACK); "went back" }
            "home" -> { performGlobalAction(GLOBAL_ACTION_HOME); "went home" }
            "recents" -> { performGlobalAction(GLOBAL_ACTION_RECENTS); "opened recent apps" }
            "notifications" -> { performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS); "opened notifications" }
            "open_app" -> openApp(j.optString("app"))
            "wait" -> { sleepC(2000); "waited" }
            else -> "unknown action '$action'"
        }
    }

    private fun point(j: JSONObject, scale: Float): PointF? {
        if (!j.has("x") || !j.has("y")) return null
        return PointF(j.optDouble("x").toFloat() * scale, j.optDouble("y").toFloat() * scale)
    }

    private fun clickNode(e: Element): String {
        var n: AccessibilityNodeInfo? = e.node
        while (n != null && !n.isClickable) n = n.parent
        if (n != null && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return "tapped [${e.id}]"
        return if (tapAt(e.rect.exactCenterX(), e.rect.exactCenterY(), 60)) "tapped [${e.id}] by touch" else "tap failed"
    }

    private fun typeText(target: Element?, text: String, submit: Boolean): String {
        var node: AccessibilityNodeInfo? = target?.node
        if (node == null || !node.isEditable) {
            if (target != null) {
                clickNode(target)
                sleepC(500)
            }
            node = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        }
        if (node == null || !node.isEditable) return "no editable text field found"
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (!ok) return "typing failed"
        if (submit) {
            sleepC(300)
            return "typed, " + pressEnter()
        }
        return "typed"
    }

    private fun pressEnter(): String {
        val n = findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return "no focused text field"
        val ok = n.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        return if (ok) "pressed enter" else "enter failed"
    }

    private fun scroll(target: Element?, dir: String): String {
        var n: AccessibilityNodeInfo? = target?.node
        while (n != null && !n.isScrollable) n = n.parent
        if (n != null) {
            val a = if (dir == "down" || dir == "right") AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            if (n.performAction(a)) return "scrolled $dir"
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
        return if (ok) "scrolled $dir" else "scroll failed"
    }

    private fun tapAt(x: Float, y: Float, duration: Long): Boolean =
        gesture(Path().apply { moveTo(x, y) }, duration)

    private fun swipe(x1: Float, y1: Float, x2: Float, y2: Float): Boolean =
        gesture(Path().apply { moveTo(x1, y1); lineTo(x2, y2) }, 350)

    private fun gesture(path: Path, duration: Long): Boolean {
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, duration))
            .build()
        val latch = CountDownLatch(1)
        var ok = false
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
        return ok
    }

    private fun openApp(name: String): String {
        val q = name.lowercase().trim()
        if (q.isEmpty()) return "no app name given"
        val pm = packageManager
        val apps = pm.queryIntentActivities(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0
        ).map { Pair(it.loadLabel(pm).toString(), it.activityInfo.packageName) }
        val hit = apps.firstOrNull { it.first.lowercase() == q }
            ?: apps.firstOrNull { it.first.lowercase().contains(q) }
            ?: apps.firstOrNull { it.first.length >= 3 && q.contains(it.first.lowercase()) }
            ?: return "no app called \"$name\". Installed: " + apps.joinToString(", ") { it.first }.take(600)
        val launch = pm.getLaunchIntentForPackage(hit.second) ?: return "can't open ${hit.first}"
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(launch)
        sleepC(1500)
        return "opened ${hit.first}"
    }
}
