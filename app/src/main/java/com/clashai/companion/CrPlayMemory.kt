package com.aiplayer.companion

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.exp
import kotlin.math.sqrt

/** A unit as the learner sees it, from the point of view of the player who acts. */
class CrFeatUnit(val tx: Int, val ty: Int, val air: Boolean, val weight: Int)

class CrMemoryStats(
    val total: Int,
    val self: Int,
    val replayBottom: Int,
    val replayTop: Int,
    val located: Int,
    val distinctCards: Int,
    val topCards: List<Pair<String, Int>>,
    val avgElixir: Float,
    val leftPct: Int,
    val rightPct: Int,
    val defensePct: Int,
    val sessions: Int,
    val battles: Int,
    val minutes: Int,
    val lastAt: Long
)

/**
 * What the AI has learned by watching: every card a player put down, where, and what the battle looked like at that
 * moment (elixir, time, enemy and own units per lane). Plays come from the user's own games and from TV Royale
 * replays (both sides of a replay). When automatic play is on, the situation now is compared with the remembered
 * ones and the card is played where it was played in the most similar situations.
 */
object CrPlayMemory {
    const val SRC_SELF = 0
    const val SRC_REPLAY_BOTTOM = 1
    const val SRC_REPLAY_TOP = 2

    class Sample(val source: Int, val card: String, val tx: Int, val ty: Int, val f: FloatArray, val w: Float, val at: Long)

    private const val FILE = "cr_play_memory_v1.jsonl"
    private const val MAX_SAMPLES = 8000
    const val MIN_TOTAL = 25
    private const val MIN_PER_CARD = 3
    private const val MAX_DIST = 0.30f
    private const val MIN_SCORE = 1.2f

    private val lock = Any()
    private var dir: File? = null
    private var prefs: SharedPreferences? = null
    private var loaded = false
    private val samples = ArrayList<Sample>()
    private val byCard = HashMap<String, ArrayList<Sample>>()

    private val tanks = setOf(
        "giant", "golem", "royal_giant", "lava_hound", "pekka", "mega_knight", "electro_giant",
        "goblin_giant", "giant_skeleton", "elixir_golem", "rune_giant"
    )
    private val swarm = setOf(
        "skeleton", "bat", "goblin", "spear_goblin", "ice_spirit", "fire_spirit", "electro_spirit",
        "wall_breaker", "minion", "heal_spirit", "bomber", "barbarian"
    )

    fun weightOf(unit: String): Int = if (unit in tanks) 3 else if (unit in swarm) 1 else 2

    fun init(ctx: Context) {
        synchronized(lock) {
            if (loaded) return
            val app = ctx.applicationContext
            dir = app.filesDir
            prefs = app.getSharedPreferences("cr_play_memory_meta", Context.MODE_PRIVATE)
            load()
            loaded = true
        }
    }

    /** Whether automatic play uses what was learned (on by default). */
    var useLearned: Boolean
        get() = prefs?.getBoolean("use_learned", true) ?: true
        set(v) { prefs?.edit()?.putBoolean("use_learned", v)?.apply() }

    /** Whether automatic play lets the tactical brain (simulation) decide (on by default). */
    var useBrain: Boolean
        get() = prefs?.getBoolean("use_brain", true) ?: true
        set(v) { prefs?.edit()?.putBoolean("use_brain", v)?.apply() }

    /** Whether the video-learning mode presses Watch / goes back by itself on the TV Royale screen (on by default). */
    var autoTv: Boolean
        get() = prefs?.getBoolean("auto_tv", true) ?: true
        set(v) { prefs?.edit()?.putBoolean("auto_tv", v)?.apply() }

