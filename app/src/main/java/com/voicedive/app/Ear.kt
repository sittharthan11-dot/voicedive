package com.voicedive.app

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Base64
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Listens to the owner. VoiceDive records by itself and Gemini writes down what was said and
 * judges whether the sentence is finished, so a pause to think doesn't cut the owner off.
 * Android's own speech engine is only the backup (no key, no internet, free limit reached).
 *
 * Use from the main thread; callbacks arrive on the main thread.
 */
class Ear(private val ctx: Context, private val cb: Callbacks) {
    interface Callbacks {
        fun onLevel(level: Float) {}
        /** Text so far, while still listening. */
        fun onPartial(text: String)
        fun onText(text: String)
        fun onQuiet()
        fun onProblem(message: String)
    }

    private class Heard(val text: String, val complete: Boolean, val voicedMs: Int, val error: Exception? = null)

    companion object {
        private const val RATE = 16000
        private const val FRAME = RATE * SpeechGate.FRAME_MS / 1000

        /** Start writing it down after this pause... */
        private const val ASK_AFTER = 800
        /** ...accept a finished sentence after this one... */
        private const val DONE_AFTER = 1400
        /** ...and an unfinished sentence only after this one. */
        private const val GIVE_UP_AFTER = 5000
        private const val NOBODY_TALKS = 8000
        private const val LONGEST = 60_000

        /** Use Android's engine until then (after a Gemini limit or a blocked microphone). */
        @Volatile private var backupUntil = 0L

        /** How the last command was heard, for the run log. */
        @Volatile var lastInfo = ""

        private val DANGLING = Regex(
            "\\b(and|or|but|then|to|the|a|an|of|in|on|at|for|from|with|by|my|this|that|is|called|named|about|into|than|um|uh)$",
            RegexOption.IGNORE_CASE
        )

        private const val SYSTEM = """You write down spoken commands for a voice assistant that controls the speaker's Android tablet, phone and projector.
The speaker is from India and speaks Indian English, sometimes mixed with Tamil, Hindi or another Indian language. Write the command in English; keep names, song and film titles, app names and any text to be typed or sent as spoken.
Reply with ONLY JSON: {"text": "...", "complete": true or false}
- Write what was said, not an answer to it. Never add words that weren't said.
- Leave out "um" and repeated words. If the speaker corrects themselves, keep only the corrected version.
- When a word is unclear, choose what makes sense as a command, using the app names below when one sounds alike.
- "complete" is false if the speaker stopped in the middle: the sentence trails off, ends in a word like "and", "to", "the", "with", or lacks what it needs ("send a message to", "set an alarm for", "search for"). Otherwise it is true. Short commands such as "back", "stop", "yes" or "scroll down" are complete.
- If there is no clear speech near the microphone, only noise, music or a distant TV, use an empty text."""
    }

    private val main = Handler(Looper.getMainLooper())
    private val audio = ctx.getSystemService(AudioManager::class.java)
    private var focus: AudioFocusRequest? = null

    /** Changes with every start and cancel, so late callbacks of an old session are ignored. */
    @Volatile private var session = 0
    @Volatile private var finishNow = false
    private var recognizer: SpeechRecognizer? = null
    private var spokenSoFar = ""

    /** [question]: what VoiceDive just asked, if this is likely the answer. */
    fun start(question: String? = null) {
        cancel()
        val id = session
        finishNow = false
        val key = Prefs.apiKey(ctx)
        takeFocus()
        if (key.isBlank() || SystemClock.elapsedRealtime() < backupUntil) startBackup(id)
        else thread(name = "ear") {
            try {
                record(id, key, question)
            } catch (e: Exception) {
                RunLog.add("Microphone problem: ${e.message}")
                post(id) { startBackup(id) }
            }
        }
    }

    /** The owner tapped the mic again: use what was said until now. */
    fun finish() {
        finishNow = true
        recognizer?.stopListening()
    }

    fun cancel() {
        session++
        recognizer?.cancel()
        dropFocus()
    }

    fun destroy() {
        cancel()
        recognizer?.destroy()
        recognizer = null
    }

    private fun post(id: Int, f: () -> Unit) = main.post { if (id == session) f() }

