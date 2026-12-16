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

        // Plain web search
        Regex("^(?:search for|search|google|look up) (.+?)(?: on (?:google|chrome|the web|the internet|internet))?$").find(s)?.let {
            val q = it.groupValues[1]
            return Hit("Searching \"$q\"") { Apps.webSearch(ctx, q, null) }
        }

        // Alarm
        Regex("^(?:set|create|make) (?:an |a )?alarm (?:for|at) (\\d{1,2})(?:[:. ](\\d{2}))? ?(a\\.? ?m\\.?|p\\.? ?m\\.?)?$").find(s)?.let {
            var h = it.groupValues[1].toInt()
            val m = it.groupValues[2].toIntOrNull() ?: 0
            val ap = it.groupValues[3]
            if (ap.startsWith("p") && h < 12) h += 12
            if (ap.startsWith("a") && h == 12) h = 0
            if (h > 23 || m > 59) return null
            val i = Intent(AlarmClock.ACTION_SET_ALARM)
                .putExtra(AlarmClock.EXTRA_HOUR, h)
                .putExtra(AlarmClock.EXTRA_MINUTES, m)
                .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            return Hit("Alarm set for %02d:%02d".format(h, m)) { Apps.start(ctx, i) }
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
            val i = Intent(AlarmClock.ACTION_SET_TIMER)
                .putExtra(AlarmClock.EXTRA_LENGTH, secs)
                .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            return Hit("Timer set for $n $unit") { Apps.start(ctx, i) }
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

    private fun youtube(ctx: Context, q: String) = Hit("Searching YouTube for \"$q\"") {
        Apps.view(ctx, "https://www.youtube.com/results?search_query=" + android.net.Uri.encode(q), Apps.YOUTUBE)
    }
}
