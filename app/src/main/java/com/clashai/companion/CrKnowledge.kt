package com.aiplayer.companion

import android.content.Context
import android.content.SharedPreferences
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** What is known about how to use one card: where to put it, what counters it, what it is good with. */
class CardKnow(
    val role: String,
    val attackPlace: String,
    val defensePlace: String,
    val counters: List<String>,
    val goodAgainst: List<String>,
    val bestWith: List<String>,
    val tip: String
)

/**
 * The AI teacher. A language model (Groq) reads reference text about each card (the wiki) and any guide the user adds
 * (a web page or a pasted video transcript) and writes down, as checked data, how the card is used: where to put it
 * when attacking and defending, what counters it, what it is good against and with. The brain uses this data at once
 * in its decisions (a small, limited bonus or penalty), so what is learned is really applied.
 */
object CrKnowledge {
    private const val PREFS = "cr_knowledge"
    private const val FILE = "card_knowledge.json"
    private const val WORK_PERIODIC = "cr_knowledge_periodic"
    private const val WORK_NOW = "cr_knowledge_now"
    const val DEFAULT_MODEL = "llama-3.3-70b-versatile"

    private val ROLES = setOf("tank", "win_condition", "support", "splash", "spell", "building", "swarm", "cycle")
    private val ATTACK = setOf("back", "behind_tower", "bridge", "center", "any")
    private val DEFENSE = setOf("center", "behind_tower", "near_tower", "any")

    private class RateLimitException : Exception()

    private val running = AtomicBoolean(false)
    private val cache = ConcurrentHashMap<String, CardKnow>()
    private val lock = Any()
    @Volatile private var loadedStamp = -1L
    @Volatile private var checkedAt = 0L
    @Volatile private var active = true

    private fun prefs(ctx: Context): SharedPreferences = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // ---- Settings ----

    /** "groq" (fast, free tier, a few open models) or "openrouter" (many models, including stronger ones, pay per use). */
    fun provider(ctx: Context): String = prefs(ctx).getString("provider", "groq") ?: "groq"
    fun setProvider(ctx: Context, v: String) = prefs(ctx).edit().putString("provider", if (v == "openrouter") "openrouter" else "groq").apply()
    private fun defaultModel(provider: String): String = if (provider == "openrouter") "meta-llama/llama-3.3-70b-instruct" else DEFAULT_MODEL

    fun key(ctx: Context): String {
        val pv = provider(ctx)
        val p = prefs(ctx)
        // The key saved before there were two providers belongs to Groq.
        return p.getString("key_$pv", null) ?: (if (pv == "groq") p.getString("key", "") else "") ?: ""
    }
    fun setKey(ctx: Context, v: String) = prefs(ctx).edit().putString("key_" + provider(ctx), v.trim()).apply()
    fun model(ctx: Context): String {
        val pv = provider(ctx)
        return prefs(ctx).getString("model_$pv", null) ?: defaultModel(pv)
    }
    fun setModel(ctx: Context, v: String) = prefs(ctx).edit().putString("model_" + provider(ctx), v.trim().ifEmpty { defaultModel(provider(ctx)) }).apply()
    fun enabled(ctx: Context): Boolean = prefs(ctx).getBoolean("enabled", false)
    fun useKnowledge(ctx: Context): Boolean = prefs(ctx).getBoolean("use", true)
    fun setUseKnowledge(ctx: Context, v: Boolean) {
        prefs(ctx).edit().putBoolean("use", v).apply()
        active = v
    }

    fun setEnabled(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean("enabled", on).apply()
        val wm = WorkManager.getInstance(ctx.applicationContext)
        if (on) {
            val c = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
            val data = Data.Builder().putLong("budget", 9L * 60_000L).build()
            val req = PeriodicWorkRequest.Builder(CrKnowledgeWorker::class.java, 6L, TimeUnit.HOURS)
                .setConstraints(c)
                .setInputData(data)
                .build()
            wm.enqueueUniquePeriodicWork(WORK_PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, req)
        } else {
            wm.cancelUniqueWork(WORK_PERIODIC)
        }
    }

