package com.voicedive.app

import android.content.Context
import android.content.Intent
import android.provider.AlarmClock
import android.provider.Settings

/**
 * Everyday requests handled instantly by Android itself, with no AI call.
 * Anything that doesn't match exactly falls through to the AI agent.
 */
object Shortcuts {
    class Hit(val say: String, val action: () -> Boolean)

    fun normalize(goal: String): String = goal.lowercase()
        .replace('’', '\'')
        .trim().trimEnd('.', '!', '?', ',')
        .replace(Regex("^(hey|ok|okay)[ ,]+"), "")
        .replace(Regex("^((please|can you|could you|would you) +)+"), "")
        .replace(Regex(" +(please|for me)$"), "")
        .replace(Regex("\\s+"), " ")
        .trim()

    fun match(ctx: Context, goal: String): Hit? {
        val s = normalize(goal)

        // YouTube
        Regex("^(?:open youtube and )?(?:play|search for|search|find|watch|show me) (.+?) (?:on|in) youtube$").find(s)?.let {
            return youtube(ctx, it.groupValues[1])
        }
        Regex("^(?:open|launch|go to) youtube and (?:play|search for|search|find|watch|show me) (.+)$").find(s)?.let {
            return youtube(ctx, it.groupValues[1])
        }

        // Browser + search ("open chrome and check today's weather")
        Regex("^(?:open|launch|go to) (chrome|google chrome|google|the browser|browser) and (?:search for|search|check|look up|find|google|show me) (.+)$").find(s)?.let {
            val pkg = if (it.groupValues[1].contains("chrome")) Apps.CHROME else null
            val q = it.groupValues[2]
            return Hit("Searching \"$q\"") { Apps.webSearch(ctx, q, pkg) }
        }

        // Weather
        if (Regex("^(?:what(?:'s| is) |check |show (?:me )?|how(?:'s| is) )?(?:the |today's |tomorrow's )?weather(?: like)?(?: today| now| tomorrow| this week)?(?: (?:in|at|for) .+)?$").matches(s)) {
            return Hit("Checking the weather") { Apps.webSearch(ctx, s, null) }
        }

        // YouTube search said other ways: "search youtube for X", "search in youtube for X", "youtube search X"
        Regex("^(?:search|look) (?:in |on )?youtube (?:for )?(.+)$|^youtube search (?:for )?(.+)$|^(?:search|find|look up) (.+?) (?:in|on) youtube$").find(s)?.let { m ->
            val q = m.groupValues.drop(1).firstOrNull { it.isNotEmpty() } ?: return null
            return youtube(ctx, q)
        }

        // Plain web search (not "search here…" / "in this app…": those need the screen, so Gemini handles them)
        if (Regex("\\b(here|this|in the app|in this|youtube)\\b").containsMatchIn(s)) return null
        Regex("^(?:search for|search|google|look up) (.+?)(?: on (?:google|chrome|the web|the internet|internet))?$").find(s)?.let {
            val q = it.groupValues[1]
            return Hit("Searching \"$q\"") { Apps.webSearch(ctx, q, null) }
        }

        // Alarm ("wake me up at 6", "set an alarm for six thirty tomorrow morning")
        parseAlarm(s)?.let { (h, m) ->
            return Hit("Alarm set for %02d:%02d".format(h, m)) { setAlarm(ctx, h, m, null) }
        }

        // Timer
        Regex("^(?:set|start) (?:a )?timer (?:for )?(\\d+) (second|seconds|sec|secs|minute|minutes|min|mins|hour|hours)$").find(s)?.let {
            val n = it.groupValues[1].toInt()
            val unit = it.groupValues[2]
            val secs = when {
                unit.startsWith("h") -> n * 3600
                unit.startsWith("m") -> n * 60
                else -> n
            }
            return Hit("Timer set for $n $unit") { setTimer(ctx, secs) }
        }

        // Settings pages
        Regex("^open (?:the )?(wi-?fi|bluetooth|display|sound|battery|location|accessibility|apps?)? ?settings$").find(s)?.let {
            val action = when (it.groupValues[1].replace("-", "")) {
                "wifi" -> Settings.ACTION_WIFI_SETTINGS
                "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
                "display" -> Settings.ACTION_DISPLAY_SETTINGS
                "sound" -> Settings.ACTION_SOUND_SETTINGS
                "battery" -> Intent.ACTION_POWER_USAGE_SUMMARY
                "location" -> Settings.ACTION_LOCATION_SOURCE_SETTINGS
                "accessibility" -> Settings.ACTION_ACCESSIBILITY_SETTINGS
                "app", "apps" -> Settings.ACTION_APPLICATION_SETTINGS
                else -> Settings.ACTION_SETTINGS
            }
            return Hit("Opening settings") { Apps.start(ctx, Intent(action)) }
        }

        // Directions
        Regex("^(?:navigate to|directions to|get directions to|take me to|show me the way to) (.+)$").find(s)?.let {
            val place = it.groupValues[1]
            return Hit("Directions to $place") {
                Apps.view(ctx, "https://www.google.com/maps/dir/?api=1&destination=" + android.net.Uri.encode(place), null)
            }
        }

        // Open an app ("open whatsapp"), but not multi-part requests
        Regex("^(?:open|launch|start) (.+)$").find(s)?.let {
            val name = it.groupValues[1]
            if (name.contains(" and ") || name.contains(" then ")) return null
            val app = Apps.find(ctx, name) ?: return null
            return Hit("Opening ${app.first}") { Apps.launch(ctx, app.second) }
        }
        return null
    }

