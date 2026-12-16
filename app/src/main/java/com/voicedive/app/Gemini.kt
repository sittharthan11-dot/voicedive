package com.voicedive.app

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

class RateLimitException(val waitSeconds: Int) : Exception("Gemini free limit reached")

/** Minimal Gemini REST client (no extra libraries). */
class Gemini(private val apiKey: String, private val model: String) {
    private val base = "https://generativelanguage.googleapis.com/v1beta"

    fun generate(system: String, text: String, jpegBase64: String?): String {
        val parts = JSONArray().put(JSONObject().put("text", text))
        if (jpegBase64 != null) {
            parts.put(
                JSONObject().put(
                    "inline_data",
                    JSONObject().put("mime_type", "image/jpeg").put("data", jpegBase64)
                )
            )
        }
        val body = JSONObject()
            .put("system_instruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            .put(
                "generationConfig",
                JSONObject().put("responseMimeType", "application/json").put("temperature", 0.2)
            )

        val res = request("POST", "$base/models/$model:generateContent", body.toString())
        val cands = res.optJSONArray("candidates")
            ?: throw Exception("No answer from Gemini: ${res.toString().take(200)}")
        val p = cands.getJSONObject(0).optJSONObject("content")?.optJSONArray("parts")
            ?: throw Exception("Empty answer from Gemini")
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
            c.connectTimeout = 15000
            c.readTimeout = 60000
            c.setRequestProperty("x-goog-api-key", apiKey)
            c.setRequestProperty("Content-Type", "application/json")
            if (body != null) {
                c.doOutput = true
                c.outputStream.use { it.write(body.toByteArray()) }
            }
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val txt = stream?.bufferedReader()?.use { it.readText() } ?: ""
            if (code == 429) throw RateLimitException(retrySeconds(txt))
            if (code !in 200..299) throw Exception("Gemini error $code: ${errorMessage(txt)}")
            return JSONObject(txt)
        } finally {
            c.disconnect()
        }
    }

    private fun errorMessage(txt: String): String =
        try {
            JSONObject(txt).getJSONObject("error").optString("message", txt).take(200)
        } catch (e: Exception) {
            txt.take(200)
        }

    private fun retrySeconds(txt: String): Int {
        val m = Regex("\"retryDelay\"\\s*:\\s*\"(\\d+)").find(txt)
        return m?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(2, 60) ?: 15
    }
}