    fun runNow(ctx: Context) {
        val c = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        val data = Data.Builder().putLong("budget", 8L * 60_000L).build()
        val req = OneTimeWorkRequest.Builder(CrKnowledgeWorker::class.java).setConstraints(c).setInputData(data).build()
        WorkManager.getInstance(ctx.applicationContext).enqueueUniqueWork(WORK_NOW, ExistingWorkPolicy.KEEP, req)
    }

    fun clear(ctx: Context) {
        synchronized(lock) {
            try {
                File(ctx.applicationContext.filesDir, FILE).delete()
            } catch (_: Throwable) {
            }
            cache.clear()
            loadedStamp = -1L
        }
        prefs(ctx).edit().remove("custom").apply()
    }

    // ---- Your own sources: a web page address or pasted text (for example a video transcript) ----

    fun addSource(ctx: Context, text: String) {
        val t = text.trim()
        if (t.isEmpty()) return
        val p = prefs(ctx)
        val arr = try { JSONArray(p.getString("custom", "[]")) } catch (_: Throwable) { JSONArray() }
        if (arr.length() >= 20) return
        arr.put(t.take(20000))
        p.edit().putString("custom", arr.toString()).apply()
    }

    private fun takeSource(p: SharedPreferences): String? {
        val arr = try { JSONArray(p.getString("custom", "[]")) } catch (_: Throwable) { JSONArray() }
        if (arr.length() == 0) return null
        val first = arr.getString(0)
        val rest = JSONArray()
        for (i in 1 until arr.length()) rest.put(arr.getString(i))
        p.edit().putString("custom", rest.toString()).apply()
        return first
    }

    // ---- What the brain reads ----

    /** Called by the brain: re-reads the file when it has changed (checked every 30 seconds). */
    fun refresh(ctx: Context) {
        val now = System.currentTimeMillis()
        if (loadedStamp != -1L && now - checkedAt < 30_000L) return
        checkedAt = now
        active = useKnowledge(ctx)
        val f = File(ctx.applicationContext.filesDir, FILE)
        val stamp = if (f.exists()) f.lastModified() else 0L
        if (stamp == loadedStamp) return
        loadedStamp = stamp
        cache.clear()
        if (!f.exists()) return
        try {
            val o = JSONObject(f.readText())
            val it = o.keys()
            while (it.hasNext()) {
                val name = it.next()
                val e = o.optJSONObject(name) ?: continue
                cache[name] = CardKnow(
                    e.optString("role", "support"), e.optString("attack_place", "any"), e.optString("defense_place", "any"),
                    list(e.optJSONArray("counters")), list(e.optJSONArray("good_against")), list(e.optJSONArray("best_with")),
                    e.optString("tip", "")
                )
            }
        } catch (_: Throwable) {
        }
    }

    fun get(card: String): CardKnow? = if (active) cache[card] else null

    private fun list(a: JSONArray?): List<String> {
        val out = ArrayList<String>()
        if (a != null) for (i in 0 until a.length()) out.add(a.optString(i, ""))
        return out
    }

    // ---- Status ----

    private fun setStatus(p: SharedPreferences, s: String) = p.edit().putString("status", s).apply()

    fun summary(ctx: Context): String {
        val p = prefs(ctx)
        var n = 0
        try {
            val f = File(ctx.applicationContext.filesDir, FILE)
            if (f.exists()) n = JSONObject(f.readText()).length()
        } catch (_: Throwable) {
        }
        val queued = try { JSONArray(p.getString("custom", "[]")).length() } catch (_: Throwable) { 0 }
        val sb = StringBuilder()
        sb.append("کارت‌های یادگرفته‌شده: ").append(n).append(" | منابع دلخواه در صف: ").append(queued)
        if (running.get()) sb.append("\n● در حال یادگرفتن...")
        val st = p.getString("status", "") ?: ""
        if (st.isNotEmpty()) sb.append("\n").append(st)
        return sb.toString()
    }

