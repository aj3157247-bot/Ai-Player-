package com.aiplayer.companion

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/** Offline-only experience learner. It never reads the screen or sends game inputs. */
object CrHybridLearning {
    private const val FILE = "cr_hybrid_experiences_v1.json"
    private val lock = Any()

    data class Situation(
        val card: String,
        val role: String,
        val ownDeck: List<String> = emptyList(),
        val opponentDeck: List<String> = emptyList(),
        val elixir: Int = 5,
        val pressure: Int = 0,
        val lane: String = "unknown",
        val phase: String = "mid"
    )

    data class Experience(val situation: Situation, val reward: Double, val source: String, val note: String = "")
    data class Stats(val samples: Int, val replaySamples: Int, val selfPlaySamples: Int, val distinctCards: Int)

    private data class Aggregate(var count: Int = 0, var rewardSum: Double = 0.0)

    fun record(context: Context, experience: Experience) = synchronized(lock) {
        val root = read(context)
        val rows = root.optJSONArray("experiences") ?: JSONArray()
        rows.put(encode(experience))
        // Bound storage while retaining the newest samples.
        while (rows.length() > 12000) rows.remove(0)
        root.put("schema", 1).put("experiences", rows)
        write(context, root)
    }

    /** Import JSONL rows: card, role, reward (-1..1), optional deck/opponentDeck/elixir/pressure/lane/phase. */
    fun importJsonLines(context: Context, jsonl: String, source: String = "replay"): Int = synchronized(lock) {
        val root = read(context)
        val rows = root.optJSONArray("experiences") ?: JSONArray()
        var imported = 0
        jsonl.lineSequence().map(String::trim).filter { it.isNotEmpty() }.forEach { line ->
            runCatching {
                val o = JSONObject(line)
                val card = o.getString("card").trim()
                val role = o.getString("role").trim()
                val reward = o.getDouble("reward").coerceIn(-1.0, 1.0)
                require(card.isNotEmpty() && role.isNotEmpty())
                val s = Situation(card, role,
                    strings(o.optJSONArray("deck")), strings(o.optJSONArray("opponentDeck")),
                    o.optInt("elixir", 5).coerceIn(0, 10), o.optInt("pressure", 0).coerceIn(0, 10),
                    o.optString("lane", "unknown"), o.optString("phase", "mid"))
                rows.put(encode(Experience(s, reward, source, o.optString("note"))))
                imported++
            }
        }
        while (rows.length() > 12000) rows.remove(0)
        root.put("schema", 1).put("experiences", rows)
        write(context, root)
        imported
    }

    /** Returns a learned multiplier; with little evidence it stays close to 1.0. */
    fun preference(context: Context, situation: Situation): Double = synchronized(lock) {
        val rows = read(context).optJSONArray("experiences") ?: return@synchronized 1.0
        val exact = Aggregate(); val cardRole = Aggregate(); val role = Aggregate()
        for (i in 0 until rows.length()) {
            val o = rows.optJSONObject(i) ?: continue
            val s = decodeSituation(o.optJSONObject("situation") ?: continue)
            val r = o.optDouble("reward", 0.0).coerceIn(-1.0, 1.0)
            fun add(a: Aggregate) { a.count++; a.rewardSum += r }
            if (s.role.equals(situation.role, true)) add(role)
            if (s.card.equals(situation.card, true) && s.role.equals(situation.role, true)) add(cardRole)
            if (s.card.equals(situation.card, true) && s.role.equals(situation.role, true) &&
                deckKey(s.ownDeck) == deckKey(situation.ownDeck) && s.phase == situation.phase) add(exact)
        }
        val a = when { exact.count >= 3 -> exact; cardRole.count >= 3 -> cardRole; else -> role }
        if (a.count == 0) 1.0 else {
            val mean = (a.rewardSum + 2.0) / (a.count + 4.0) // Bayesian smoothing
            (0.70 + mean * 0.60).coerceIn(0.70, 1.30)
        }
    }

    fun rank(context: Context, candidates: List<Situation>, baseScores: Map<String, Double> = emptyMap()): List<Pair<Situation, Double>> =
        candidates.map { it to ((baseScores[it.card] ?: 0.0) + kotlin.math.ln(preference(context, it))) }
            .sortedByDescending { it.second }

    fun stats(context: Context): Stats = synchronized(lock) {
        val rows = read(context).optJSONArray("experiences") ?: JSONArray()
        var replay = 0; var self = 0; val cards = mutableSetOf<String>()
        for (i in 0 until rows.length()) {
            val o = rows.optJSONObject(i) ?: continue
            if (o.optString("source") == "replay") replay++
            if (o.optString("source") == "self_play") self++
            cards += (o.optJSONObject("situation")?.optString("card") ?: "")
        }
        Stats(rows.length(), replay, self, cards.filter { it.isNotBlank() }.size)
    }

    fun clear(context: Context) = synchronized(lock) { File(context.filesDir, FILE).delete(); Unit }

    private fun read(c: Context): JSONObject = runCatching { JSONObject(File(c.filesDir, FILE).readText()) }.getOrElse { JSONObject() }
    private fun write(c: Context, o: JSONObject) { File(c.filesDir, FILE).writeText(o.toString()) }
    private fun deckKey(deck: List<String>) = deck.map { it.lowercase(Locale.ROOT) }.sorted().joinToString("|")
    private fun strings(a: JSONArray?): List<String> = if (a == null) emptyList() else (0 until a.length()).mapNotNull { a.optString(it).takeIf(String::isNotBlank) }
    private fun encode(e: Experience) = JSONObject().put("source", e.source).put("reward", e.reward).put("note", e.note).put("situation", encodeSituation(e.situation))
    private fun encodeSituation(s: Situation) = JSONObject().put("card", s.card).put("role", s.role).put("deck", JSONArray(s.ownDeck)).put("opponentDeck", JSONArray(s.opponentDeck)).put("elixir", s.elixir).put("pressure", s.pressure).put("lane", s.lane).put("phase", s.phase)
    private fun decodeSituation(o: JSONObject) = Situation(o.optString("card"), o.optString("role"), strings(o.optJSONArray("deck")), strings(o.optJSONArray("opponentDeck")), o.optInt("elixir", 5), o.optInt("pressure", 0), o.optString("lane", "unknown"), o.optString("phase", "mid"))
}
