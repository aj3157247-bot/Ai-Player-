package com.aiplayer.companion

import kotlin.math.roundToInt

/**
 * Rules for the Graveyard / Poison deck (Graveyard, Poison, Knight, Barbarian Barrel, Skeletons, Furnace,
 * Ice Wizard, Goblin Hut). Only Graveyard and Poison are decided here, because where and when they are cast decides
 * almost everything; every other card is left to the general brain.
 *
 * Sources (Supercell balance notes June and December 2026, Graveyard and Poison guides): Graveyard has 12 Skeletons
 * and spawns them over a 4 tile circle; it is best cast about 2 tiles out from the Princess Tower's centre toward the
 * arena edge, which keeps the skeletons away from the other Princess Tower and from the King. Poison has a 3.5 tile
 * radius and lasts 8 seconds, so it is cast AHEAD of troops that are walking toward us, so they stay inside it.
 */
object CrGyPlan {
    private val deck = setOf(
        "graveyard", "poison", "knight", "barbarian_barrel", "skeletons", "furnace", "ice_wizard", "goblin_hut"
    )
    /** Cards the general brain must not play while this plan is active. */
    val reserved: Set<String> = setOf("graveyard", "poison")
    @Volatile var lastWhy = ""

    private var lastGraveyardAt = 0L
    private var lastGraveyardX = 0
    private var lastSide = 1
    private var lastPoisonAt = 0L

    private val support = setOf(
        "musketeer", "wizard", "witch", "night_witch", "mother_witch", "archer", "archers", "electro_wizard", "princess",
        "dart_goblin", "firecracker", "flying_machine", "baby_dragon", "minion", "minions", "mega_minion", "skeleton",
        "skeletons", "goblin", "goblins", "spear_goblin", "bats", "bat", "ice_wizard", "hunter", "bomber", "fire_spirit",
        "ice_spirit", "electro_spirit", "skeleton_dragon", "valkyrie"
    )
    private val heavy = setOf(
        "golem", "pekka", "mega_knight", "electro_giant", "giant", "royal_giant", "goblin_giant", "giant_skeleton",
        "lava_hound", "rune_giant", "bowler", "prince", "dark_prince", "executioner", "inferno_dragon"
    )

    fun reset() { lastGraveyardAt = 0L; lastPoisonAt = 0L }

    fun matches(st: CrState): Boolean {
        var inDeck = 0
        var outDeck = 0
        for (c in st.hand) { if (c == null) continue; if (c.name in deck) inDeck++ else outDeck++ }
        var seenOut = 0
        for (n in st.ownDeck) if (n !in deck) seenOut++
        return seenOut < 2 && (inDeck >= 3 || (inDeck >= 2 && outDeck == 0))
    }

    private fun weight(d: CrDet): Float = when {
        d.unit.building -> 0f
        d.unit.name in heavy -> 3f
        d.unit.name in support -> 1.5f
        else -> 1f
    }

    private fun handIndex(st: CrState, name: String): Int {
        for (i in 0..3) {
            val c = st.hand[i] ?: continue
            if (c.name == name && st.ready[i] && c.cost <= st.elixir) return i
        }
        return -1
    }

    fun choose(st: CrState, enemyElixir: Float): CrPlay? {
        lastWhy = ""
        val now = System.currentTimeMillis()
        val dbl = st.overtime || (st.timeLeft in 0..60)
        // Ignore buildings and very weak visual guesses: Poison must be based on real troop evidence.
        val foes = st.enemies.filter { !it.unit.building && it.conf >= 0.35f }

        // Poison first: it answers something that is happening now.
        val pi = handIndex(st, "poison")
        if (pi >= 0 && now - lastPoisonAt > 3500L) {
            val p = poisonSpot(st, foes, now)
            if (p != null) {
                lastPoisonAt = now
                return CrPlay(pi, p.x, p.y, "قاعدهٔ دک: poison ${p.kind} (${p.detail})")
            }
        }

        // Graveyard: only on a quiet board, when they cannot answer it well, and not twice in a row too soon.
        val gi = handIndex(st, "graveyard")
        if (gi >= 0 && now - lastGraveyardAt > 22_000L) {
            val inDanger = foes.any { it.ty <= 14 }
            val oppLow = enemyElixir <= 5.0f || (dbl && enemyElixir <= 6.5f)
            // Recorded game: Graveyard at 0:17 (elixir 6, the opponent still at its starting 5) left the bot at 1 elixir, and
            // the first enemy push then took a princess tower. So: not in the first 45 seconds (the opponent's elixir guess is
            // just its starting value then), and with at least 7 elixir (2 left for Poison or Skeletons), 6 when the opponent is
            // nearly empty.
            val elapsed = if (st.overtime) 200 else if (st.timeLeft >= 0) 180 - st.timeLeft else 90
            val early = elapsed < 45 && st.elixir < 10
            val enough = st.elixir >= 7 || (enemyElixir <= 3.0f && st.elixir >= 6)
            if (early) lastWhy = "graveyard: هنوز زود است (۴۵ ثانیهٔ اول)"
            else if (!enough) lastWhy = "graveyard: اکسیر کم (${st.elixir}؛ حداقل ۷)"
            if (!early && enough && !inDanger && (oppLow || st.elixir >= 9)) {
                val left = st.towers["left_enemy_princess"] ?: -1f
                val right = st.towers["right_enemy_princess"] ?: -1f
                val side = when {
                    left == 0f && right == 0f -> 0
                    left == 0f -> 1
                    right == 0f -> -1
                    left >= 0f && right >= 0f && left != right -> if (left < right) -1 else 1
                    else -> -lastSide
                }
                if (side != 0) {
                    // About 2 tiles out from the tower centre, toward the arena edge, level with the tower.
                    val tx = if (side < 0) 1 else 16
                    lastGraveyardAt = now
                    lastGraveyardX = tx
                    lastSide = side
                    return CrPlay(gi, tx, 25, "قاعدهٔ دک: graveyard کنار تاور ${if (side < 0) "چپ" else "راست"} حریف")
                }
            }
            if (lastWhy.isEmpty()) lastWhy = "graveyard: وقتش نیست (دشمن ${"%.1f".format(enemyElixir)} اکسیر)"
        }
        return null
    }

