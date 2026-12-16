package com.voicedive.app

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executors

/**
 * Decides where a spoken command goes: the projector, the other device (phone/tab),
 * a scene like "my setup", or this device's screen agent.
 */
object Router {
    enum class Target { AUTO, LOCAL, PROJECTOR, PEER }

    private val exec = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    private val SCENE = Regex(
        "^(?:(?:connect|start|open|run|set up|setup|begin) )?(?:my |the )?(?:setup|room|movie (?:time|night|mode))$"
    )

    private fun peerRegex(word: String) = Regex(
        "^(?:on|in|to) (?:the |my )?(?:$word)[,:]? (.+)$" +
            "|^(.+?) (?:on|in) (?:the |my )?(?:$word)$" +
            "|^(?:tell|ask) (?:the |my )?(?:$word) (?:to )?(.+)$" +
            "|^(?:$word)[,:] ?(.+)$"
    )

    private fun firstGroup(m: MatchResult) = m.groupValues.drop(1).firstOrNull { it.isNotEmpty() } ?: ""

    private fun peerWords(role: String) =
        if (role == "tab") "tab|tablet|pad|oppo pad|tabs" else "phone|mobile|cell|cell phone"

    /** True if this sounds like a fresh command for the projector, the other device, a scene or a shortcut. */
    fun isNewCommand(ctx: Context, text: String): Boolean {
        val s = Shortcuts.normalize(text)
        return SCENE.matches(s) || TvCommands.mentionsProjector(s) ||
            peerRegex(peerWords(Prefs.otherRole(ctx))).containsMatchIn(s) ||
            Shortcuts.match(ctx, text) != null ||
            Regex("^(?:no[, ]+)?(?:open|launch|play|go to|search|turn|switch|start|show me|watch) ").containsMatchIn(s)
    }

    /** True if this command only touches the projector, a scene or an instant shortcut (safe for links/NFC). */
    fun isSafeForLinks(ctx: Context, text: String): Boolean {
        val s = Shortcuts.normalize(text)
        return SCENE.matches(s) || TvCommands.mentionsProjector(s) || Shortcuts.match(ctx, text) != null
    }

    /** Runs in the background and reports the result on the main thread. */
    fun handle(
        ctx: Context,
        text: String,
        target: Target = Target.AUTO,
        beforeLocal: (() -> Unit)? = null,
        done: (String) -> Unit
    ) {
        val app = ctx.applicationContext
        exec.execute {
            val msg = try {
                handleNow(app, text, target, fromPeer = false, beforeLocal = beforeLocal)
            } catch (e: Exception) {
                RunLog.add("ERROR: ${e.message}")
                "Problem: ${e.message}"
            }
            if (!msg.startsWith("Problem")) RunLog.add("→ $msg")
            main.post { done(msg) }
        }
    }

    /** Blocking version (already on a background thread). */
    fun handleNow(
        ctx: Context,
        text: String,
        target: Target,
        fromPeer: Boolean,
        beforeLocal: (() -> Unit)? = null
    ): String {
        val s = Shortcuts.normalize(text)
        RunLog.add("Command (${target.name.lowercase()}): $text")

        if (target == Target.AUTO && SCENE.matches(s)) return Scenes.setup(ctx)

        if (!fromPeer && (target == Target.AUTO || target == Target.PEER)) {
            val m = peerRegex(peerWords(Prefs.otherRole(ctx))).find(s)
            if (m != null) return Link.send(ctx, firstGroup(m))
            if (target == Target.PEER) return Link.send(ctx, text)
        }
        // "on my phone, ..." said on the phone itself: just do it here.
        val selfMatch = peerRegex(peerWords(Prefs.role(ctx))).find(s)
        val local = selfMatch?.let { firstGroup(it) } ?: text

        if (target == Target.PROJECTOR || (target == Target.AUTO && TvCommands.mentionsProjector(s))) {
            return TvCommands.run(ctx, text)
        }

        val svc = AgentService.instance
        if (svc == null) {
            // Remote mode (e.g. ColorOS 17 phones): no screen control, but instant actions still work.
            val hit = Shortcuts.match(ctx, local)
            if (hit != null) {
                return if (hit.action()) hit.say
                else "Couldn't do that from here. Open VoiceDive on this ${Prefs.role(ctx)} and try again."
            }
            return "This ${Prefs.role(ctx)} is a remote: I can open apps, search, set alarms, and control the " +
                "projector and your ${Prefs.otherRole(ctx)}, but not tap this screen."
        }
        if (beforeLocal != null) {
            main.post { beforeLocal() }
            Thread.sleep(700)
        }
        svc.runTask(local)
        return "Working on it on this ${Prefs.role(ctx)}…"
    }
}

/** Multi-device routines. */
object Scenes {
    /** "Connect my setup": projector on, then ask what to play. */
    fun setup(ctx: Context): String {
        val power = try {
            Tv.powerOn(ctx)
        } catch (e: Exception) {
            return "Couldn't reach the projector: ${e.message}"
        }
        RunLog.add("Scene: setup -> $power")
        Thread.sleep(1500)
        val i = Intent(ctx, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra(MainActivity.EXTRA_ASK_PLAY, true)
        ctx.startActivity(i)
        return "$power What should I put on?"
    }
}
