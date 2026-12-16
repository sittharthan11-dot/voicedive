package com.voicedive.app

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject

/**
 * Projector commands. Common ones are understood locally (instant); anything else
 * is turned into remote-control steps by Gemini (text only: it can't see the projector).
 */
object TvCommands {

    /** Spoken name -> link the projector opens. market://launch?id= opens any installed app by package. */
    private val APPS = linkedMapOf(
        "youtube music" to "market://launch?id=com.google.android.youtube.tvmusic",
        "youtube" to "https://www.youtube.com",
        "netflix" to "https://www.netflix.com/title",
        "jio hotstar" to "market://launch?id=in.startv.hotstar",
        "jiohotstar" to "market://launch?id=in.startv.hotstar",
        "hotstar" to "market://launch?id=in.startv.hotstar",
        "prime video" to "https://app.primevideo.com",
        "amazon prime" to "https://app.primevideo.com",
        "prime" to "https://app.primevideo.com",
        "spotify" to "spotify://",
        "play store" to "market://launch?id=com.android.vending",
        "settings" to "market://launch?id=com.android.tv.settings"
    )

    private val KEYS = linkedMapOf(
        "play pause" to Tv.PLAY_PAUSE, "pause" to Tv.PLAY_PAUSE, "play" to Tv.PLAY_PAUSE,
        "resume" to Tv.PLAY_PAUSE, "stop" to Tv.PLAY_PAUSE,
        "volume up" to Tv.VOL_UP, "louder" to Tv.VOL_UP, "increase volume" to Tv.VOL_UP, "turn it up" to Tv.VOL_UP,
        "volume down" to Tv.VOL_DOWN, "quieter" to Tv.VOL_DOWN, "lower volume" to Tv.VOL_DOWN,
        "decrease volume" to Tv.VOL_DOWN, "turn it down" to Tv.VOL_DOWN,
        "mute" to Tv.MUTE, "unmute" to Tv.MUTE,
        "go back" to Tv.BACK, "back" to Tv.BACK, "go home" to Tv.HOME, "home" to Tv.HOME,
        "next" to Tv.NEXT, "skip" to Tv.NEXT, "previous" to Tv.PREVIOUS,
        "up" to Tv.UP, "down" to Tv.DOWN, "left" to Tv.LEFT, "right" to Tv.RIGHT,
        "ok" to Tv.OK, "okay" to Tv.OK, "select" to Tv.OK, "enter" to Tv.OK, "press ok" to Tv.OK, "click" to Tv.OK
    )

    private const val DEVICE = "(?:projector|projectors|protector|projecter|projektor|tv|television|big screen)"
    private val POWER_ON = Regex(
        "^(?:(?:turn|switch|power) on (?:the |my )?$DEVICE|(?:turn|switch|power) (?:the |my )?$DEVICE on|$DEVICE on|(?:start|wake up|wake) (?:the |my )?$DEVICE)$"
    )
    private val POWER_OFF = Regex(
        "^(?:(?:turn|switch|power|shut) (?:off|down) (?:the |my )?$DEVICE|(?:turn|switch|power|shut) (?:the |my )?$DEVICE (?:off|down)|$DEVICE off)$"
    )

    fun mentionsProjector(s: String) = Regex("\\b$DEVICE\\b").containsMatchIn(s)

    private fun strip(s: String): String = s
        .replace(Regex("\\b(?:on|in|to) (?:the |my )?$DEVICE\\b"), " ")
        .replace(Regex("\\b(?:the |my )?$DEVICE\\b"), " ")
        .replace(Regex("\\s+"), " ").trim().trim(',')

    private fun youtubeSearch(ctx: Context, q: String): String {
        Tv.launch(ctx, "https://www.youtube.com/results?search_query=" + Uri.encode(q))
        return "Searching YouTube for \"$q\" on the projector."
    }

    private fun openApp(ctx: Context, name: String): String? {
        val n = name.trim().removePrefix("the ").removeSuffix(" app").trim()
        val link = APPS[n] ?: APPS.entries.firstOrNull { n.contains(it.key) }?.value ?: return null
        Tv.launch(ctx, link)
        return "Opening ${APPS.keys.firstOrNull { APPS[it] == link && n.contains(it) } ?: n} on the projector."
    }

