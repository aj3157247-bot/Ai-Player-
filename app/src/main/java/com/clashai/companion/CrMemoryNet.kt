package com.aiplayer.companion

import android.content.Context
import android.net.Uri
import org.json.JSONObject
import java.io.File

/**
 * The MEMORY variant of the offline-trained policy: 41 numbers per candidate, the last 8 describe the opponent's recent plays.
 * (Same idea and code path as CrNeural, but its own file policy_memory.json and its own switch.)
 *
 * The neural policy that was trained OFFLINE in a very fast simulator (the "trainer" folder: Google Colab or any computer;
 * millions of games a day). The phone does not train it, it only runs it: for every card in hand and every candidate place
 * it computes the same 41 numbers the trainer used, a small network scores each, and the best score (or "wait") wins.
 *
 * The 33 numbers and the candidate places must stay IDENTICAL to crsim.c / data_pack.py (see the comments there).
 */
object CrMemoryNet {
    private const val SF = 21   // 13 state numbers + 8 about the opponent's recent plays (crsim.c history_features)
    private const val F_IN = 41
    private const val H = 24
    private const val NPARAM = F_IN * H + H + H + 1 + SF + 1
    private const val FILE = "policy_memory.json"
    private const val PREFS = "cr_memory_net"
    private val GX = intArrayOf(3, 6, 9, 11, 14)
    private val GY = intArrayOf(3, 7, 11, 14)

