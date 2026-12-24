package com.voicedive.app

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlin.concurrent.thread

/** The VoiceDive home screen: talk, quick actions, projector remote, devices and setup. */
class MainActivity : Activity() {

    companion object {
        const val EXTRA_ASK_PLAY = "ask_play"

        private const val BG = 0xFF111216.toInt()
        private const val CARD = 0xFF1C1D23.toInt()
        private const val FIELD = 0xFF2A2B33.toInt()
        private const val TEXT = 0xFFF1F1F4.toInt()
        private const val MUTED = 0xFF9A9BA6.toInt()
        private const val ACCENT = 0xFF1E88E5.toInt()
        private const val ACCENT2 = 0xFF7E57C2.toInt()
        private const val GOOD = 0xFF2E7D32.toInt()
        private const val BAD = 0xFFC62828.toInt()
        private const val KEYC = 0xFF30313A.toInt()
    }

    private lateinit var col: LinearLayout
    private lateinit var statusLine: TextView
    private lateinit var resultText: TextView
    private lateinit var micBtn: TextView
    private lateinit var askCard: LinearLayout
    private lateinit var targetChips: List<TextView>
    private var target = Router.Target.AUTO

    private lateinit var keyEdit: EditText
    private lateinit var modelEdit: EditText
    private lateinit var tvIpEdit: EditText
    private lateinit var tvCodeEdit: EditText
    private lateinit var tvStatus: TextView
    private lateinit var linkCodeEdit: EditText
    private lateinit var peerIpEdit: EditText
    private lateinit var linkStatus: TextView
    private lateinit var roleChips: List<TextView>
    private lateinit var setupBody: LinearLayout
    private lateinit var logText: TextView
    private lateinit var speakToggle: TextView

    private var recognizer: SpeechRecognizer? = null
    private var listening = false
    private var tts: android.speech.tts.TextToSpeech? = null
    private var convo = false
    private var misses = 0
    private var convoTarget = Router.Target.AUTO

    // ---------------------------------------------------------------- small UI kit

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun rounded(color: Int, radius: Int = 16) = GradientDrawable().apply {
        cornerRadius = dp(radius).toFloat()
        setColor(color)
    }

    private fun text(parent: ViewGroup, t: String, size: Float = 14f, color: Int = TEXT, bold: Boolean = false) =
        TextView(this).apply {
            text = t
            textSize = size
            setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
            setLineSpacing(0f, 1.15f)
            setPadding(0, dp(2), 0, dp(4))
        }.also { parent.addView(it) }