    /** Runs a projector command. Blocks; call off the main thread. */
    fun run(ctx: Context, text: String): String {
        val full = Shortcuts.normalize(text)
        if (POWER_ON.matches(full)) return Tv.powerOn(ctx)
        if (POWER_OFF.matches(full)) return Tv.powerOff(ctx)
        val s = strip(full)
        if (s.isEmpty() || s == "turn on" || s == "switch on" || s == "on") return Tv.powerOn(ctx)
        if (s == "turn off" || s == "switch off" || s == "off") return Tv.powerOff(ctx)

        // Buttons, optionally repeated: "volume up 5", "down 3 times"
        Regex("^(.+?)(?: by)? (\\d{1,2})(?: times)?$").find(s)?.let { m ->
            KEYS[m.groupValues[1]]?.let { code ->
                Tv.key(ctx, code, m.groupValues[2].toInt())
                return "Done."
            }
        }
        KEYS[s]?.let {
            Tv.key(ctx, it)
            return "Done."
        }

        // YouTube search
        Regex("^(?:play|search|search for|find|watch|show me|put on) (.+?) (?:on|in) youtube$").find(s)?.let {
            return youtubeSearch(ctx, it.groupValues[1])
        }
        Regex("^(?:open )?youtube (?:and )?(?:play|search|search for|find|watch|show me)? ?(.+)$").find(s)?.let {
            if (it.groupValues[1].isNotBlank()) return youtubeSearch(ctx, it.groupValues[1])
        }

        // Open an app
        Regex("^(?:open|launch|start|put on|go to|switch to|play|watch) (.+)$").find(s)?.let {
            openApp(ctx, it.groupValues[1])?.let { msg -> return msg }
        }
        APPS[s]?.let {
            Tv.launch(ctx, it)
            return "Opening $s on the projector."
        }

        // Install: opens the Play Store search on the projector; you press Install.
        Regex("^(?:install|download|get) (.+)$").find(s)?.let {
            val app = it.groupValues[1].removeSuffix(" app")
            Tv.launch(ctx, "market://search?q=" + Uri.encode(app) + "&c=apps")
            return "Opened the Play Store on the projector for \"$app\". Press Install with the remote (or say \"ok\" on the projector)."
        }

        // Typing
        Regex("^type (.+)$").find(s)?.let {
            Tv.text(ctx, it.groupValues[1])
            return "Typed \"${it.groupValues[1]}\"."
        }

        // "play arijit singh songs" with no app named: YouTube is the default
        Regex("^(?:play|watch|put on) (.+)$").find(s)?.let {
            return youtubeSearch(ctx, it.groupValues[1])
        }

        return askGemini(ctx, text)
    }

    private const val TV_SYSTEM = """You control a Google TV projector for its owner using a remote. You cannot see its screen.
Turn the owner's request into a few steps. Reply with ONLY JSON:
{"say": "short reply for the owner", "actions": [ ... ]}
Actions:
 {"do":"power","on":true|false}
 {"do":"app","name":"netflix|youtube|jio hotstar|prime video|spotify|youtube music|play store|settings"}
 {"do":"package","id":"android package name"}  (open any installed app by package)
 {"do":"youtube","query":"..."}  (search YouTube on the projector)
 {"do":"link","url":"..."}
 {"do":"key","key":"ok|back|home|up|down|left|right|play_pause|volume_up|volume_down|mute|next|previous","times":1}
 {"do":"text","text":"..."}  (types into the focused field)
 {"do":"install","app":"app name"}  (opens the Play Store search; the owner presses Install)
Prefer app, youtube and link over pressing keys. If the request is unclear, return no actions and ask in "say"."""

    private val KEY_NAMES = mapOf(
        "ok" to Tv.OK, "back" to Tv.BACK, "home" to Tv.HOME, "up" to Tv.UP, "down" to Tv.DOWN,
        "left" to Tv.LEFT, "right" to Tv.RIGHT, "play_pause" to Tv.PLAY_PAUSE, "volume_up" to Tv.VOL_UP,
        "volume_down" to Tv.VOL_DOWN, "mute" to Tv.MUTE, "next" to Tv.NEXT, "previous" to Tv.PREVIOUS
    )

    private fun askGemini(ctx: Context, request: String): String {
        val key = Prefs.apiKey(ctx)
        if (key.isBlank()) return "I don't know that projector command yet. Add a Gemini key so I can figure it out."
        val reply = Gemini(key, Prefs.model(ctx)).generate(TV_SYSTEM, "Request: $request", null)
        RunLog.add("Gemini (projector): ${reply.take(400)}")
        val j = JSONObject(reply.substring(reply.indexOf('{'), reply.lastIndexOf('}') + 1))
        val actions = j.optJSONArray("actions") ?: JSONArray()
        for (i in 0 until minOf(actions.length(), 8)) {
            val a = actions.optJSONObject(i) ?: continue
            when (a.optString("do")) {
                "power" -> if (a.optBoolean("on", true)) Tv.powerOn(ctx) else Tv.powerOff(ctx)
                "app" -> openApp(ctx, a.optString("name"))
                "package" -> Tv.launch(ctx, "market://launch?id=" + a.optString("id"))
                "youtube" -> youtubeSearch(ctx, a.optString("query"))
                "link" -> Tv.launch(ctx, a.optString("url"))
                "key" -> KEY_NAMES[a.optString("key")]?.let { Tv.key(ctx, it, a.optInt("times", 1)) }
                "text" -> Tv.text(ctx, a.optString("text"))
                "install" -> Tv.launch(ctx, "market://search?q=" + Uri.encode(a.optString("app")) + "&c=apps")
            }
            Thread.sleep(600)
        }
        return j.optString("say").ifBlank { "Done." }
    }
}