    // ---- The lesson itself ----

    private fun sleepStoppable(ms: Long, stopped: () -> Boolean) {
        var left = ms
        while (left > 0 && !stopped()) {
            Thread.sleep(Math.min(1000L, left))
            left -= 1000L
        }
    }

    private fun httpGet(url: String): String? {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15000
        conn.readTimeout = 30000
        conn.setRequestProperty("User-Agent", "ClashAI-Companion/1.0 (personal study bot; slow requests)")
        conn.setRequestProperty("Accept", "text/html,application/json")
        val code = conn.responseCode
        if (code !in 200..299) return null
        return conn.inputStream.use { String(it.readBytes(), Charsets.UTF_8) }
    }

    private fun stripHtml(html: String): String {
        var s = html.replace(Regex("(?is)<(script|style|noscript)[^>]*>.*?</\\1>"), " ")
        s = s.replace(Regex("(?s)<[^>]+>"), " ")
        s = s.replace("&nbsp;", " ").replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'").replace("&lt;", "<").replace("&gt;", ">")
        return s.replace(Regex("\\s+"), " ").trim()
    }

    private fun stripWiki(w: String): String {
        var s = w
        repeat(4) { s = s.replace(Regex("\\{\\{[^{}]*\\}\\}"), " ") }
        s = s.replace(Regex("\\[\\[(?:[^\\]|]*\\|)?([^\\]]*)\\]\\]"), "\$1")
        s = s.replace(Regex("(?s)<[^>]+>"), " ").replace("'''", "").replace("''", "")
        return s.replace(Regex("\\s+"), " ").trim()
    }

    private fun wikiTitle(card: String): String {
        when (card) {
            "pekka" -> return "P.E.K.K.A"
            "minipekka" -> return "Mini_P.E.K.K.A"
            "x_bow" -> return "X-Bow"
        }
        return card.split("_").joinToString("_") { it.replaceFirstChar { c -> c.uppercase() } }
    }

    /** The wiki text of one card (Liquipedia's open interface, one slow request at a time); null when not available. */
    private fun fetchWiki(card: String): String? {
        return try {
            val url = "https://liquipedia.net/clashroyale/api.php?action=parse&prop=wikitext&format=json&redirects=1&page=" +
                URLEncoder.encode(wikiTitle(card), "UTF-8")
            val raw = httpGet(url) ?: return null
            val w = JSONObject(raw).getJSONObject("parse").getJSONObject("wikitext").getString("*")
            stripWiki(w).take(6000)
        } catch (_: Throwable) {
            null
        }
    }

    private fun groq(provider: String, key: String, model: String, system: String, user: String): String {
        val endpoint = if (provider == "openrouter") "https://openrouter.ai/api/v1/chat/completions" else "https://api.groq.com/openai/v1/chat/completions"
        val conn = URL(endpoint).openConnection() as HttpURLConnection
        if (provider == "openrouter") {
            conn.setRequestProperty("X-Title", "ClashAI Companion")
            conn.setRequestProperty("HTTP-Referer", "https://localhost/clashai")
        }
        conn.requestMethod = "POST"
        conn.connectTimeout = 15000
        conn.readTimeout = 60000
        conn.doOutput = true
        conn.setRequestProperty("Authorization", "Bearer $key")
        conn.setRequestProperty("Content-Type", "application/json")
        val body = JSONObject()
            .put("model", model)
            .put("temperature", 0.2)
            .put("max_tokens", 1200)
            .put(
                "messages",
                JSONArray()
                    .put(JSONObject().put("role", "system").put("content", system))
                    .put(JSONObject().put("role", "user").put("content", user))
            )
        // Groq accepts the JSON mode; the models behind OpenRouter differ, so there the JSON is cut out of the reply.
        if (provider == "groq") body.put("response_format", JSONObject().put("type", "json_object"))
        conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        val text = (if (code in 200..299) conn.inputStream else conn.errorStream)?.use { String(it.readBytes(), Charsets.UTF_8) } ?: ""
        if (code == 429) throw RateLimitException()
        if (code == 401) throw IllegalStateException("کلید API نامعتبر است")
        if (code !in 200..299) throw IllegalStateException("خطای سرویس (کد $code)؛ نام مدل و اعتبار حساب را بررسی کن")
        return JSONObject(text).getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content")
    }