    private fun load() {
        samples.clear()
        byCard.clear()
        val f = File(dir, FILE)
        if (!f.exists()) return
        try {
            f.forEachLine { line ->
                if (line.isBlank()) return@forEachLine
                try {
                    val o = JSONObject(line)
                    val fa = o.getJSONArray("f")
                    val feats = FloatArray(fa.length()) { i -> fa.getDouble(i).toFloat() }
                    addToIndex(Sample(o.getInt("s"), o.getString("c"), o.getInt("x"), o.getInt("y"), feats, o.getDouble("w").toFloat(), o.getLong("t")))
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun addToIndex(s: Sample) {
        samples.add(s)
        byCard.getOrPut(s.card) { ArrayList() }.add(s)
    }

    private fun encode(s: Sample): String {
        val o = JSONObject()
        o.put("s", s.source)
        o.put("c", s.card)
        o.put("x", s.tx)
        o.put("y", s.ty)
        val a = JSONArray()
        for (v in s.f) a.put(v.toDouble())
        o.put("f", a)
        o.put("w", s.w.toDouble())
        o.put("t", s.at)
        return o.toString()
    }

    fun add(sample: Sample) {
        synchronized(lock) {
            addToIndex(sample)
            try {
                File(dir, FILE).appendText(encode(sample) + "\n")
            } catch (_: Exception) {
            }
            if (samples.size > MAX_SAMPLES) {
                // Keep the newest samples.
                val keep = ArrayList(samples.subList(samples.size - (MAX_SAMPLES - 1000), samples.size))
                samples.clear()
                byCard.clear()
                for (s in keep) addToIndex(s)
                try {
                    File(dir, FILE).writeText(samples.joinToString("\n") { encode(it) } + "\n")
                } catch (_: Exception) {
                }
            }
        }
    }

    fun clear() {
        synchronized(lock) {
            samples.clear()
            byCard.clear()
            try {
                File(dir, FILE).delete()
            } catch (_: Exception) {
            }
            prefs?.edit()?.putInt("sessions", 0)?.putInt("battles", 0)?.putLong("ms", 0L)?.apply()
        }
    }

    fun sessionStarted() {
        prefs?.let { it.edit().putInt("sessions", it.getInt("sessions", 0) + 1).apply() }
    }

    fun battleStarted() {
        prefs?.let { it.edit().putInt("battles", it.getInt("battles", 0) + 1).apply() }
    }

    fun addLearningTime(ms: Long) {
        prefs?.let { it.edit().putLong("ms", it.getLong("ms", 0L) + ms).apply() }
    }

    // ---- The situation as numbers, from the acting player's point of view ----

    fun features(elixir: Int, timeLeft: Int, overtime: Boolean, enemies: List<CrFeatUnit>, allies: List<CrFeatUnit>): FloatArray {
        var threatL = 0
        var threatR = 0
        var nearest = 16
        var air = 0f
        var theirSide = 0
        for (e in enemies) {
            if (e.ty <= 16) {
                if (e.tx < 9) threatL += e.weight else threatR += e.weight
                if (e.ty < nearest) nearest = e.ty
                if (e.air) air = 1f
            } else theirSide++
        }
        var allyL = 0
        var allyR = 0
        var front = 0
        for (a in allies) {
            if (a.tx < 9) allyL++ else allyR++
            if (a.ty > front) front = a.ty
        }
        val t = if (timeLeft < 0) -1f else if (overtime) 0f else Math.min(timeLeft, 300) / 300f
        return floatArrayOf(
            if (elixir < 0) -1f else elixir / 10f,
            t,
            Math.min(threatL, 6) / 6f,
            Math.min(threatR, 6) / 6f,
            nearest / 16f,
            air,
            Math.min(allyL, 4) / 4f,
            Math.min(allyR, 4) / 4f,
            front / 31f,
            Math.min(theirSide, 6) / 6f
        )
    }

    private val weights = floatArrayOf(1.0f, 0.5f, 1.5f, 1.5f, 1.0f, 0.8f, 0.8f, 0.8f, 0.5f, 0.6f)

    private fun dist(a: FloatArray, b: FloatArray): Float {
        var s = 0f
        var ws = 0f
        val n = Math.min(Math.min(a.size, b.size), weights.size)
        for (i in 0 until n) {
            if (a[i] < 0f || b[i] < 0f) continue
            val d = a[i] - b[i]
            s += weights[i] * d * d
            ws += weights[i]
        }
        return if (ws == 0f) 1f else sqrt(s / ws)
    }

    fun stateFeatures(st: CrState): FloatArray {
        val en = st.enemies.map { CrFeatUnit(it.tx, it.ty, it.unit.air, weightOf(it.unit.name)) }
        val al = st.allies.map { CrFeatUnit(it.tx, it.ty, it.unit.air, weightOf(it.unit.name)) }
        return features(st.elixir, st.timeLeft, st.overtime, en, al)
    }

    // ---- Using it ----

    /** The card and tile played in the most similar remembered situations, when they are similar enough. */
    fun suggest(st: CrState): CrPlay? {
        if (!loaded) return null
        var best: CrPlay? = null
        var bestScore = 0f
        val feats = stateFeatures(st)
        val tiles = CrActions.placeableTiles(st)
        synchronized(lock) {
            if (samples.size < MIN_TOTAL) return null
            for (i in 0..3) {
                val c = st.hand[i] ?: continue
                if (!st.ready[i] || st.elixir < c.cost || c.anywhere) continue
                val list = byCard[c.name] ?: continue
                var located = 0
                for (s in list) if (s.tx >= 0) located++
                if (located < MIN_PER_CARD) continue
                // The five most similar situations in which this card was played.
                val near = ArrayList<Pair<Float, Sample>>()
                for (s in list) {
                    if (s.tx < 0) continue
                    near.add(Pair(dist(feats, s.f), s))
                }
                near.sortBy { it.first }
                if (near.isEmpty() || near[0].first > MAX_DIST) continue
                var score = 0f
                var sx = 0f
                var sy = 0f
                var sw = 0f
                for (k in 0 until Math.min(5, near.size)) {
                    val d = near[k].first
                    if (d > MAX_DIST * 1.6f) continue
                    val w = near[k].second.w * exp(-(d / 0.15f) * (d / 0.15f))
                    score += w
                    sx += w * near[k].second.tx
                    sy += w * near[k].second.ty
                    sw += w
                }
                if (sw <= 0f || score < MIN_SCORE || score <= bestScore) continue
                val ax = sx / sw
                val ay = sy / sw
                var bt: IntArray? = null
                var bd = Float.MAX_VALUE
                for (t in tiles) {
                    val d = (t[0] - ax) * (t[0] - ax) + (t[1] - ay) * (t[1] - ay)
                    if (d < bd) {
                        bd = d
                        bt = t
                    }
                }
                if (bt == null || bd > 6f) continue
                bestScore = score
                best = CrPlay(i, bt[0], bt[1], "یادگرفته " + c.name)
            }
        }
        return best
    }

    /**
     * Where this card was put in the most similar remembered situations (replays of strong players included):
     * up to three (x, y, strength), the strongest first. The tactical brain tries these places and rewards them.
     */
    fun placements(st: CrState, cardName: String): List<FloatArray> {
        if (!loaded) return emptyList()
        val feats = stateFeatures(st)
        val out = ArrayList<FloatArray>()
        synchronized(lock) {
            if (samples.size < MIN_TOTAL) return emptyList()
            val list = byCard[cardName] ?: return emptyList()
            val near = ArrayList<Pair<Float, Sample>>()
            for (s in list) {
                if (s.tx < 0) continue
                near.add(Pair(dist(feats, s.f), s))
            }
            if (near.size < 2) return emptyList()
            near.sortBy { it.first }
            for (k in 0 until Math.min(3, near.size)) {
                val d = near[k].first
                if (d > MAX_DIST * 1.6f) break
                val w = near[k].second.w * exp(-(d / 0.15f) * (d / 0.15f))
                out.add(floatArrayOf(near[k].second.tx.toFloat(), near[k].second.ty.toFloat(), w))
            }
        }
        out.sortByDescending { it[2] }
        return out
    }

    // ---- Numbers for the screen ----

    fun count(): Int = synchronized(lock) { samples.size }

    fun stats(): CrMemoryStats {
        synchronized(lock) {
            var self = 0
            var rb = 0
            var rt = 0
            var located = 0
            var left = 0
            var right = 0
            var defense = 0
            var elixirSum = 0f
            var elixirN = 0
            var last = 0L
            val perCard = HashMap<String, Int>()
            for (s in samples) {
                when (s.source) {
                    SRC_SELF -> self++
                    SRC_REPLAY_BOTTOM -> rb++
                    else -> rt++
                }
                perCard[s.card] = (perCard[s.card] ?: 0) + 1
                if (s.tx >= 0) {
                    located++
                    if (s.tx < 9) left++ else right++
                }
                if (s.f.size > 3 && (s.f[2] > 0.1f || s.f[3] > 0.1f)) defense++
                if (s.f.isNotEmpty() && s.f[0] >= 0f) {
                    elixirSum += s.f[0] * 10f
                    elixirN++
                }
                if (s.at > last) last = s.at
            }
            val top = perCard.entries.sortedByDescending { it.value }.take(6).map { Pair(it.key, it.value) }
            val total = samples.size
            val lp = if (located == 0) 0 else left * 100 / located
            val p = prefs
            return CrMemoryStats(
                total, self, rb, rt, located, perCard.size, top,
                if (elixirN == 0) 0f else elixirSum / elixirN,
                lp, if (located == 0) 0 else 100 - lp,
                if (total == 0) 0 else defense * 100 / total,
                p?.getInt("sessions", 0) ?: 0, p?.getInt("battles", 0) ?: 0,
                ((p?.getLong("ms", 0L) ?: 0L) / 60000L).toInt(), last
            )
        }
    }
}
