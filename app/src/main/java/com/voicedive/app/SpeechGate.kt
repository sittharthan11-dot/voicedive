package com.voicedive.app

/**
 * Tells speech from silence, one 50 ms loudness value (RMS) at a time. It learns the room's
 * background level, so a fan or the projector doesn't count as talking.
 */
class SpeechGate {
    companion object {
        const val FRAME_MS = 50
        private const val WINDOW = 80
    }

    private val recent = ArrayDeque<Float>()
    private var peak = 0f
    private var run = 0

    /** Total time with a voice in it. Grows only while the owner is talking. */
    var voicedMs = 0
        private set

    /** Time since the last voice. */
    var silenceMs = 0
        private set

    fun feed(rms: Float) {
        recent.addLast(rms)
        if (recent.size > WINDOW) recent.removeFirst()
        val floor = recent.sorted()[recent.size / 10]
        var line = maxOf(120f, floor * 2.4f)
        // Quiet word endings still count once we know how loud this voice is.
        if (peak > 400f) line = minOf(line, maxOf(120f, peak * 0.35f, floor * 1.6f))
        if (rms > line) {
            run++
            // One loud frame is a click or a tap; two in a row is a voice.
            if (run == 2) voicedMs += FRAME_MS
            if (run >= 2) {
                voicedMs += FRAME_MS
                silenceMs = 0
                peak = maxOf(peak * 0.995f, rms)
                return
            }
        } else run = 0
        silenceMs += FRAME_MS
    }
}