    private fun end(id: Int, f: () -> Unit) = post(id) {
        session++
        dropFocus()
        f()
    }

    /** Music and videos pause while the owner talks, so they aren't mistaken for speech. */
    private fun takeFocus() {
        val r = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setOnAudioFocusChangeListener { }
            .build()
        focus = r
        audio.requestAudioFocus(r)
    }

    private fun dropFocus() {
        focus?.let { audio.abandonAudioFocusRequest(it) }
        focus = null
    }

    // ------------------------------------------------------------ own recording + Gemini

    @SuppressLint("MissingPermission") // checked by the callers
    private fun record(id: Int, key: String, question: String?) {
        val size = maxOf(AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT), FRAME * 2 * 20)
        val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, size)
        val gate = SpeechGate()
        val pcm = ByteArrayOutputStream()
        val answer = AtomicReference<Heard?>(null)
        val hints = hints(question)
        var asking = false
        var askedAt = -1
        var best: Heard? = null
        var ms = 0
        var loudest = 0
        var asks = 0

        fun ask() {
            asking = true
            asks++
            askedAt = gate.voicedMs
            val wav = wav(pcm.toByteArray())
            val voiced = gate.voicedMs
            thread(name = "ear-write") {
                answer.set(try {
                    val r = Gemini(key, Prefs.FAST_MODEL).generate(SYSTEM, hints, wav, "audio/wav")
                    val j = JSONObject(r.substring(r.indexOf('{'), r.lastIndexOf('}') + 1))
                    Heard(j.optString("text").trim(), j.optBoolean("complete", true), voiced)
                } catch (e: Exception) {
                    Heard("", false, voiced, e)
                })
            }
        }

        try {
            if (rec.state != AudioRecord.STATE_INITIALIZED) throw IllegalStateException("can't open the microphone")
            rec.startRecording()
            val frame = ShortArray(FRAME)
            while (id == session) {
                val n = rec.read(frame, 0, FRAME)
                if (n < 0) throw IllegalStateException("microphone error $n")
                if (n == 0) continue
                val bytes = ByteBuffer.allocate(n * 2).order(ByteOrder.LITTLE_ENDIAN)
                var sum = 0.0
                for (i in 0 until n) {
                    bytes.putShort(frame[i])
                    loudest = maxOf(loudest, abs(frame[i].toInt()))
                    sum += frame[i].toDouble() * frame[i]
                }
                pcm.write(bytes.array(), 0, n * 2)
                ms += n * 1000 / RATE
                val rms = sqrt(sum / n).toFloat()
                gate.feed(rms)
                post(id) { cb.onLevel(if (gate.silenceMs == 0) (rms / 2500f).coerceIn(0.1f, 1f) else 0f) }

                // Android gives pure silence when it doesn't let us use the microphone from here.
                if (ms >= 1200 && loudest == 0) {
                    backupUntil = SystemClock.elapsedRealtime() + 10 * 60_000
                    throw IllegalStateException("Android muted it, using the built-in speech engine")
                }

                answer.getAndSet(null)?.let { h ->
                    asking = false
                    if (h.error != null) return failed(id, h.error)
                    best = h
                    if (h.text.isNotEmpty()) post(id) { cb.onPartial(h.text) }
                }

                // A short noise after the sentence doesn't count as talking on.
                val upToDate = best?.let { gate.voicedMs - it.voicedMs < 200 } ?: false
                val b = best
                if (upToDate && b != null) {
                    if (b.text.isEmpty()) {
                        if (gate.silenceMs >= GIVE_UP_AFTER || finishNow) {
                            end(id) { cb.onQuiet() }
                            return
                        }
                    } else if (finishNow || gate.silenceMs >= (if (b.complete) DONE_AFTER else GIVE_UP_AFTER)) {
                        return heard(id, b, ms, asks)
                    }
                }
                if (gate.voicedMs == 0) {
                    if (ms >= NOBODY_TALKS || finishNow) {
                        end(id) { cb.onQuiet() }
                        return
                    }
                } else if (!asking && !upToDate && asks < 12 && gate.voicedMs - askedAt >= 200 && gate.silenceMs >= ASK_AFTER) {
                    ask()
                }
                if (ms >= LONGEST) finishNow = true
                if (finishNow && !upToDate) {
                    // Stop recording and write down all of it.
                    rec.stop()
                    while (asking && id == session && answer.get() == null) Thread.sleep(30)
                    if (id != session) return
                    val done = answer.getAndSet(null)
                    val h = if (done != null && done.error == null && gate.voicedMs - done.voicedMs < 200) done else {
                        ask()
                        while (id == session && answer.get() == null) Thread.sleep(30)
                        answer.get() ?: return
                    }
                    if (h.error != null) return failed(id, h.error)
                    if (h.text.isEmpty()) end(id) { cb.onQuiet() } else heard(id, h, ms, asks)
                    return
                }
            }
        } finally {
            rec.release()
        }
    }

    private fun heard(id: Int, h: Heard, ms: Int, asks: Int) {
        lastInfo = "Heard by Gemini in ${ms / 100 / 10.0}s (${asks}x written down, ${if (h.complete) "complete" else "seemed unfinished"})"
        end(id) { cb.onText(h.text) }
    }

    private fun failed(id: Int, e: Exception) {
        RunLog.add("Listening with Gemini failed: ${e.message}")
        backupUntil = SystemClock.elapsedRealtime() + if (e is RateLimitException) 60_000 else 20_000
        end(id) {
            cb.onProblem(
                if (e is RateLimitException) "Gemini's free limit is reached for a moment. Please say it again."
                else "Couldn't reach Gemini. Please say it again."
            )
        }
    }

    private fun hints(question: String?): String = buildString {
        append("Apps on this device: ")
        append(try {
            Apps.labels(ctx).take(150).joinToString(", ")
        } catch (e: Exception) {
            "YouTube, Chrome, WhatsApp"
        })
        if (!question.isNullOrBlank()) append("\nThe assistant just asked: \"").append(question).append("\" The speech may be the answer.")
        append("\nWrite down this speech:")
    }

    private fun wav(pcm: ByteArray): String {
        val h = ByteBuffer.allocate(44 + pcm.size).order(ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray()).putInt(36 + pcm.size).put("WAVEfmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(1).putInt(RATE).putInt(RATE * 2).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(pcm.size).put(pcm)
        return Base64.encodeToString(h.array(), Base64.NO_WRAP)
    }

    // ------------------------------------------------------------ backup: Android's speech engine

    private fun startBackup(id: Int, soFar: String = "") {
        if (!SpeechRecognizer.isRecognitionAvailable(ctx)) {
            end(id) { cb.onProblem("No speech engine found. Type the command in the VoiceDive app.") }
            return
        }
        spokenSoFar = soFar
        val r = recognizer ?: SpeechRecognizer.createSpeechRecognizer(ctx).also { recognizer = it }
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {
                if (id == session) cb.onLevel(((rmsdB + 2f) / 12f).coerceIn(0f, 1f))
            }
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
            private fun text(b: Bundle?) =
                (spokenSoFar + " " + (b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: "")).trim()

            override fun onPartialResults(partialResults: Bundle?) {
                val t = text(partialResults)
                if (id == session && t.isNotEmpty()) cb.onPartial(t)
            }

            override fun onResults(results: Bundle?) {
                if (id != session) return
                val t = text(results)
                if (!finishNow && t != spokenSoFar && DANGLING.containsMatchIn(t)) {
                    cb.onPartial(t)
                    main.post { if (id == session) startBackup(id, t) }
                    return
                }
                done(t)
            }

            override fun onError(error: Int) {
                if (id != session) return
                when {
                    spokenSoFar.isNotEmpty() -> done(spokenSoFar)
                    error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> end(id) { cb.onQuiet() }
                    else -> end(id) { cb.onProblem("Speech problem (code $error). Try again.") }
                }
            }

            private fun done(t: String) {
                lastInfo = "Heard by Android's speech engine (backup)"
                end(id) { if (t.isEmpty()) cb.onQuiet() else cb.onText(t) }
            }
        })
        r.startListening(
            Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-IN")
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2500L)
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 2500L)
        )
    }
}
