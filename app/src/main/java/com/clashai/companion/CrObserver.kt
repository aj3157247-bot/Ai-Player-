package com.aiplayer.companion

import android.graphics.Bitmap
import org.json.JSONArray
import org.json.JSONObject

enum class CrRunMode { PLAY, LEARN_SELF, LEARN_VIDEO, RECORD }

/** What the capture service is doing. In a learning mode nothing is ever touched. */
object CrMode {
    @Volatile var current: CrRunMode = CrRunMode.PLAY
    val learning: Boolean get() = current != CrRunMode.PLAY
}

/**
 * Watches a battle and learns from it, without touching anything: the user's own game, or a TV Royale replay.
 *
 * A play by the player at the bottom is seen when a hand card is gone and the next card took its place; where it
 * was put is where the units of that card first show up. In a replay that shows no hand, and for the player at the
 * top, a play is seen when new units of a card appear (the top player's plays are mirrored, so every play is
 * remembered from the point of view of the player who made it).
 */
object CrObserver {
    private class Pending(val card: CrCard, val t0: Double, val feats: FloatArray, val source: Int)

    private var prev: CrState? = null
    private var pending: Pending? = null
    private val used = HashSet<Int>()
    private var inBattle = false
    private var started = false
    private var startedAtMs = 0L
    private var lastPlayCard = ""
    private var lastPlayAt = 0.0
    private var lastBirthCard = HashMap<Boolean, String>()
    private var lastBirthAt = HashMap<Boolean, Double>()
    private var unitCard: HashMap<String, CrCard?>? = null

    // What each hand slot showed the last time it was readable. After a play the slot is empty for a moment
    // (the new card is still sliding in), so comparing two neighbouring frames never saw the play.
    private val slotArt = Array(4) { "" }
    private val slotCard = arrayOfNulls<CrCard>(4)
    private val slotState = arrayOfNulls<CrState>(4)
    private val slotGoneAt = DoubleArray(4)

    private fun resetSlots() {
        for (i in 0..3) {
            slotArt[i] = ""
            slotCard[i] = null
            slotState[i] = null
            slotGoneAt[i] = 0.0
        }
    }

    private fun detectSlotPlays(st: CrState, t: Double, source: Int) {
        for (i in 0..3) {
            val ca = st.handArt[i]
            if (ca.isBlank()) {
                // The card of this slot has just gone: remember when.
                if (slotArt[i].isNotBlank() && slotGoneAt[i] == 0.0) slotGoneAt[i] = t
                continue
            }
            val pa = slotArt[i]
            val before = slotState[i]
            val card = slotCard[i]
            if (pa.isNotBlank() && pa != ca && card != null && before != null && pending == null && !st.handArt.contains(pa)) {
                val nx = before.next
                val refill = nx != null && st.hand[i] != null && st.hand[i]!!.name == nx.name
                val dropped = before.elixir >= 0 && st.elixir >= 0 && st.elixir <= before.elixir - Math.max(1, card.cost - 1)
                if ((refill || dropped) && !(card.name == lastPlayCard && t - lastPlayAt < 1.5)) {
                    val playedAt = if (slotGoneAt[i] > 0.0) slotGoneAt[i] else t
                    lastPlayCard = card.name
                    lastPlayAt = t
                    pending = Pending(card, playedAt, featuresOf(before, true), source)
                }
            }
            slotArt[i] = ca
            slotCard[i] = st.hand[i]
            slotState[i] = st
            slotGoneAt[i] = 0.0
        }
    }

    /** The battle around a play, to judge its effect afterwards. */
    private class Snap(val enemyTowers: Float, val ownTowers: Float, val threats: Int)

    private class Eval(val source: Int, val card: String, val tx: Int, val ty: Int, val feats: FloatArray, val t0: Double, val bottom: Boolean, val before: Snap, val field: JSONObject)

    private val evals = ArrayList<Eval>()
    private const val JUDGE_AFTER = 8.0

    private fun towerSum(st: CrState, a: String, b: String): Float {
        var sum = 0f
        var known = false
        for (n in listOf(a, b)) {
            val v = st.towers[n] ?: -1f
            if (v >= 0f) {
                sum += v
                known = true
            }
        }
        return if (known) sum else -1f
    }

