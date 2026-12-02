package com.aiplayer.companion

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * Lessons from the bot's own mistakes. Every play is judged a few seconds later (did the card answer the attack, did
 * it survive, did it hurt them?). A play that failed is remembered for its situation (the card, what is attacking us,
 * where it was put); the brain then avoids that same play, so one mistake is not repeated.
 */
object CrMistakes {
    private class Stat(var tries: Int, var fails: Int)

    private val stats = HashMap<String, Stat>()
    private val lock = Any()
    private var file: File? = null
    private var loaded = false

    fun init(ctx: Context) {
        if (loaded) return
        synchronized(lock) {
            if (loaded) return
            val f = File(ctx.applicationContext.filesDir, "mistakes.json")
            file = f
            try {
                if (f.exists()) {
                    val o = JSONObject(f.readText())
                    val keys = o.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val a = o.getJSONArray(k)
                        stats[k] = Stat(a.getInt(0), a.getInt(1))
                    }
                }
            } catch (_: Throwable) {
            }
            loaded = true
        }
    }

    /** The situation of a play: the card, what attacks (air / ground / mixed / nothing), the place and defence or attack. */
    fun keyFor(card: String, st: CrState, ty: Int): String {
        var air = false
        var gnd = false
        for (e in st.enemies) {
            if (e.ty > 20) continue
            if (e.unit.air) air = true else gnd = true
        }
        val threat = if (air && gnd) "mixed" else if (air) "air" else if (gnd) "ground" else "none"
        val place = if (ty <= 6) "back" else if (ty >= 12) "bridge" else "mid"
        return card + "|" + threat + "|" + place + "|" + (if (threat == "none") "atk" else "def")
    }

    /** What the play costs in the brain's score: 3 for each failure, 1 less for each success, at most 9. */
    fun penalty(key: String): Float {
        synchronized(lock) {
            val s = stats[key] ?: return 0f
            return Math.max(0f, Math.min(9f, 3f * s.fails - 1f * (s.tries - s.fails)))
        }
    }

    fun record(key: String, failed: Boolean) {
        synchronized(lock) {
            val s = stats.getOrPut(key) { Stat(0, 0) }
            s.tries++
            if (failed) s.fails++
            if (s.tries > 40) {
                s.tries = s.tries / 2
                s.fails = s.fails / 2
            }
            save()
        }
    }

    private fun save() {
        try {
            val o = JSONObject()
            for ((k, s) in stats) o.put(k, org.json.JSONArray().put(s.tries).put(s.fails))
            file?.writeText(o.toString())
        } catch (_: Throwable) {
        }
    }

    fun clear() {
        synchronized(lock) {
            stats.clear()
            save()
        }
    }

    fun summary(): String {
        synchronized(lock) {
            var lessons = 0
            var tries = 0
            var worst: Pair<String, Float>? = null
            for ((k, s) in stats) {
                tries += s.tries
                if (s.fails > 0) lessons++
                val p = Math.max(0f, 3f * s.fails - (s.tries - s.fails).toFloat())
                if (p > 0f && (worst == null || p > worst.second)) worst = Pair(k, p)
            }
            return "حرکت‌های داوری‌شده: $tries | موقعیت‌های اشتباه به‌خاطرسپرده: $lessons" +
                (if (worst != null) "\nبدترین درس: " + worst.first.replace("|", " / ") else "")
        }
    }

    /** Only flying units are attacking: a card that cannot hit the air is useless against them. */
    fun airOnlyThreat(st: CrState): Boolean {
        var any = false
        for (e in st.enemies) {
            if (e.ty > 20) continue
            if (!e.unit.air) return false
            any = true
        }
        return any
    }

    fun canHitAir(data: CrData, card: CrCard): Boolean {
        for (n in card.units) {
            val u = data.units.firstOrNull { it.name == n } ?: continue
            if (u.target == "all" || u.target == "air") return true
        }
        return false
    }
}