    private class Spot(val x: Int, val y: Int, val kind: String, val detail: String)

    /** Match a detection to a repeated enemy track; velocity is measured in arena tiles/second. */
    private fun trackFor(st: CrState, d: CrDet): CrTrackInfo? = st.tracks.asSequence()
        .filter { !it.ally && it.unit == d.unit.name && it.hits >= 2 }
        .map { it to Math.hypot(it.x - d.tx, it.y - d.ty) }
        .filter { it.second <= 2.25 }
        .minByOrNull { it.second }?.first

    /** Predict where a moving troop will be when Poison's first useful damage ticks land. */
    private fun poisonAim(st: CrState, d: CrDet): Pair<Double, Double> {
        val tr = trackFor(st, d) ?: return d.tx.toDouble() to d.ty.toDouble()
        val speed = Math.hypot(tr.vx, tr.vy)
        // Stationary troops are targeted at their actual position, not an arbitrary offset.
        if (speed < 0.22) return tr.x to tr.y
        // Lead in the measured direction (including sideways/diagonal movement), but avoid over-leading.
        val horizon = when {
            speed >= 2.2 -> 1.15
            speed >= 1.0 -> 1.30
            else -> 1.45
        }
        val vx = tr.vx.coerceIn(-3.5, 3.5)
        val vy = tr.vy.coerceIn(-3.5, 3.5)
        return (tr.x + vx * horizon).coerceIn(0.0, 17.0) to
            (tr.y + vy * horizon).coerceIn(0.0, 31.0)
    }

    private data class PoisonTarget(val det: CrDet, val x: Double, val y: Double, val weight: Double)

    private fun poisonSpot(st: CrState, foes: List<CrDet>, now: Long): Spot? {
        if (foes.isEmpty()) return null
        val targets = foes.map { d ->
            val p = poisonAim(st, d)
            PoisonTarget(d, p.first, p.second, weight(d).toDouble())
        }

        // After Graveyard, centre Poison on the defenders' predicted positions.
        if (now - lastGraveyardAt in 1200L..9000L) {
            val near = targets.filter { it.det.ty >= 17 && Math.abs(it.det.tx - lastGraveyardX) <= 6 }
            val w = near.sumOf { it.weight }
            if (near.size >= 2 && w >= 3.0) {
                val total = near.sumOf { it.weight }.coerceAtLeast(0.01)
                val cx = near.sumOf { it.x * it.weight } / total
                val cy = near.sumOf { it.y * it.weight } / total
                return Spot(cx.roundToInt().coerceIn(0, 17), cy.roundToInt().coerceIn(17, 31),
                    "مدافعان گریوریارد", "مرکز گروه با پیش‌بینی حرکت")
            }
        }

        // Find the densest cluster at predicted positions. Stationary groups stay centred exactly on them;
        // moving groups are led in their actual direction instead of using the old fixed y-2 offset.
        var best: List<PoisonTarget>? = null
        var bestW = 0.0
        for (anchor in targets) {
            val cluster = targets.filter {
                val dx = it.x - anchor.x
                val dy = it.y - anchor.y
                dx * dx + dy * dy <= 3.35 * 3.35
            }
            val w = cluster.sumOf { it.weight }
            if (cluster.size >= 2 && w > bestW) {
                bestW = w
                best = cluster
            }
        }
        val group = best ?: return null
        if (bestW < 4.0) return null // Do not spend four elixir on a weak/single target.

        val total = group.sumOf { it.weight }.coerceAtLeast(0.01)
        val cx = group.sumOf { it.x * it.weight } / total
        val cy = group.sumOf { it.y * it.weight } / total
        val moving = group.count { t -> trackFor(st, t.det)?.let { Math.hypot(it.vx, it.vy) >= 0.22 } == true }
        val stationary = group.size - moving
        val kind = if (moving > 0) "جلوی مسیر حرکت نیروها" else "دقیقاً مرکز نیروهای ساکن"
        val detail = "گروه ${group.size}؛ متحرک $moving؛ ساکن $stationary؛ ارزش ${"%.1f".format(bestW)}"
        return Spot(cx.roundToInt().coerceIn(0, 17), cy.roundToInt().coerceIn(1, 31), kind, detail)
    }
}