    private fun snap(st: CrState, bottom: Boolean): Snap =
        if (bottom) Snap(towerSum(st, "left_enemy_princess", "right_enemy_princess"), towerSum(st, "left_ally_princess", "right_ally_princess"), st.enemies.count { it.ty <= 16 })
        else Snap(towerSum(st, "left_ally_princess", "right_ally_princess"), towerSum(st, "left_enemy_princess", "right_enemy_princess"), st.allies.count { it.ty >= 15 })

    /** -1 (it hurt) to +1 (it worked): tower damage dealt and taken, and the enemy units left on our side. */
    private fun reward(e: Eval, st: CrState): Float {
        val now = snap(st, e.bottom)
        var s = 0f
        if (e.before.enemyTowers > 0f && now.enemyTowers >= 0f) s += 3f * (e.before.enemyTowers - now.enemyTowers) / e.before.enemyTowers
        if (e.before.ownTowers > 0f && now.ownTowers >= 0f) s -= 3f * (e.before.ownTowers - now.ownTowers) / e.before.ownTowers
        s += 0.15f * (e.before.threats - now.threats)
        return Math.max(-1f, Math.min(1f, s))
    }

    private fun judge(st: CrState, t: Double, force: Boolean) {
        val it = evals.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (!force && t - e.t0 < JUDGE_AFTER) continue
            it.remove()
            val effect = if (force) 0f else reward(e, st)
            val mult = 1f + 0.6f * effect
            writeSeen(e, effect, !force)
            val base = if (e.source == CrPlayMemory.SRC_SELF) 1.2f else 1.0f
            val located = if (e.tx >= 0) 1f else 0.4f
            CrPlayMemory.add(CrPlayMemory.Sample(e.source, e.card, e.tx, e.ty, e.feats, base * located * mult, System.currentTimeMillis()))
            sessionPlays++
            badge()
        }
    }

    /** Plays learned in this session. */
    @Volatile var sessionPlays = 0
        private set

    /** Plays seen in this session (learned or not yet judged): shows that the detection works. */
    @Volatile var sessionDetected = 0
        private set

    private var lastBadge = ""

    private fun now(): Double = System.nanoTime() / 1e9

    private fun cardOfUnit(data: CrData, unit: String): CrCard? {
        var map = unitCard
        if (map == null) {
            map = HashMap()
            val seen = HashMap<String, Int>()
            val first = HashMap<String, CrCard>()
            for (c in data.cards.values) for (u in c.units) {
                seen[u] = (seen[u] ?: 0) + 1
                first[u] = c
            }
            for ((u, n) in seen) map[u] = if (n == 1) first[u] else null
            unitCard = map
        }
        return map[unit]
    }

    private fun units(list: List<CrDet>, flip: Boolean): List<CrFeatUnit> = list.map {
        CrFeatUnit(if (flip) 17 - it.tx else it.tx, if (flip) 31 - it.ty else it.ty, it.unit.air, CrPlayMemory.weightOf(it.unit.name))
    }

    private fun featuresOf(st: CrState, bottom: Boolean): FloatArray =
        if (bottom) CrPlayMemory.features(if (st.handVisible) st.elixir else -1, st.timeLeft, st.overtime, units(st.enemies, false), units(st.allies, false))
        else CrPlayMemory.features(-1, st.timeLeft, st.overtime, units(st.allies, true), units(st.enemies, true))

    private fun badge() = refreshBadge()

    /** The mark at the top of the screen: updated only when its text changes. */
    private fun refreshBadge() {
        val text = if (CrMode.current == CrRunMode.LEARN_VIDEO) {
            if (CrTvNavigator.isFinished()) {
                "یادگیری از ویدئو • همه تمام شد • ${CrTvNavigator.watchedCount()} ویدئو • $sessionPlays حرکت"
            } else {
                "یادگیری از ویدئو • ${CrTvNavigator.watchedCount()} ویدئو • $sessionPlays حرکت • دیده‌شده $sessionDetected"
            }
        } else {
            "یادگیری از بازی من • $sessionPlays حرکت • دیده‌شده $sessionDetected"
        }
        if (text == lastBadge) return
        lastBadge = text
        AutoTouchService.setLearningBadge(true, text)
    }

    fun observe(frame: Bitmap, mode: CrRunMode) {
        val ctx = AiSettings.appContext ?: return
        CrPlayMemory.init(ctx)
        CrTvNavigator.init(ctx)
        val v = CrBot.visionFor(ctx)
        if (v == null) {
            AdviceLog.error("موتور بینایی بارگذاری نشد؛ یادگیری انجام نمی‌شود")
            return
        }
        if (!started) {
            started = true
            startedAtMs = System.currentTimeMillis()
            sessionPlays = 0
            sessionDetected = 0
            CrPlayMemory.sessionStarted()
            badge()
        }
        val st = try {
            v.read(frame, mode == CrRunMode.LEARN_VIDEO)
        } catch (e: Throwable) {
            AdviceLog.error("خوانش تصویر در یادگیری خطا داد: " + (e.message ?: e.javaClass.simpleName))
            return
        }
        val t = now()
        // On the TV Royale screen the navigator presses Watch, OK and scrolls by itself.
        if (mode == CrRunMode.LEARN_VIDEO) CrTvNavigator.onFrame(frame, st.inBattle)
        if (!st.inBattle) {
            if (inBattle) endBattle(v)
            AdviceLog.info("در حال یادگیری؛ منتظر شروع بازی")
            refreshBadge()
            return
        }
        if (!inBattle) {
            inBattle = true
            used.clear()
            pending = null
            prev = null
            resetSlots()
            for (tr in st.tracks) used.add(tr.id)
            CrPlayMemory.battleStarted()
        }
        val bottomSource = if (mode == CrRunMode.LEARN_SELF) CrPlayMemory.SRC_SELF else CrPlayMemory.SRC_REPLAY_BOTTOM
        val p = prev
        if (st.handVisible) detectSlotPlays(st, t, bottomSource)
        resolvePending(st, t, v.data)
        judge(st, t, false)
        if (!st.handVisible) births(st, t, v.data, true, bottomSource)
        if (mode == CrRunMode.LEARN_VIDEO) births(st, t, v.data, false, CrPlayMemory.SRC_REPLAY_TOP)
        prev = st
        AdviceLog.info("در حال یادگیری | الکسیر " + (if (st.elixir >= 0) st.elixir.toString() else "؟") + " | حرکت‌های این جلسه: " + sessionPlays + " | کل: " + CrPlayMemory.count())
        refreshBadge()
    }

    private fun detectHandPlay(p: CrState, st: CrState, t: Double, source: Int) {
        if (pending != null) return
        for (i in 0..3) {
            val pa = p.handArt[i]
            val ca = st.handArt[i]
            if (pa.isBlank() || ca.isBlank() || pa == ca) continue
            if (st.handArt.contains(pa)) continue          // the card only moved
            val card = p.hand[i] ?: continue
            val refill = p.next != null && st.hand[i] != null && st.hand[i]!!.name == p.next!!.name
            val dropped = p.elixir >= 0 && st.elixir >= 0 && st.elixir <= p.elixir - Math.max(1, card.cost - 1)
            if (!refill && !dropped) continue
            if (card.name == lastPlayCard && t - lastPlayAt < 1.5) continue
            lastPlayCard = card.name
            lastPlayAt = t
            pending = Pending(card, t, featuresOf(p, true), source)
            return
        }
    }

    private fun resolvePending(st: CrState, t: Double, data: CrData) {
        val pd = pending ?: return
        if (!pd.card.anywhere) {
            var best: CrTrackInfo? = null
            for (tr in st.tracks) {
                if (!tr.ally || tr.id in used || tr.hits < 2) continue
                if (tr.unit !in pd.card.units) continue
                if (tr.born < pd.t0 - 1.2) continue
                val b = best
                if (b == null || tr.born < b.born) best = tr
            }
            val found = best
            if (found != null) {
                used.add(found.id)
                save(pd.source, pd.card.name, Math.round(found.startX).toInt(), Math.min(Math.round(found.startY).toInt(), 14), pd.feats, st, true)
                pending = null
                return
            }
        }
        if (t - pd.t0 > 3.0) {
            // Played but not located (a spell, or its units were not seen): counted, but not used for placing.
            save(pd.source, pd.card.name, -1, -1, pd.feats, st, true)
            pending = null
        }
    }

    /** A play seen from new units of a card: the bottom player's (no hand shown) or the top player's (mirrored). */
    private fun births(st: CrState, t: Double, data: CrData, bottom: Boolean, source: Int) {
        for (tr in st.tracks) {
            if (tr.ally != bottom || tr.id in used || tr.hits < 3) continue
            used.add(tr.id)
            val card = cardOfUnit(data, tr.unit) ?: continue
            if (card.anywhere) continue
            if (lastBirthCard[bottom] == card.name && t - (lastBirthAt[bottom] ?: -10.0) < 1.5) continue
            lastBirthCard[bottom] = card.name
            lastBirthAt[bottom] = t
            val sx = Math.round(tr.startX).toInt()
            val sy = Math.round(tr.startY).toInt()
            val tx = if (bottom) sx else 17 - sx
            val ty = if (bottom) Math.min(sy, 14) else Math.min(31 - sy, 14)
            save(source, card.name, tx.coerceIn(0, 17), ty.coerceIn(0, 14), featuresOf(st, bottom), st, bottom)
        }
    }

    private fun save(source: Int, card: String, tx: Int, ty: Int, feats: FloatArray, st: CrState, bottom: Boolean) {
        evals.add(Eval(source, card, tx, ty, feats, now(), bottom, snap(st, bottom), fieldOf(st, bottom)))
        sessionDetected++
    }

    /** The field as the player who made the play saw it (the top player's view is mirrored). */
    private fun fieldOf(st: CrState, bottom: Boolean): JSONObject {
        fun list(units: List<CrDet>): JSONArray {
            val a = JSONArray()
            for (u in units) a.put(JSONArray().put(u.unit.name).put(if (bottom) u.tx else 17 - u.tx).put(if (bottom) u.ty else 31 - u.ty))
            return a
        }
        fun tower(name: String): Double = (st.towers[name] ?: -1f).toDouble()
        // Mirrored for the top player: their left is our right.
        val own = if (bottom) listOf("left_ally_princess", "right_ally_princess") else listOf("right_enemy_princess", "left_enemy_princess")
        val foe = if (bottom) listOf("left_enemy_princess", "right_enemy_princess") else listOf("right_ally_princess", "left_ally_princess")
        return JSONObject()
            .put("time", st.timeLeft).put("overtime", st.overtime)
            .put("elixir", if (bottom && st.handVisible) st.elixir else -1)
            .put("own", list(if (bottom) st.allies else st.enemies))
            .put("foe", list(if (bottom) st.enemies else st.allies))
            .put("own_towers", JSONArray().put(tower(own[0])).put(tower(own[1])))
            .put("foe_towers", JSONArray().put(tower(foe[0])).put(tower(foe[1])))
    }

    private fun writeSeen(e: Eval, effect: Float, judged: Boolean) {
        val ctx = AiSettings.appContext ?: return
        try {
            val who = if (e.source == CrPlayMemory.SRC_SELF) "self" else if (e.source == CrPlayMemory.SRC_REPLAY_TOP) "top" else "bottom"
            val line = JSONObject().put("seen", true).put("ms", System.currentTimeMillis()).put("src", who)
                .put("card", e.card).put("tx", e.tx).put("ty", e.ty)
                .put("effect", effect.toDouble()).put("judged", judged).put("field", e.field)
            CrRecorder.notePlaySeen(ctx, line.toString())
        } catch (_: Throwable) { }
    }

    private fun endBattle(v: CrVision) {
        prev?.let { judge(it, now(), true) }
        inBattle = false
        pending = null
        prev = null
        resetSlots()
        v.reset()
    }

    /** The capture stopped: close the session and remove the on-screen mark. */
    fun stop() {
        prev?.let { judge(it, now(), true) }
        if (started) CrPlayMemory.addLearningTime(System.currentTimeMillis() - startedAtMs)
        started = false
        inBattle = false
        pending = null
        prev = null
        used.clear()
        CrTvNavigator.reset()
        lastBadge = ""
        AutoTouchService.setLearningBadge(false, "")
    }
}
