package com.aiplayer.companion

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Asks the FirstLight bridge (firstlight_bridge/server.py on a PC, same Wi-Fi) what to play.
 * Returns the same CrPlay type as CrNeural, so it plugs in next to it in CrBot. Any failure returns null (= no
 * opinion), so the existing brain keeps playing if the PC is unreachable.
 */
object FirstLightClient {
    private const val PREFS = "cr_firstlight"
    fun enabled(ctx: android.content.Context): Boolean = ctx.getSharedPreferences(PREFS, 0).getBoolean("on", false)
    fun setEnabled(ctx: android.content.Context, on: Boolean) { ctx.getSharedPreferences(PREFS, 0).edit().putBoolean("on", on).apply(); if (!on) reset() }
    fun url(ctx: android.content.Context): String = ctx.getSharedPreferences(PREFS, 0).getString("url", "") ?: ""
    fun setUrl(ctx: android.content.Context, u: String) { ctx.getSharedPreferences(PREFS, 0).edit().putString("url", u.trim().trimEnd('/')).apply(); reset() }
    private var baseUrl: String = ""
    private var battleStart = 0L
    private var started = false
    @Volatile var lastNote: String = ""
    @Volatile private var calls = 0
    @Volatile private var plays = 0
    @Volatile private var lastKind = ""
    @Volatile private var lastMs = 0L

    /** One short line for the status bar: how many requests, how many plays, last error. */
    fun status(): String =
        "درخواست $calls | حرکت $plays | آخرین $lastKind ${lastMs}ms" + (if (lastNote.isNotEmpty()) " | خطا: $lastNote" else "")

    fun reset() { started = false; battleStart = 0L }

    fun choose(ctx: android.content.Context, st: CrState): CrPlay? {
        if (!enabled(ctx) || !st.inBattle || !st.handVisible) { if (!st.inBattle) reset(); return null }
        baseUrl = url(ctx)
        if (baseUrl.isEmpty()) { lastNote = "آدرس سرور خالی است"; return null }
        val now = System.currentTimeMillis()
        if (battleStart == 0L) battleStart = now
        return try {
            val frame = frame(st, now - battleStart)
            if (!started) { post("/start", frame); started = true }
            val t0 = System.currentTimeMillis()
            val r = post("/act", frame)
            lastMs = System.currentTimeMillis() - t0
            calls++
            lastKind = r.optString("kind", "?")
            lastNote = r.optString("error", "")
            if (lastKind == "play_card") plays++
            if (r.optString("kind") != "play_card") null
            else CrPlay(r.getInt("hand_slot"), r.getInt("tx"), r.getInt("ty"), "FirstLight")
        } catch (e: Throwable) {
            lastNote = e.message ?: e.javaClass.simpleName
            null
        }
    }

    private fun units(list: List<CrDet>) = JSONArray().also { a ->
        list.forEachIndexed { i, d ->
            a.put(JSONObject().put("id", i).put("unit", d.unit.name).put("tx", d.tx).put("ty", d.ty))
        }
    }

    private fun frame(st: CrState, elapsedMs: Long): JSONObject {
        val towers = JSONObject()
        for ((k, v) in st.towers) towers.put(k, v.toDouble())
        // Prefer the tracker's stable ids when present (needed so the policy can follow a unit over time).
        val allies = JSONArray(); val enemies = JSONArray()
        for (t in st.tracks) {
            val o = JSONObject().put("id", t.id).put("unit", t.unit).put("tx", Math.round(t.x).toInt()).put("ty", Math.round(t.y).toInt())
            (if (t.ally) allies else enemies).put(o)
        }
        return JSONObject()
            .put("elapsed_ms", elapsedMs)
            .put("remaining_ms", if (st.timeLeft < 0) -1 else st.timeLeft * 1000)
            .put("overtime", st.overtime)
            .put("elixir", st.elixir)
            .put("hand", JSONArray(st.hand.map { it?.name ?: JSONObject.NULL }))
            .put("next", st.next?.name ?: JSONObject.NULL)
            .put("ready", JSONArray(st.ready.toList()))
            .put("towers", towers)
            .put("allies", if (allies.length() > 0 || enemies.length() > 0) allies else units(st.allies))
            .put("enemies", if (allies.length() > 0 || enemies.length() > 0) enemies else units(st.enemies))
            .put("own_deck", JSONArray(st.ownDeck))
            .put("opp_cards", JSONArray(st.opponentCards))
    }

    private fun post(path: String, body: JSONObject): JSONObject {
        val c = URL(baseUrl + path).openConnection() as HttpURLConnection
        c.requestMethod = "POST"; c.connectTimeout = 1500; c.readTimeout = 1500; c.doOutput = true
        c.setRequestProperty("Content-Type", "application/json")
        c.outputStream.use { it.write(JSONObject().put("frame", body).toString().toByteArray()) }
        return JSONObject(c.inputStream.bufferedReader().readText())
    }
}