    private fun extractJson(s: String): JSONObject {
        val a = s.indexOf('{')
        val b = s.lastIndexOf('}')
        return JSONObject(if (a >= 0 && b > a) s.substring(a, b + 1) else s)
    }

    private fun norm(s: String): String = s.trim().lowercase().replace(' ', '_').replace('-', '_').replace(".", "")

    private fun cleanList(a: JSONArray?, valid: Set<String>, max: Int): JSONArray {
        val out = JSONArray()
        val seen = HashSet<String>()
        if (a != null) for (i in 0 until a.length()) {
            val n = norm(a.optString(i, ""))
            if (n in valid && seen.add(n) && out.length() < max) out.put(n)
        }
        return out
    }

    /** Only checked data gets in: known role and place words, real card names, a short tip. */
    private fun sanitize(o: JSONObject, valid: Set<String>, source: String): JSONObject {
        val role = norm(o.optString("role", "support")).let { if (it in ROLES) it else "support" }
        val att = norm(o.optString("attack_place", "any")).let { if (it in ATTACK) it else "any" }
        val def = norm(o.optString("defense_place", "any")).let { if (it in DEFENSE) it else "any" }
        return JSONObject()
            .put("role", role)
            .put("attack_place", att)
            .put("defense_place", def)
            .put("counters", cleanList(o.optJSONArray("counters"), valid, 6))
            .put("good_against", cleanList(o.optJSONArray("good_against"), valid, 6))
            .put("best_with", cleanList(o.optJSONArray("best_with"), valid, 5))
            .put("tip", o.optString("tip", "").trim().take(240))
            .put("src", source)
            .put("t", System.currentTimeMillis())
    }

    private fun store(ctx: Context, name: String, e: JSONObject) {
        synchronized(lock) {
            val f = File(ctx.applicationContext.filesDir, FILE)
            val all = try { if (f.exists()) JSONObject(f.readText()) else JSONObject() } catch (_: Throwable) { JSONObject() }
            all.put(name, e)
            val tmp = File(ctx.applicationContext.filesDir, "$FILE.tmp")
            tmp.writeText(all.toString())
            if (f.exists()) f.delete()
            tmp.renameTo(f)
        }
    }

    private fun cardNames(ctx: Context): List<String> {
        val raw = ctx.applicationContext.assets.open("crbot/sim_cards.json").use { String(it.readBytes(), Charsets.UTF_8) }
        val o = JSONObject(raw)
        val out = ArrayList<String>()
        val it = o.keys()
        while (it.hasNext()) out.add(it.next())
        out.sort()
        return out
    }

    private const val SYSTEM = "You are an expert Clash Royale analyst who configures a bot that plays the game. " +
        "Reply with ONE JSON object only, no other text. Be conservative: when unsure use \"any\" and empty lists."

    private const val SCHEMA = "Each card entry has the keys: " +
        "role (tank|win_condition|support|splash|spell|building|swarm|cycle); " +
        "attack_place, where to deploy it when attacking (back|behind_tower|bridge|center|any); " +
        "defense_place, where to deploy it when defending (center|behind_tower|near_tower|any); " +
        "counters, up to 6 valid card names that counter it; " +
        "good_against, up to 6 valid card names it counters well; " +
        "best_with, up to 5 valid card names that combine well with it; " +
        "tip, one short sentence in Persian on how to use it (max 200 characters)."