    private val NUMBER_WORDS = linkedMapOf(
        "forty-five" to "45", "forty five" to "45", "fifteen" to "15", "twenty" to "20", "thirty" to "30",
        "eleven" to "11", "twelve" to "12", "one" to "1", "two" to "2", "three" to "3", "four" to "4",
        "five" to "5", "six" to "6", "seven" to "7", "eight" to "8", "nine" to "9", "ten" to "10"
    )

    private val ALARM = Regex(
        "^(?:(?:set|create|make|add|put)(?: (?:an|a|the|my))? alarm|wake me(?: up)?|alarm)(?: (?:for|at|to|by))? " +
            "(\\d{1,2})(?:[:. ](\\d{2}))?(?: ?(a\\.? ?m\\.?|p\\.? ?m\\.?|o'?clock))?" +
            "(?: (?:in the )?(morning|evening|afternoon|night|tonight))?(?: (?:tomorrow|today))?" +
            "(?: (?:in the )?(morning|evening|afternoon|night))?$"
    )

    /** Returns (hour 0-23, minute) or null. */
    fun parseAlarm(s: String): Pair<Int, Int>? {
        var t = s
        for ((w, d) in NUMBER_WORDS) t = t.replace(Regex("\\b$w\\b"), d)
        val m = ALARM.find(t) ?: return null
        var h = m.groupValues[1].toInt()
        val min = m.groupValues[2].toIntOrNull() ?: 0
        val ap = m.groupValues[3]
        val part = m.groupValues[4].ifEmpty { m.groupValues[5] }
        val pm = ap.startsWith("p") || part in setOf("evening", "afternoon", "night", "tonight")
        val am = ap.startsWith("a") || part == "morning"
        if (pm && h < 12) h += 12
        if (am && h == 12) h = 0
        if (h > 23 || min > 59) return null
        return Pair(h, min)
    }

    fun setAlarm(ctx: Context, hour: Int, minute: Int, label: String?): Boolean {
        val i = Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, hour)
            .putExtra(AlarmClock.EXTRA_MINUTES, minute)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        if (!label.isNullOrBlank()) i.putExtra(AlarmClock.EXTRA_MESSAGE, label)
        return Apps.start(ctx, i)
    }

    fun setTimer(ctx: Context, seconds: Int): Boolean {
        val i = Intent(AlarmClock.ACTION_SET_TIMER)
            .putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        return Apps.start(ctx, i)
    }

    private fun youtube(ctx: Context, q: String) = Hit("Searching YouTube for \"$q\"") {
        Apps.view(ctx, "https://www.youtube.com/results?search_query=" + android.net.Uri.encode(q), Apps.YOUTUBE)
    }
}
