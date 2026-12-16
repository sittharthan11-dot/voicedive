package com.voicedive.app

import android.content.Context

object Prefs {
    const val DEFAULT_MODEL = "gemini-3.8-flash"

    private fun sp(c: Context) = c.getSharedPreferences("voicedive", Context.MODE_PRIVATE)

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
}