    fun runSession(ctx: Context, budgetMs: Long, stopped: () -> Boolean) {
        if (!running.compareAndSet(false, true)) return
        val app = ctx.applicationContext
        val p = prefs(app)
        try {
            val key = key(app)
            if (key.isBlank()) {
                setStatus(p, "کلید API وارد نشده است")
                return
            }
            val model = model(app)
            val provider = provider(app)
            val names = cardNames(app)
            val valid = names.toSet()
            val end = System.currentTimeMillis() + budgetMs
            val validList = names.joinToString(",")
            var learned = 0

            // 1) The user's own sources first (a page address or pasted text).
            while (!stopped() && System.currentTimeMillis() < end - 30_000L) {
                val item = takeSource(p) ?: break
                val text: String
                if (item.startsWith("http://") || item.startsWith("https://")) {
                    if (item.contains("youtube.com") || item.contains("youtu.be")) {
                        setStatus(p, "زیرنویس یوتیوب خودکار گرفته نمی‌شود؛ متن زیرنویس را کپی و به‌جای آدرس بچسبان")
                        continue
                    }
                    val html = try { httpGet(item) } catch (_: Throwable) { null }
                    if (html == null) {
                        setStatus(p, "باز کردن آدرس ناموفق بود: " + item.take(60))
                        continue
                    }
                    text = stripHtml(html).take(9000)
                } else {
                    text = item.take(9000)
                }
                val user = "The text below is a Clash Royale guide or a video transcript. Extract knowledge for every card it " +
                    "talks about (at most 8 cards). Reply as {\"cards\":[{\"card\":\"<valid name>\", ...}]}. " + SCHEMA +
                    "\nValid card names: " + validList + "\nTEXT:\n" + text
                val resp = extractJson(groq(provider, key, model, SYSTEM, user))
                val arr = resp.optJSONArray("cards")
                if (arr != null) for (i in 0 until arr.length()) {
                    val e = arr.optJSONObject(i) ?: continue
                    val n = norm(e.optString("card", ""))
                    if (n in valid) {
                        store(app, n, sanitize(e, valid, "custom"))
                        learned++
                    }
                }
                sleepStoppable(4000L, stopped)
            }

            // 2) Every card, the oldest lesson first: the wiki text (if any) is given to the model.
            var known = JSONObject()
            try {
                val f = File(app.filesDir, FILE)
                if (f.exists()) known = JSONObject(f.readText())
            } catch (_: Throwable) {
            }
            val order = names.sortedBy { known.optJSONObject(it)?.optLong("t", 0L) ?: 0L }
            for (name in order) {
                if (stopped() || System.currentTimeMillis() > end - 45_000L) break
                val wiki = fetchWiki(name)
                val user = "Card: " + name + "\nReply with one JSON object for this card. " + SCHEMA +
                    "\nValid card names: " + validList + "\nREFERENCE TEXT (may be empty):\n" + (wiki ?: "")
                val e = extractJson(groq(provider, key, model, SYSTEM, user))
                store(app, name, sanitize(e, valid, if (wiki != null) "wiki" else "model"))
                learned++
                // The wiki asks for slow requests: one card every 30 seconds.
                sleepStoppable(if (wiki != null) 30_000L else 3_000L, stopped)
            }
            setStatus(p, "آخرین جلسه: " + learned + " کارت یاد گرفته شد")
        } catch (e: RateLimitException) {
            setStatus(p, "محدودیت سرعت سرویس؛ بعداً ادامه می‌دهد")
        } catch (e: Throwable) {
            setStatus(p, "خطا: " + (e.message ?: e.javaClass.simpleName).take(120))
        } finally {
            running.set(false)
        }
    }
}

class CrKnowledgeWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result {
        val budget = inputData.getLong("budget", 9L * 60_000L)
        CrKnowledge.runSession(applicationContext, budget) { isStopped }
        return Result.success()
    }
}
