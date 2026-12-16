package com.voicedive.app

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** A rolling log kept on disk across tasks and restarts (last ~300 lines), for review and sharing. */
object RunLog {
    private val lines = ArrayDeque<String>()
    private val fmt = SimpleDateFormat("dd MMM HH:mm:ss", Locale.US)
    private var file: File? = null

    @Synchronized
    fun init(ctx: Context) {
        if (file != null) return
        val f = File(ctx.filesDir, "runlog.txt")
        file = f
        try {
            if (f.exists()) f.readLines().takeLast(300).forEach { lines.addLast(it) }
        } catch (e: Exception) {
        }
    }

    /** Marks the start of a new task (nothing is deleted). */
    fun newTask() = add("──────── new task ────────")

    @Synchronized
    fun add(s: String) {
        val line = "${fmt.format(Date())}  ${s.replace('\n', ' ')}"
        lines.addLast(line)
        while (lines.size > 300) lines.removeFirst()
        try {
            val f = file ?: return
            f.appendText(line + "\n")
            if (f.length() > 150_000) f.writeText(lines.joinToString("\n") + "\n")
        } catch (e: Exception) {
        }
    }

    @Synchronized
    fun text(): String = lines.joinToString("\n")

    @Synchronized
    fun clearAll() {
        lines.clear()
        try {
            file?.writeText("")
        } catch (e: Exception) {
        }
    }
}
