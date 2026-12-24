package com.voicedive.app

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

class RateLimitException(val waitSeconds: Int) : Exception("Gemini free limit reached")

class GeminiHttpException(val code: Int, message: String) : Exception(message)

/** Minimal Gemini REST client (no extra libraries). */
class Gemini(private val apiKey: String, private val model: String) {
    companion object {
        /** Set if the chosen model rejects our thinking setting, so we stop sending it. */
        @Volatile
        var thinkingUnsupported = false
    }

    private val base = "https://generativelanguage.googleapis.com/v1beta"

    fun isModel(name: String) = model == name

    @Volatile private var current: HttpURLConnection? = null
    @Volatile private var aborted = false

    /** Cancels a request in progress (used by Stop). */
    fun abort() {
        aborted = true
        try {
            current?.disconnect()
        } catch (e: Exception) {
        }
    }

    /** Lowest thinking level each model accepts: less thinking = faster answers. */
    private fun thinkingLevel(): String? = when {
        thinkingUnsupported -> null
        model.contains("3.8-flash") -> "low"
        model.startsWith("gemini-3") -> "minimal"
        else -> null
    }

    /** [data] is a picture or a recording in base64. */
    fun generate(system: String, text: String, data: String?, mime: String = "image/jpeg"): String {
        // Busy/overloaded (5xx): wait and retry a couple of times before giving up.
        var wait = 1500L
        for (attempt in 1..3) {
            if (aborted) throw Exception("stopped")
            try {
                return generateThinkingSafe(system, text, data, mime)
            } catch (e: GeminiHttpException) {
                if (e.code < 500) throw e
                if (attempt == 3) {
                    // Still busy: try the other model once before giving up.
                    val other = if (model == Prefs.DEFAULT_MODEL) Prefs.FAST_MODEL else Prefs.DEFAULT_MODEL
                    RunLog.add("Gemini $model busy, trying $other")
                    try {
                        return Gemini(apiKey, other).generateThinkingSafe(system, text, data, mime)
                    } catch (x: Exception) {
                        throw Exception("Gemini is busy right now (error ${e.code}). Try again in a minute.")
                    }
                }
                RunLog.add("Gemini busy (${e.code}), retrying in ${wait / 1000.0}s")
                Thread.sleep(wait)
                wait *= 2
            }
        }
        throw Exception("Gemini is busy right now. Try again in a minute.")
    }

    private fun generateThinkingSafe(system: String, text: String, data: String?, mime: String): String {
        return try {
            generateOnce(system, text, data, mime, thinkingLevel())
        } catch (e: GeminiHttpException) {
            if (e.code == 400 && !thinkingUnsupported && (e.message ?: "").contains("thinking", ignoreCase = true)) {
                thinkingUnsupported = true
                generateOnce(system, text, data, mime, null)
            } else throw e
        }
    }

    private fun generateOnce(system: String, text: String, data: String?, mime: String, level: String?): String {
        val parts = JSONArray().put(JSONObject().put("text", text))
        if (data != null) {
            parts.put(
                JSONObject().put(
                    "inline_data",
                    JSONObject().put("mime_type", mime).put("data", data)
                )
            )
        }
        val gen = JSONObject().put("responseMimeType", "application/json").put("temperature", 0.2)
        if (level != null) gen.put("thinkingConfig", JSONObject().put("thinkingLevel", level))
        val body = JSONObject()
            .put("system_instruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            .put("generationConfig", gen)

        val res = request("POST", "$base/models/$model:generateContent", body.toString())
        val cands = res.optJSONArray("candidates")
            ?: throw Exception("No answer from Gemini: ${res.toString().take(200)}")
        val p = cands.getJSONObject(0).optJSONObject("content")?.optJSONArray("parts")
            ?: throw Exception("Empty answer from Gemini (finish: ${cands.getJSONObject(0).optString("finishReason")})")
        val sb = StringBuilder()
        for (i in 0 until p.length()) {
            val o = p.getJSONObject(i)
            if (!o.optBoolean("thought") && o.has("text")) sb.append(o.getString("text"))
        }
        return sb.toString()
    }

    fun listModels(): List<String> {
        val res = request("GET", "$base/models?pageSize=200", null)
        val arr = res.optJSONArray("models") ?: return emptyList()
        return (0 until arr.length()).map { arr.getJSONObject(it).optString("name").removePrefix("models/") }
    }

    private fun request(method: String, url: String, body: String?): JSONObject {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            current = c
            c.connectTimeout = 10000
            // A step should never hang: slow answers are treated like "busy" and retried/fallen back.
            c.readTimeout = 20000
            c.setRequestProperty("x-goog-api-key", apiKey)
            c.setRequestProperty("Content-Type", "application/json")
            if (body != null) {
                c.doOutput = true
                c.outputStream.use { it.write(body.toByteArray()) }
            }
            val code = try {
                c.responseCode
            } catch (e: java.net.SocketTimeoutException) {
                if (aborted) throw Exception("stopped")
                throw GeminiHttpException(504, "Gemini took too long to answer")
            } catch (e: java.io.IOException) {
                if (aborted) throw Exception("stopped")
                throw e
            }
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val txt = try {
                stream?.bufferedReader()?.use { it.readText() } ?: ""
            } catch (e: java.net.SocketTimeoutException) {
                throw GeminiHttpException(504, "Gemini took too long to answer")
            }
            if (code == 429) throw RateLimitException(retrySeconds(txt))
            if (code !in 200..299) throw GeminiHttpException(code, "Gemini error $code: ${errorMessage(txt)}")
            return JSONObject(txt)
        } finally {
            c.disconnect()
        }
    }

    private fun errorMessage(txt: String): String =
        try {
            JSONObject(txt).getJSONObject("error").optString("message", txt).take(300)
        } catch (e: Exception) {
            txt.take(300)
        }

    private fun retrySeconds(txt: String): Int {
        val m = Regex("\"retryDelay\"\\s*:\\s*\"(\\d+)").find(txt)
        return m?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(2, 60) ?: 15
    }
}
