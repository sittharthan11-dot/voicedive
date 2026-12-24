package com.voicedive.app

import android.content.Context

object Prefs {
    const val DEFAULT_MODEL = "gemini-3.8-flash"
    const val FAST_MODEL = "gemini-3.5-flash-lite"

    private fun sp(c: Context) = c.getSharedPreferences("voicedive", Context.MODE_PRIVATE)

    /** v1 saved the slower model as default; move those users to the fast one once. */
    fun migrate(c: Context) {
        val p = sp(c)
        // 0.6: the standard model is Flash again (Flash-Lite was too weak and often "busy").
        if (!p.getBoolean("migrated_v6", false)) {
            val e = p.edit().putBoolean("migrated_v6", true)
            val m = p.getString("model", null)
            if (m == null || m == FAST_MODEL) e.putString("model", DEFAULT_MODEL)
            e.apply()
        }
    }

    fun apiKey(c: Context): String = sp(c).getString("api_key", "") ?: ""

    fun model(c: Context): String =
        (sp(c).getString("model", DEFAULT_MODEL) ?: DEFAULT_MODEL).ifBlank { DEFAULT_MODEL }

    fun speak(c: Context): Boolean = sp(c).getBoolean("speak", true)

    fun save(c: Context, key: String, model: String, speak: Boolean) {
        sp(c).edit()
            .putString("api_key", key.trim())
            .putString("model", model.trim())
            .putBoolean("speak", speak)
            .apply()
    }

    fun lastLog(c: Context): String = sp(c).getString("last_log", "") ?: ""

    fun saveLog(c: Context, log: String) {
        sp(c).edit().putString("last_log", log).apply()
    }

    // ---- projector
    fun tvHost(c: Context): String = sp(c).getString("tv_host", "") ?: ""
    fun tvPin(c: Context): String = sp(c).getString("tv_pin", "") ?: ""
    fun setTv(c: Context, host: String, pin: String) {
        sp(c).edit().putString("tv_host", host).putString("tv_pin", pin).apply()
    }
    fun setTvHostOnly(c: Context, host: String) {
        // A new address for the same projector keeps the pairing; a different projector fails the pin check.
        sp(c).edit().putString("tv_host", host).apply()
    }

    // ---- phone <-> tab link
    fun role(c: Context): String = sp(c).getString("role", null)
        ?: if (c.resources.configuration.smallestScreenWidthDp >= 600) "tab" else "phone"
    fun otherRole(c: Context): String = if (role(c) == "tab") "phone" else "tab"
    fun setRole(c: Context, role: String) = sp(c).edit().putString("role", role).apply()
    fun linkCode(c: Context): String = sp(c).getString("link_code", "") ?: ""
    fun setLinkCode(c: Context, code: String) = sp(c).edit().putString("link_code", code.trim()).apply()
    fun peerIp(c: Context): String = sp(c).getString("peer_ip", "") ?: ""
    fun setPeerIp(c: Context, ip: String) = sp(c).edit().putString("peer_ip", ip.trim()).apply()

    // ---- problems to show in the app
    fun saveStartupError(c: Context, msg: String) = sp(c).edit().putString("startup_error", msg).apply()
    fun problems(c: Context): String = listOfNotNull(
        sp(c).getString("last_crash", null)?.let { "CRASH:\n$it" },
        sp(c).getString("startup_error", null)?.let { "STARTUP:\n$it" }
    ).joinToString("\n\n")
    fun clearProblems(c: Context) = sp(c).edit().remove("last_crash").remove("startup_error").apply()

    // ---- floating mic
    fun bubbleShown(c: Context): Boolean = sp(c).getBoolean("bubble", true)
    fun setBubbleShown(c: Context, show: Boolean) = sp(c).edit().putBoolean("bubble", show).apply()

    // ---- accessibility start/stop history (to see if the system switches it off)
    fun addServiceEvent(c: Context, e: String) {
        val t = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        val old = sp(c).getString("svc_events", "") ?: ""
        val lines = (old.lines().filter { it.isNotBlank() } + "$t  $e").takeLast(12)
        sp(c).edit().putString("svc_events", lines.joinToString("\n")).commit()
    }
    fun serviceEvents(c: Context): String = sp(c).getString("svc_events", "") ?: ""

    // ---- screenshots to Gemini (ColorOS 17 stops sideloaded apps that capture the screen)
    fun screenshots(c: Context): Boolean = sp(c).getBoolean("screenshots", true)
    fun setScreenshots(c: Context, on: Boolean) = sp(c).edit().putBoolean("screenshots", on).commit()

    // ---- hands-free conversation
    fun handsFree(c: Context): Boolean = sp(c).getBoolean("hands_free", true)
    fun setHandsFree(c: Context, on: Boolean) = sp(c).edit().putBoolean("hands_free", on).apply()

    // ---- liquid mic (Android 13+)
    fun liquid(c: Context): Boolean = sp(c).getBoolean("liquid", true)
    fun setLiquid(c: Context, on: Boolean) = sp(c).edit().putBoolean("liquid", on).apply()
}
