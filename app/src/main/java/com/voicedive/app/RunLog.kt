package com.voicedive.app

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Keeps the last run's steps so the owner can read or copy them from the app. */
object RunLog {
    private val lines = ArrayDeque<String>()
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    @Synchronized
    fun clear() = lines.clear()

    @Synchronized
    fun add(s: String) {
        lines.addLast("${fmt.format(Date())}  $s")
        while (lines.size > 300) lines.removeFirst()
    }

    @Synchronized
    fun text(): String = lines.joinToString("\n")
}
