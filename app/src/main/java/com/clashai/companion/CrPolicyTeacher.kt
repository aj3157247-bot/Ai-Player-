package com.aiplayer.companion

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * OpenRouter/Groq proposes bounded policy-weight candidates.
 * Suggestions are NEVER activated directly: CrNightLearner must beat the current champion
 * in paired self-play before persisting them.
 */
object CrPolicyTeacher {
    private val keys = arrayOf(
        "reserveSingle", "reserveDouble", "reservePunish", "needSingle", "needPunish", "needThreat",
        "counterWeight", "counterGain", "holdWeight", "tankExtra", "punishAt", "backBonus",
        "bridgeBonus", "supportBonus", "spellBias", "defenseBonus", "dblAggro", "leadCaution", "catchUp"
    )
    private val lo = floatArrayOf(2f,1f,2f,0f,0f,0f,0f,0f,0f,0f,2f,-2f,-2f,-1.5f,-1.5f,-1.5f,-1f,0f,0f)
    private val hi = floatArrayOf(9f,8f,9f,2.5f,2.5f,1.5f,3f,4f,3f,3f,6f,2f,2f,2.5f,1.5f,2.5f,2f,2f,2f)

    fun propose(context: Context, champion: BrainTune, stats: String): BrainTune? {
        val provider = CrKnowledge.provider(context)
        val key = CrKnowledge.key(context)
        if (key.isBlank()) return null
        val model = CrKnowledge.model(context)
        val endpoint = if (provider == "openrouter")
            "https://openrouter.ai/api/v1/chat/completions"
        else "https://api.groq.com/openai/v1/chat/completions"
        val current = JSONObject()
        champion.toArray().forEachIndexed { i, v -> current.put(keys[i], v.toDouble()) }
        val system = "You are a cautious Clash Royale policy optimization assistant. Return only one JSON object with exactly the 19 numeric policy keys. Suggest small changes, not a complete redesign. Do not claim a guaranteed win."
        val user = "Current validated policy weights:\n$current\nSelf-play report:\n${stats.take(1800)}\n" +
            "Suggest a candidate policy for testing. Change at most 6 values and each changed value by at most 10% of its allowed range. Keep all values within these bounds. " +
            "Bounds: " + keys.indices.joinToString(",") { "${keys[it]}=${lo[it]}..${hi[it]}" } +
            ". Return JSON only."
        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 12000
            readTimeout = 30000
            doOutput = true
            setRequestProperty("Authorization", "Bearer $key")
            setRequestProperty("Content-Type", "application/json")
            if (provider == "openrouter") {
                setRequestProperty("HTTP-Referer", "https://localhost/clashai")
                setRequestProperty("X-Title", "ClashAI Companion Policy Teacher")
            }
        }
        return try {
            val body = JSONObject()
                .put("model", model)
                .put("temperature", 0.15)
                .put("max_tokens", 900)
                .put("messages", org.json.JSONArray()
                    .put(JSONObject().put("role", "system").put("content", system))
                    .put(JSONObject().put("role", "user").put("content", user)))
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val response = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.use { String(it.readBytes(), Charsets.UTF_8) } ?: return null
            if (code !in 200..299) {
                AdviceLog.error("آموزش سیاست OpenRouter ناموفق بود: HTTP $code")
                return null
            }
            val content = JSONObject(response).getJSONArray("choices").getJSONObject(0)
                .getJSONObject("message").getString("content")
            val start = content.indexOf('{')
            val end = content.lastIndexOf('}')
            if (start < 0 || end <= start) return null
            val obj = JSONObject(content.substring(start, end + 1))
            val before = champion.toArray()
            val after = before.copyOf()
            var changed = 0
            for (i in keys.indices) {
                if (!obj.has(keys[i])) continue
                val proposed = obj.getDouble(keys[i]).toFloat()
                if (!proposed.isFinite()) continue
                val bounded = proposed.coerceIn(lo[i], hi[i])
                val maxStep = (hi[i] - lo[i]) * 0.10f
                val value = bounded.coerceIn(before[i] - maxStep, before[i] + maxStep)
                if (kotlin.math.abs(value - before[i]) > 0.0001f) {
                    after[i] = value
                    changed++
                }
            }
            if (changed == 0) null else BrainTune.fromArray(after)
        } catch (e: Throwable) {
            AdviceLog.error("آموزش سیاست هوش ابری: " + (e.message ?: e.javaClass.simpleName).take(100))
            null
        } finally {
            conn.disconnect()
        }
    }
}