    @Volatile private var theta: FloatArray? = null
    @Volatile private var meta: String = ""
    @Volatile var lastNote: String = ""
        private set
    private val cardF = HashMap<String, FloatArray>()
    @Volatile private var lastPlayMs = 0L

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun enabled(ctx: Context): Boolean = prefs(ctx).getBoolean("on", false)
    fun setEnabled(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("on", v).apply()

    private fun ensureLoaded(ctx: Context) {
        if (theta != null) return
        val f = File(ctx.applicationContext.filesDir, FILE)
        if (!f.exists()) return
        try {
            val o = JSONObject(f.readText())
            val a = o.getJSONArray("theta")
            if (o.optInt("F") != F_IN || o.optInt("H") != H || a.length() != NPARAM) return
            val t = FloatArray(NPARAM)
            for (i in 0 until NPARAM) t[i] = a.getDouble(i).toFloat()
            val mo = o.optJSONObject("meta")
            meta = if (mo == null) "" else "نسل " + mo.optInt("gen") + " | " + mo.optLong("games") + " بازی | برد در برابر بازیکن اسکریپتی " +
                Math.round(mo.optDouble("vs_scripted_win", 0.0) * 100) + "٪"
            theta = t
        } catch (_: Throwable) {
            theta = null
        }
    }

    fun loaded(ctx: Context): Boolean { ensureLoaded(ctx); return theta != null }

    /** The network decides (instead of the tactical brain) only when it is switched on AND a trained policy is installed. */
    fun isOn(ctx: Context): Boolean = enabled(ctx) && loaded(ctx)

    fun summary(ctx: Context): String {
        if (!loaded(ctx)) return "هنوز policy_memory.json وارد نشده است (آموزش را با پوشهٔ trainer_v41 در Colab انجام بده)."
        return "شبکهٔ آموزش‌دیده وارد شده: $meta" + (if (enabled(ctx)) "\n● فعال است و به‌جای مغز تصمیم می‌گیرد" else "\nخاموش است")
    }

    fun import(ctx: Context, uri: Uri): String {
        return try {
            val txt = ctx.contentResolver.openInputStream(uri)?.use { String(it.readBytes(), Charsets.UTF_8) } ?: return "خواندن فایل ناموفق بود"
            val o = JSONObject(txt)
            val a = o.getJSONArray("theta")
            if (o.optInt("F") != F_IN || o.optInt("H") != H || a.length() != NPARAM) return "این فایل مدل حافظه‌دار نیست (باید ۴۱ ورودی داشته باشد)"
            File(ctx.applicationContext.filesDir, FILE).writeText(txt)
            theta = null
            ensureLoaded(ctx)
            // It is NOT switched on by itself: a network trained in the simulator must first be tried in real battles.
            setEnabled(ctx, false)
            "شبکه وارد شد (خاموش است؛ مغز تصمیم می‌گیرد)"
        } catch (e: Throwable) {
            "فایل نامعتبر است: " + (e.message ?: e.javaClass.simpleName)
        }
    }

    fun remove(ctx: Context) {
        try { File(ctx.applicationContext.filesDir, FILE).delete() } catch (_: Throwable) { }
        theta = null
        meta = ""
        setEnabled(ctx, false)
    }

    /**
     * The 8 numbers about the opponent's last plays; the same formula as history_features() in crsim.c.
     * Like the trainer it looks only at troops and buildings (spells are left out) and at the last 8 of them.
     */
    private fun historyFeatures(brain: CrBrain, plays: List<OppPlay>, nowMs: Long, sf: FloatArray, base: Int) {
        for (k in 0 until 8) sf[base + k] = 0f
        val all = ArrayList<OppPlay>()
        for (p in plays) {
            val info = brain.cardInfo(p.card)
            if (info != null && info.type == "spell") continue
            all.add(p)
        }
        if (all.isEmpty()) { sf[base + 5] = 1f; return }
        val h = if (all.size > 32) all.subList(all.size - 32, all.size) else all
        val total = h.size
        val n = Math.min(total, 8)
        val start = total - n
        var costSum = 0f
        var recent = 0f
        var left = 0f
        var right = 0f
        var weighted = 0f
        for (j in 0 until n) {
            val p = h[start + j]
            val cost = (if (p.cost > 0) p.cost else 1).toFloat()
            val age = Math.max(0f, (nowMs - p.at) / 1000f)
            costSum += cost
            if (p.x + 0.5f < 9f) left += cost else right += cost
            if (age <= 8f) recent += cost
            weighted += cost * Math.exp(-age / 10.0).toFloat()
        }
        sf[base] = n / 8f
        sf[base + 1] = costSum / n / 10f
        sf[base + 2] = Math.min(recent / 20f, 1f)
        val lane = left + right
        sf[base + 3] = if (lane > 0f) (left - right) / lane else 0f
        if (n >= 2) {
            val span = (h[total - 1].at - h[start].at) / 1000f
            sf[base + 4] = Math.min(span / (n - 1) / 10f, 1f)
        }
        val last = h[total - 1]
        sf[base + 5] = Math.min(Math.max(0f, (nowMs - last.at) / 1000f) / 30f, 1f)
        sf[base + 6] = (if (last.cost > 0) last.cost else 1) / 10f
        sf[base + 7] = Math.min(weighted / 20f, 1f)
    }

    // ---- the numbers of a card (same formula as data_pack.card_features) ----

    private fun featuresOf(brain: CrBrain, name: String, info: SimCard): FloatArray {
        cardF[name]?.let { return it }
        var hpsum = 0f
        var dps = 0f
        var maxr = 0f
        var spdSum = 0f
        var spdN = 0
        var air = 0f
        var splash = 0f
        var onlyb = 0f
        var spawner = 0f
        for ((u, n) in info.summons) {
            val s = brain.unitStats(u) ?: continue
            hpsum += n * s.hp
            dps += n * s.dmg / Math.max(s.hs, 0.1f)
            maxr = Math.max(maxr, s.rng)
            spdSum += s.spd
            spdN++
            if (s.air) air = 1f
            if (s.area > 0f) splash = 1f
            if (s.onlyB) onlyb = 1f
            if (s.sp != null) spawner = 1f
        }
        if (info.type == "spell" && info.spellDmg > 0f) {
            dps += info.spellDmg
            maxr = Math.max(maxr, info.spellR)
        }
        val f = floatArrayOf(
            Math.min(3f, hpsum * 2.2f / 3000f), Math.min(3f, dps * 2.2f / 400f), maxr / 10f,
            (if (spdN > 0) spdSum / spdN else 0f) / 3f, air, splash, onlyb, spawner
        )
        cardF[name] = f
        return f
    }

    private class V(val x: Float, val y: Float, val v: Float)

    private fun score(th: FloatArray, x: FloatArray): Float {
        val b1 = F_IN * H
        val w2 = b1 + H
        val b2 = w2 + H
        var out = th[b2]
        for (h in 0 until H) {
            var s = th[b1 + h]
            val o = h * F_IN
            for (i in 0 until F_IN) s += th[o + i] * x[i]
            out += th[w2 + h] * Math.tanh(s.toDouble()).toFloat()
        }
        return out
    }

    /** The play the network wants now, or null (wait). */
    fun choose(st: CrState, enemyElixir: Float, brain: CrBrain, oppPlays: List<OppPlay> = emptyList(), nowMs: Long = System.currentTimeMillis()): CrPlay? {
        val th = theta ?: return null
        val m = brain.matchLevel(st)
        val en = ArrayList<V>()
        val al = ArrayList<V>()
        var threatL = 0f
        var threatR = 0f
        var pushL = 0f
        var pushR = 0f
        // The detector's tile is about one tile above the foot of a unit; the trainer works with true tiles.
        for (e in st.enemies) {
            val x = e.tx + 0.5f
            val y = e.ty - 0.5f
            val v = brain.unitValue(e.unit.name)
            en.add(V(x, y, v))
            if (y <= 16f) { if (x < 9f) threatL += v else threatR += v }
        }
        for (a in st.allies) {
            val x = a.tx + 0.5f
            val y = a.ty - 0.5f
            val v = brain.unitValue(a.unit.name)
            al.add(V(x, y, v))
            if (y >= 16f) { if (x < 9f) pushL += v else pushR += v }
        }
        fun frac(name: String): Float {
            val v = st.towers[name] ?: -1f
            return if (v < 0f) 1f else Math.min(1f, v / (1400f * m))
        }
        var cm = 0
        var ct = 0
        for (n in listOf("left_enemy_princess", "right_enemy_princess")) if (st.towers[n] == 0f) cm++
        for (n in listOf("left_ally_princess", "right_ally_princess")) if (st.towers[n] == 0f) ct++
        if (st.towers["enemy_king"] == 0f) cm += 3
        if (st.towers["ally_king"] == 0f) ct += 3
        val elapsed = if (st.overtime) 200f else if (st.timeLeft >= 0) (180f - st.timeLeft).coerceIn(0f, 180f) else 90f
        val elixir = Math.max(0, st.elixir).toFloat()
        val sf = FloatArray(SF)
        sf[0] = elixir / 10f
        sf[1] = Math.min(elapsed, 300f) / 300f
        sf[2] = if (elapsed >= 120f) 1f else 0f
        sf[3] = frac("left_ally_princess")
        sf[4] = frac("right_ally_princess")
        sf[5] = frac("left_enemy_princess")
        sf[6] = frac("right_enemy_princess")
        sf[7] = (cm - ct) / 3f
        sf[8] = enemyElixir.coerceIn(0f, 10f) / 10f
        sf[9] = Math.min(threatL / 10f, 1.5f)
        sf[10] = Math.min(threatR / 10f, 1.5f)
        sf[11] = Math.min(pushL / 10f, 1.5f)
        sf[12] = Math.min(pushR / 10f, 1.5f)
        historyFeatures(brain, oppPlays, nowMs, sf, 13)
        val ww = F_IN * H + H + H + 1
        var bestS = th[ww + SF]
        for (i in 0 until SF) bestS += th[ww + i] * sf[i]
        val waitS = bestS
        var bestSlot = -1
        var bestX = 0
        var bestY = 0

        val placeable = HashSet<Int>()
        val placeList = CrActions.placeableTiles(st)
        for (t in placeList) placeable.add(t[1] * 18 + t[0])
        val x = FloatArray(F_IN)
        for (i in 0..3) {
            val c = st.hand[i] ?: continue
            if (!st.ready[i] || st.elixir < c.cost) continue
            val info = brain.cardInfo(c.name) ?: continue
            val cf = featuresOf(brain, c.name, info)
            // candidate places: the grid of our half, and for spells the enemy towers and the three most valuable enemy units
            val cx = ArrayList<Int>()
            val cy = ArrayList<Int>()
            for (yy in GY) for (xx in GX) { cx.add(xx); cy.add(yy) }
            if (info.type == "spell") {
                cx.add(3); cy.add(25)
                cx.add(14); cy.add(25)
                val used = HashSet<Int>()
                for (k in 0 until 3) {
                    var bi = -1
                    var bv = -1f
                    for (j in en.indices) if (j !in used && en[j].v > bv) { bv = en[j].v; bi = j }
                    if (bi < 0) break
                    used.add(bi)
                    val tx = Math.min(17, en[bi].x.toInt())
                    val ty = (en[bi].y.toInt() - 1).coerceIn(0, 31)
                    cx.add(tx); cy.add(ty)
                }
            }
            for (k in cx.indices) {
                val tx = cx[k]
                val ty = cy[k]
                for (q in 0 until SF) x[q] = sf[q]
                val o = SF
                x[o] = c.cost / 10f
                x[o + 1] = (elixir - c.cost) / 10f
                x[o + 2] = if (info.type == "spell") 1f else 0f
                x[o + 3] = if (info.type == "building") 1f else 0f
                x[o + 4] = if (info.type == "troop") 1f else 0f
                for (q in 0 until 8) x[o + 5 + q] = cf[q]
                x[o + 13] = Math.abs(tx - 8.5f) / 8.5f
                x[o + 14] = ty / 31f
                val px = tx + 0.5f
                val py = ty + 0.5f
                var dn = 32f
                var ev = 0f
                var av = 0f
                var sv = 0f
                for (e in en) {
                    val dx = e.x - px
                    val dy = e.y - py
                    val d = Math.sqrt((dx * dx + dy * dy).toDouble()).toFloat()
                    if (d < dn) dn = d
                    if (d <= 4f) ev += e.v
                    if (info.type == "spell" && info.spellDmg > 0f && d <= info.spellR + 0.5f) sv += e.v
                }
                for (a in al) {
                    val dx = a.x - px
                    val dy = a.y - py
                    if (Math.sqrt((dx * dx + dy * dy).toDouble()) <= 4.0) av += a.v
                }
                x[o + 15] = dn / 32f
                x[o + 16] = Math.min(ev / 10f, 1.5f)
                x[o + 17] = Math.min(av / 10f, 1.5f)
                x[o + 18] = Math.min(sv / 10f, 1.5f)
                x[o + 19] = Math.min((if (tx < 9) threatL else threatR) / 10f, 1.5f)
                val s = score(th, x)
                if (s > bestS) {
                    bestS = s
                    bestSlot = i
                    bestX = tx
                    bestY = ty
                }
            }
        }
        if (bestSlot < 0) {
            lastNote = "حافظه‌دار: صبر (امتیاز ${"%.2f".format(waitS)})"
            return null
        }
        val card = st.hand[bestSlot]!!
        val info = brain.cardInfo(card.name)!!
        var tx = bestX
        var ty = bestY
        if (!(card.anywhere || info.type == "spell") && (ty * 18 + tx) !in placeable) {
            // the nearest tile where the card may really be put
            var bd = 1e9f
            var bt: IntArray? = null
            for (t in placeList) {
                val dx = (t[0] - tx).toFloat()
                val dy = (t[1] - ty).toFloat()
                val d = dx * dx + dy * dy
                if (d < bd) { bd = d; bt = t }
            }
            if (bt == null || bd > 9f) return null
            tx = bt[0]
            ty = bt[1]
        }
        val defend = threatL + threatR >= 1.5f
        // Guard rails against what a simulator-trained network tends to do: empty the elixir at once and play cards back to
        // back. Without a threat it keeps at least 2 elixir, and two plays are at least 1.8 seconds apart.
        val nowMs = System.currentTimeMillis()
        if (!defend && elixir - card.cost < 2f) {
            lastNote = "حافظه‌دار: صبر (حفظ اکسیر)"
            return null
        }
        if (nowMs - lastPlayMs < 1800L) {
            lastNote = "حافظه‌دار: صبر (فاصلهٔ بین دو بازی)"
            return null
        }
        lastPlayMs = nowMs
        lastNote = "حافظه‌دار: ${card.name} امتیاز ${"%.2f".format(bestS)} در برابر صبر ${"%.2f".format(waitS)}"
        return CrPlay(bestSlot, tx, ty, (if (defend) "دفاع شبکه " else "حمله شبکه ") + card.name)
    }
}
