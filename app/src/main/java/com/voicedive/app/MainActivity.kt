package com.voicedive.app

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/** Setup screen: key, permissions, and a box to type a task. */
class MainActivity : Activity() {

    private lateinit var keyEdit: EditText
    private lateinit var modelEdit: EditText
    private lateinit var speakBox: CheckBox
    private lateinit var statusText: TextView
    private lateinit var testText: TextView
    private lateinit var taskEdit: EditText
    private lateinit var col: LinearLayout
    private lateinit var logText: TextView

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun heading(t: String) = TextView(this).apply {
        text = t
        textSize = 18f
        setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(20), 0, dp(6))
    }.also { col.addView(it) }

    private fun note(t: String) = TextView(this).apply {
        text = t
        textSize = 14f
        setPadding(0, dp(2), 0, dp(6))
    }.also { col.addView(it) }

    private fun button(t: String, onClick: () -> Unit) = Button(this).apply {
        text = t
        isAllCaps = false
        setOnClickListener { onClick() }
    }.also { col.addView(it) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.migrate(this)
        col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(40))
        }
        setContentView(ScrollView(this).apply { addView(col) })

        TextView(this).apply {
            text = "VoiceDive"
            textSize = 28f
            setTypeface(typeface, Typeface.BOLD)
        }.also { col.addView(it) }
        note("Talk to your tab and it does things for you. Do the setup below once.")
        statusText = note("")

        heading("1. Gemini key (free)")
        button("Get a free key (opens Google AI Studio)") {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://aistudio.google.com/apikey")))
        }
        keyEdit = EditText(this).apply {
            hint = "Paste your Gemini API key here"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(Prefs.apiKey(this@MainActivity))
        }.also { col.addView(it) }
        note("Model: gemini-3.5-flash-lite is fastest. Use gemini-3.8-flash for harder tasks (slower). If the test says the model isn't found, use one it lists.")
        modelEdit = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            setText(Prefs.model(this@MainActivity))
        }.also { col.addView(it) }
        speakBox = CheckBox(this).apply {
            text = "Speak replies out loud"
            isChecked = Prefs.speak(this@MainActivity)
        }.also { col.addView(it) }
        button("Save and test key") { saveAndTest() }
        testText = note("")

        heading("2. Microphone")
        button("Allow microphone") {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
        }

        heading("3. Let VoiceDive see and tap the screen")
        note("Tap the button, then: Downloaded apps (or Installed services) → VoiceDive → turn On.\n\nIf VoiceDive is greyed out or says \"Restricted setting\": tap the second button, then the ⋮ menu at the top right → \"Allow restricted settings\", then try again.")
        button("Open Accessibility settings") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        button("Open VoiceDive app info") { openAppInfo() }

        heading("4. Keep it running (Oppo)")
        note("Oppo closes background apps. Tap below and choose Allow. Also in App info → Battery: allow background activity and auto-launch.")
        button("Don't restrict battery") { askBattery() }

        heading("Try it")
        note("Tap the 🎤 at the bottom of any screen and say what you want.\n\nInstant (no AI needed): \"open WhatsApp\", \"what's the weather\", \"play lo-fi music on YouTube\", \"search best biryani near me\", \"set an alarm for 6:30 am\", \"set a timer for 10 minutes\", \"open Wi-Fi settings\", \"navigate to Chennai airport\".\n\nAnything else goes to Gemini, e.g. \"open YouTube, search lo-fi music and play the first video\".\n\nTo stop: tap ■ Stop or press Volume Down.\n\nOr type a task here:")
        taskEdit = EditText(this).apply {
            hint = "e.g. open Chrome and search today's weather"
            inputType = InputType.TYPE_CLASS_TEXT
        }.also { col.addView(it) }
        button("Run task") { runTyped() }

        heading("Last run log")
        note("If something goes wrong, open this and copy it to share.")
        logText = TextView(this).apply {
            textSize = 12f
            setTextIsSelectable(true)
            typeface = Typeface.MONOSPACE
            visibility = View.GONE
        }
        button("Show / hide log") {
            logText.text = Prefs.lastLog(this).ifBlank { "(no runs yet)" }
            logText.visibility = if (logText.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        button("Copy log") {
            val cm = getSystemService(ClipboardManager::class.java)
            cm.setPrimaryClip(ClipData.newPlainText("VoiceDive log", Prefs.lastLog(this)))
            Toast.makeText(this, "Log copied", Toast.LENGTH_SHORT).show()
        }
        col.addView(logText)
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        val on = AgentService.instance != null
        val mic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val key = Prefs.apiKey(this).isNotBlank()
        statusText.text = buildString {
            append(if (key) "✅ Key saved\n" else "⬜ Key not saved yet\n")
            append(if (mic) "✅ Microphone allowed\n" else "⬜ Microphone not allowed yet\n")
            append(if (on) "✅ VoiceDive is on (look for the 🎤 bubble)" else "⬜ VoiceDive is off in Accessibility")
        }
    }

    private fun save() {
        Prefs.save(this, keyEdit.text.toString(), modelEdit.text.toString(), speakBox.isChecked)
        refresh()
    }

    private fun saveAndTest() {
        save()
        val key = Prefs.apiKey(this)
        val model = Prefs.model(this)
        if (key.isBlank()) {
            testText.text = "Paste your key first."
            return
        }
        testText.text = "Testing…"
        Thread {
            val msg = try {
                val models = Gemini(key, model).listModels()
                if (model in models) {
                    "✅ Key works and model \"$model\" is available."
                } else {
                    val flash = models.filter { "flash" in it && "image" !in it && "tts" !in it }.take(8)
                    "⚠️ Key works, but \"$model\" wasn't found. Type one of these in the model box and save again:\n" +
                        flash.joinToString("\n")
                }
            } catch (e: Exception) {
                "❌ ${e.message}"
            }
            runOnUiThread { testText.text = msg }
        }.start()
    }

    private fun openAppInfo() {
        startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
        )
    }

    private fun askBattery() {
        val pm = getSystemService(PowerManager::class.java)
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            Toast.makeText(this, "Already allowed. Also check App info → Battery.", Toast.LENGTH_LONG).show()
            openAppInfo()
            return
        }
        try {
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
            )
        } catch (e: Exception) {
            openAppInfo()
        }
    }

    private fun runTyped() {
        save()
        val task = taskEdit.text.toString().trim()
        if (task.isEmpty()) return
        val svc = AgentService.instance
        if (svc == null) {
            Toast.makeText(this, "Turn VoiceDive on in Accessibility first (step 3).", Toast.LENGTH_LONG).show()
            return
        }
        moveTaskToBack(true)
        Handler(Looper.getMainLooper()).postDelayed({ svc.runTask(task) }, 700)
    }
}