    private fun card(title: String?): LinearLayout {
        val c = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(CARD, 20)
            setPadding(dp(16), dp(14), dp(16), dp(16))
        }
        col.addView(c, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(14) })
        if (title != null) text(c, title, 17f, TEXT, true)
        return c
    }

    private fun button(label: String, color: Int = ACCENT, size: Float = 15f, onClick: () -> Unit) =
        TextView(this).apply {
            text = label
            textSize = size
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = rounded(color, 14)
            setOnClickListener { onClick() }
        }

    /** A row of equal-width views. */
    private fun row(parent: ViewGroup, vararg views: View) {
        val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (v in views) r.addView(v, LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(4), dp(4), dp(4), dp(4)) })
        parent.addView(r, LinearLayout.LayoutParams(-1, -2))
    }

    private fun spacer() = View(this)

    private fun field(parent: ViewGroup, hint: String, value: String, password: Boolean = false) =
        EditText(this).apply {
            this.hint = hint
            setText(value)
            setTextColor(TEXT)
            setHintTextColor(MUTED)
            textSize = 15f
            background = rounded(FIELD, 12)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            inputType = if (password) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            else InputType.TYPE_CLASS_TEXT
        }.also { parent.addView(it, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(4), dp(6), dp(4), dp(6)) }) }

    private fun chips(parent: ViewGroup, labels: List<String>, onPick: (Int) -> Unit): List<TextView> {
        val list = ArrayList<TextView>()
        val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        labels.forEachIndexed { i, l ->
            val c = TextView(this).apply {
                text = l
                textSize = 13f
                gravity = Gravity.CENTER
                setTextColor(TEXT)
                setPadding(dp(8), dp(9), dp(8), dp(9))
                setOnClickListener { onPick(i) }
            }
            list.add(c)
            r.addView(c, LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(3), dp(4), dp(3), dp(4)) })
        }
        parent.addView(r, LinearLayout.LayoutParams(-1, -2))
        return list
    }

    private fun selectChip(list: List<TextView>, index: Int) {
        list.forEachIndexed { i, c -> c.background = rounded(if (i == index) ACCENT else FIELD, 20) }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private fun bg(work: () -> String, done: (String) -> Unit) {
        thread {
            val msg = try {
                work()
            } catch (e: Exception) {
                "Problem: ${e.message}"
            }
            runOnUiThread { done(msg) }
        }
    }

    // ---------------------------------------------------------------- screen

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.migrate(this)
        window.decorView.setBackgroundColor(BG)
        window.statusBarColor = BG
        window.navigationBarColor = BG
        col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(24), dp(16), dp(40))
        }
        val scroll = ScrollView(this).apply { addView(col) }
        setContentView(scroll)

        // Header
        text(col, "VoiceDive", 30f, TEXT, true)
        statusLine = text(col, "", 13f, MUTED)
        col.addView(View(this), LinearLayout.LayoutParams(-1, dp(10)))

        buildProblemCard()
        buildAskCard()
        buildTalkCard()
        buildQuickCard()
        buildRemoteCard()
        buildDevicesCard()
        buildFriendsCard()
        buildSetupCard()
        buildOnOffCard()
        buildLogCard()

        Link.start(this)
        tts = android.speech.tts.TextToSpeech(this) { _ -> }
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(i: Intent?) {
        if (i != null && i.getBooleanExtra(EXTRA_ASK_PLAY, false)) {
            i.removeExtra(EXTRA_ASK_PLAY)
            askCard.visibility = View.VISIBLE
            resultText.text = "Projector is on. What should I put on?"
            listen(Router.Target.PROJECTOR)
        }
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    override fun onDestroy() {
        tts?.shutdown()
        recognizer?.destroy()
        super.onDestroy()
    }

    private fun refreshStatus() {
        val role = Prefs.role(this)
        val agent = if (AgentService.instance != null) "✅ screen control" else "⬜ screen control off"
        val tv = if (Tv.isPaired(this)) "✅ projector" else "⬜ projector not paired"
        val linked = if (Prefs.linkCode(this).isNotBlank()) "✅ link code set" else "⬜ no link code"
        val key = if (Prefs.apiKey(this).isNotBlank()) "✅ Gemini" else "⬜ no Gemini key"
        statusLine.text = "This is your ${role}  ·  $agent  ·  $tv  ·  $linked  ·  $key"
        if (::tvStatus.isInitialized) {
            tvStatus.text = if (Tv.isPaired(this)) "Paired with ${Prefs.tvHost(this)}" else "Not paired yet."
        }
        if (::linkStatus.isInitialized) {
            val other = Prefs.otherRole(this)
            val ip = Prefs.peerIp(this).ifBlank { Link.peers[other] ?: "" }
            linkStatus.text = if (ip.isBlank()) "Looking for your $other on this Wi-Fi…" else "Found your $other at $ip"
        }
    }

    // ---------------------------------------------------------------- cards

    private fun buildProblemCard() {
        val report = Prefs.problems(this)
        if (report.isBlank()) return
        val c = card("⚠  VoiceDive hit a problem")
        c.background = rounded(0xFF4A1F22.toInt(), 20)
        text(c, "Copy this and send it to Claude so it can be fixed.", 13f, MUTED)
        text(c, report.lines().take(6).joinToString("\n"), 12f, TEXT)
        row(c, button("Copy report", KEYC) {
            getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newPlainText("VoiceDive problem", report))
            toast("Report copied")
        }, button("Dismiss", KEYC) {
            Prefs.clearProblems(this)
            c.visibility = View.GONE
        })
    }

    private fun buildAskCard() {
        askCard = card("What should I put on?")
        askCard.background = rounded(0xFF23264A.toInt(), 20)
        text(askCard, "Tap one, or just say it.", 13f, MUTED)
        row(askCard,
            button("Netflix", 0xFFB71C1C.toInt()) { projector("open netflix") },
            button("YouTube", 0xFFD32F2F.toInt()) { projector("open youtube") })
        row(askCard,
            button("JioHotstar", 0xFF1A237E.toInt()) { projector("open hotstar") },
            button("Prime Video", 0xFF00838F.toInt()) { projector("open prime video") })
        row(askCard,
            button("🎤  Say something", ACCENT2) { listen(Router.Target.PROJECTOR) },
            button("Close", KEYC) { askCard.visibility = View.GONE })
        askCard.visibility = View.GONE
    }

    private fun buildTalkCard() {
        val c = card(null)
        micBtn = TextView(this).apply {
            text = "🎤"
            textSize = 38f
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(ACCENT)
            }
            setOnClickListener {
                if (listening || convo) {
                    convo = false
                    stopListening()
                    resultText.text = "Okay. Tap the mic when you need me."
                } else {
                    convo = Prefs.handsFree(this@MainActivity)
                    misses = 0
                    listen(target)
                }
            }
        }
        val wrap = LinearLayout(this).apply { gravity = Gravity.CENTER }
        wrap.addView(micBtn, LinearLayout.LayoutParams(dp(110), dp(110)))
        c.addView(wrap, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6); bottomMargin = dp(6) })
        resultText = TextView(this).apply {
            text = "Tap the mic and say what you want."
            textSize = 17f
            gravity = Gravity.CENTER
            setTextColor(TEXT)
            setPadding(dp(8), dp(6), dp(8), dp(10))
        }
        c.addView(resultText)
        text(c, "Send to", 12f, MUTED)
        val other = Prefs.otherRole(this)
        targetChips = chips(c, listOf("Auto", "This ${Prefs.role(this)}", "Projector", "My $other")) { i ->
            target = listOf(Router.Target.AUTO, Router.Target.LOCAL, Router.Target.PROJECTOR, Router.Target.PEER)[i]
            selectChip(targetChips, i)
        }
        selectChip(targetChips, 0)
        lateinit var hf: TextView
        hf = button(if (Prefs.handsFree(this)) "🗣  Hands-free: on" else "🗣  Hands-free: off", KEYC, 14f) {
            val on = !Prefs.handsFree(this)
            Prefs.setHandsFree(this, on)
            hf.text = if (on) "🗣  Hands-free: on" else "🗣  Hands-free: off"
        }
        row(c, hf)
        text(c, "Hands-free: after each answer it speaks and listens again. Say \"stop\" or stay quiet to end.", 12f, MUTED)
        if (AgentService.instance == null && Prefs.role(this) == "phone") {
            text(c, "Remote mode: this phone opens apps and controls the projector and your tab. Tapping this phone's screen needs Accessibility (blocked on ColorOS 17).", 12f, MUTED)
        }
        val typed = field(c, "Or type: \"turn on the projector\", \"on tab open YouTube\"…", "")
        row(c, button("Send") {
            val t = typed.text.toString().trim()
            if (t.isNotEmpty()) {
                typed.setText("")
                run(t, target)
            }
        })
    }

    private fun buildQuickCard() {
        val c = card("Quick")
        row(c, button("Projector on", GOOD) { projector("turn on the projector") },
            button("Projector off", BAD) { projector("turn off the projector") })
        row(c, button("▶  My setup", ACCENT2) { run("my setup", Router.Target.AUTO) },
            button("Netflix", 0xFFB71C1C.toInt()) { projector("open netflix") })
        row(c, button("YouTube", 0xFFD32F2F.toInt()) { projector("open youtube") },
            button("JioHotstar", 0xFF1A237E.toInt()) { projector("open hotstar") })
    }

    private fun key(label: String, code: Int) = button(label, KEYC, 18f) {
        bg({ Tv.key(this, code); "" }) { if (it.isNotEmpty()) resultText.text = it }
    }

    private fun buildRemoteCard() {
        val c = card("Projector remote")
        row(c, spacer(), key("▲", Tv.UP), spacer())
        row(c, key("◀", Tv.LEFT), button("OK", ACCENT, 18f) {
            bg({ Tv.key(this, Tv.OK); "" }) { if (it.isNotEmpty()) resultText.text = it }
        }, key("▶", Tv.RIGHT))
        row(c, spacer(), key("▼", Tv.DOWN), spacer())
        row(c, key("Back", Tv.BACK), key("Home", Tv.HOME), key("⏯", Tv.PLAY_PAUSE))
        row(c, key("Vol −", Tv.VOL_DOWN), key("Mute", Tv.MUTE), key("Vol +", Tv.VOL_UP))
        row(c, key("⏮", Tv.PREVIOUS), button("⏻ Off", BAD) { projector("turn off the projector") }, key("⏭", Tv.NEXT))
    }

    private fun buildDevicesCard() {
        val c = card("Devices")

        text(c, "Projector", 15f, TEXT, true)
        text(c, "Pair once: the projector shows a 6-character code, you type it here. Projector and this device must be on the same Wi-Fi.", 13f, MUTED)
        tvIpEdit = field(c, "Projector IP (tap Find)", Prefs.tvHost(this))
        row(c, button("Find projector", KEYC) {
            tvStatus.text = "Searching the Wi-Fi…"
            thread {
                val found = try {
                    Tv.discover(this)
                } catch (e: Exception) {
                    emptyList()
                }
                runOnUiThread {
                    if (found.isEmpty()) {
                        tvStatus.text = "Not found. Is the projector on? You can also type its IP (projector Settings → Network)."
                    } else {
                        tvIpEdit.setText(found[0].second)
                        tvStatus.text = "Found ${found[0].first} at ${found[0].second}. Now tap Pair."
                    }
                }
            }
        }, button("Pair") {
            val ip = tvIpEdit.text.toString().trim()
            if (ip.isEmpty()) {
                toast("Tap Find projector first, or type its IP.")
                return@button
            }
            tvStatus.text = "Connecting… look at the projector for a code."
            bg({ Tv.startPairing(ip); "Type the code shown on the projector below, then tap Confirm." }) { tvStatus.text = it }
        })
        tvCodeEdit = field(c, "Code on the projector (e.g. 4F9A2C)", "")
        row(c, button("Confirm code", GOOD) {
            val code = tvCodeEdit.text.toString()
            bg({ Tv.finishPairing(this, code); "✅ Paired! Try \"turn on the projector\"." }) {
                tvStatus.text = it
                refreshStatus()
            }
        })
        tvStatus = text(c, "", 13f, MUTED)

        c.addView(View(this), LinearLayout.LayoutParams(-1, dp(12)))
        text(c, "Phone ⇄ Tab link", 15f, TEXT, true)
        text(c, "Install VoiceDive on both, turn its accessibility on, and set the SAME link code on both. Then say \"on tab, open YouTube\" from the phone, or \"on phone, …\" from the tab.", 13f, MUTED)
        text(c, "This device is the…", 12f, MUTED)
        roleChips = chips(c, listOf("Phone", "Tab")) { i ->
            Prefs.setRole(this, if (i == 0) "phone" else "tab")
            selectChip(roleChips, i)
            toast("Saved. Reopen the app so the other device sees the change.")
            refreshStatus()
        }
        selectChip(roleChips, if (Prefs.role(this) == "tab") 1 else 0)
        linkCodeEdit = field(c, "Link code (any 6+ characters, same on both)", Prefs.linkCode(this), password = true)
        peerIpEdit = field(c, "Other device's IP (optional, if not found automatically)", Prefs.peerIp(this))
        row(c, button("Save link", KEYC) {
            val code = linkCodeEdit.text.toString().trim()
            if (code.length < 6) {
                toast("Use at least 6 characters for the link code.")
                return@button
            }
            Prefs.setLinkCode(this, code)
            Prefs.setPeerIp(this, peerIpEdit.text.toString())
            Link.start(this)
            toast("Link saved.")
            refreshStatus()
        }, button("Test link", GOOD) {
            linkStatus.text = "Testing…"
            bg({ Link.send(this, "__ping__") }) { linkStatus.text = it }
        })
        linkStatus = text(c, "", 13f, MUTED)

        c.addView(View(this), LinearLayout.LayoutParams(-1, dp(12)))
        text(c, "NFC tags & automation apps", 15f, TEXT, true)
        text(c, "Any NFC or automation app can start VoiceDive with a link:\nvoicedive://run?cmd=my%20setup\nvoicedive://run?cmd=turn%20on%20the%20projector\nProjector commands and \"my setup\" run straight away; anything else asks you first.", 13f, MUTED)
        row(c, button("Copy \"my setup\" link", KEYC) {
            getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newPlainText("VoiceDive", "voicedive://run?cmd=my%20setup"))
            toast("Copied: voicedive://run?cmd=my%20setup")
        })
    }

    private fun buildSetupCard() {
        val c = card(null)
        val header = text(c, "⚙  Setup & permissions  ▾", 17f, TEXT, true)
        setupBody = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        c.addView(setupBody)
        header.setOnClickListener {
            setupBody.visibility = if (setupBody.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        val b = setupBody

        text(b, "1. Gemini key (free) — used for anything that isn't an instant command.", 13f, MUTED)
        row(b, button("Get a free key", KEYC) {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://aistudio.google.com/apikey")))
        })
        keyEdit = field(b, "Paste your Gemini API key", Prefs.apiKey(this), password = true)
        text(b, "Model: gemini-3.8-flash (standard, smarter) or gemini-3.5-flash-lite (faster, weaker). If one is busy, VoiceDive tries the other.", 12f, MUTED)
        modelEdit = field(b, "Model", Prefs.model(this))
        speakToggle = button(if (Prefs.speak(this)) "🔊 Speak replies: on" else "🔇 Speak replies: off", KEYC) {
            val on = !Prefs.speak(this)
            Prefs.save(this, keyEdit.text.toString(), modelEdit.text.toString(), on)
            speakToggle.text = if (on) "🔊 Speak replies: on" else "🔇 Speak replies: off"
        }
        row(b, speakToggle)
        lateinit var shotToggle: TextView
        shotToggle = button(if (Prefs.screenshots(this)) "📷 Screenshots to Gemini: on" else "📷 Screenshots to Gemini: off", KEYC) {
            val on = !Prefs.screenshots(this)
            Prefs.setScreenshots(this, on)
            shotToggle.text = if (on) "📷 Screenshots to Gemini: on" else "📷 Screenshots to Gemini: off"
        }
        row(b, shotToggle)
        text(b, "Turn screenshots off on phones that switch VoiceDive off (ColorOS 17). It then reads the screen's text and buttons instead of a picture.", 12f, MUTED)
        val testText = TextView(this)
        row(b, button("Save and test key", GOOD) {
            Prefs.save(this, keyEdit.text.toString(), modelEdit.text.toString(), Prefs.speak(this))
            testText.text = "Testing…"
            val key = Prefs.apiKey(this)
            val model = Prefs.model(this)
            bg({
                val models = Gemini(key, model).listModels()
                if (model in models) "✅ Key works and \"$model\" is available."
                else "⚠️ Key works, but \"$model\" wasn't found. Try one of:\n" +
                    models.filter { "flash" in it && "image" !in it && "tts" !in it }.take(8).joinToString("\n")
            }) {
                testText.text = it
                refreshStatus()
            }
        })
        testText.setTextColor(MUTED)
        b.addView(testText)

        text(b, "2. Microphone", 13f, MUTED)
        row(b, button("Allow microphone", KEYC) { requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1) })

        text(b, "3. Screen control (Accessibility). If it's greyed out: try once, close the pop-up, then App info → ⋮ → Allow restricted settings.", 13f, MUTED)
        row(b, button("Accessibility", KEYC) { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
            button("App info", KEYC) {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            })

        text(b, "4. Keep it running (Oppo closes background apps). Also App info → Battery → allow background activity.", 13f, MUTED)
        row(b, button("Don't restrict battery", KEYC) {
            val pm = getSystemService(PowerManager::class.java)
            if (pm.isIgnoringBatteryOptimizations(packageName)) {
                toast("Already allowed.")
            } else {
                try {
                    startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
                } catch (e: Exception) {
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                }
            }
        })
        val needsSetup = Prefs.apiKey(this).isBlank() ||
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        b.visibility = if (needsSetup) View.VISIBLE else View.GONE
    }

    private fun buildFriendsCard() {
        val c = card("Liquid mic & tiny friends")
        text(c, "The mic flows up to the status bar and a friend pops out. The bear appears by itself when you plug in the charger. The others are previews for now.", 13f, MUTED)
        fun preview(label: String, f: Friend, title: String, body: String) = button(label, KEYC) {
            val svc = AgentService.instance
            if (svc == null) toast("Turn on VoiceDive in Accessibility first.")
            else if (!svc.showFriend(f, title, body)) toast("Show the floating mic and switch the liquid mic on first (needs Android 13 or newer).")
        }
        row(c, preview("Bear", Friend.BEAR, "Charging", "64%, full in 40 min"),
            preview("Bunny", Friend.BUNNY, "New message", "This is only a preview"))
        row(c, preview("Kitten", Friend.KITTEN, "Getting late", "Time to put the tab down"),
            preview("Frog", Friend.FROG, "Now playing", "Lo-fi evening mix"))
        lateinit var b: TextView
        fun label() = if (Prefs.liquid(this)) "Use the plain mic" else "Use the liquid mic"
        b = button(label(), ACCENT2) {
            val on = !Prefs.liquid(this)
            val svc = AgentService.instance
            if (svc != null) svc.setLiquid(on) else Prefs.setLiquid(this, on)
            b.text = label()
        }
        row(c, b)
    }

    private fun buildOnOffCard() {
        val c = card("Floating mic & on/off")
        text(c, "Hide the floating mic (or hold it for a second). Turning VoiceDive off stops screen control until you switch it on again in Accessibility. No need to uninstall.", 13f, MUTED)
        lateinit var bubbleBtn: TextView
        bubbleBtn = button(if (Prefs.bubbleShown(this)) "Hide floating mic" else "Show floating mic", KEYC) {
            val show = !Prefs.bubbleShown(this)
            val svc = AgentService.instance
            if (svc != null) svc.setBubbleShown(show) else Prefs.setBubbleShown(this, show)
            bubbleBtn.text = if (show) "Hide floating mic" else "Show floating mic"
        }
        row(c, bubbleBtn, button("Turn VoiceDive off", BAD) {
            val svc = AgentService.instance
            if (svc == null) {
                toast("VoiceDive's screen control is already off.")
            } else {
                svc.disableSelf()
                toast("VoiceDive is off. Switch it on again in Accessibility when you want it.")
                window.decorView.postDelayed({ refreshStatus() }, 800)
            }
        })
    }

    private fun buildLogCard() {
        val c = card("Activity log")
        logText = TextView(this).apply {
            textSize = 11f
            setTextColor(MUTED)
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            visibility = View.GONE
        }
        row(c, button("Show / hide", KEYC) {
            logText.text = "Screen control history:\n" + Prefs.serviceEvents(this).ifBlank { "(never started)" } +
                "\n\nRecent activity (newest last):\n" + RunLog.text().lines().takeLast(120).joinToString("\n").ifBlank { "(nothing yet)" }
            logText.visibility = if (logText.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }, button("Copy", KEYC) {
            getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newPlainText("VoiceDive log",
                    "Screen control history:\n" + Prefs.serviceEvents(this) + "\n\n" + Prefs.problems(this) +
                        "\n\nRecent activity:\n" + RunLog.text()))
            toast("Log copied")
        })
        c.addView(logText)
    }

    // ---------------------------------------------------------------- actions

    private fun projector(cmd: String) = run(cmd, Router.Target.PROJECTOR)

    private fun run(cmd: String, t: Router.Target) {
        resultText.text = "“$cmd”"
        val stopWords = setOf("stop", "stop listening", "that's all", "thats all", "thank you", "thanks", "bye", "goodbye")
        if (cmd.lowercase().trim() in stopWords) {
            convo = false
            resultText.text = "Okay. Tap the mic when you need me."
            return
        }
        Router.handle(this, cmd, t, beforeLocal = { convo = false; moveTaskToBack(true) }) { msg ->
            resultText.text = msg
            refreshStatus()
            if (convo) {
                if (Prefs.speak(this)) tts?.speak(msg, android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, "vd")
                val delay = 700L + (if (Prefs.speak(this)) 65L * msg.length else 0L)
                window.decorView.postDelayed({ if (convo && !listening) listen(convoTarget) }, delay)
            }
        }
    }

    private fun listen(t: Router.Target) {
        convoTarget = t
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            toast("No speech engine found. Type the command instead.")
            return
        }
        val r = recognizer ?: SpeechRecognizer.createSpeechRecognizer(this).also { recognizer = it }
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
            override fun onPartialResults(partialResults: Bundle?) {
                partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    ?.let { if (it.isNotBlank()) resultText.text = "“$it”" }
            }
            override fun onResults(results: Bundle?) {
                setListening(false)
                val said = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                if (said.isNullOrBlank()) {
                    resultText.text = "Didn't catch that. Tap the mic again."
                } else {
                    misses = 0
                    run(said, t)
                }
            }
            override fun onError(error: Int) {
                setListening(false)
                if (convo && (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT)) {
                    misses++
                    if (misses < 2) {
                        window.decorView.postDelayed({ if (convo && !listening) listen(t) }, 300)
                        return
                    }
                }
                convo = false
                resultText.text = "Tap the mic to talk."
            }
        })
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        setListening(true)
        resultText.text = "Listening…"
        r.startListening(i)
    }

    private fun stopListening() {
        recognizer?.stopListening()
        setListening(false)
    }

    private fun setListening(on: Boolean) {
        listening = on
        (micBtn.background as? GradientDrawable)?.setColor(if (on) BAD else ACCENT)
    }
}
