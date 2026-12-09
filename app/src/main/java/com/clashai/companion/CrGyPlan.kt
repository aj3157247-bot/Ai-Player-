package com.aiplayer.companion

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
            if (!inDanger && (oppLow || st.elixir >= 9)) {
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
            lastWhy = "graveyard: وقتش نیست (دشمن ${"%.1f".format(enemyElixir)} اکسیر)"
        }
        return null
    }

    private class Spot(val x: Int, val y: Int, val kind: String, val detail: String)

    private fun poisonSpot(st: CrState, foes: List<CrDet>, now: Long): Spot? {
        if (foes.isEmpty()) return null
        // 1) Right after our Graveyard: poison the defenders that run at the skeletons.
        if (now - lastGraveyardAt in 1200L..9000L) {
            val near = foes.filter { it.ty >= 17 && Math.abs(it.tx - lastGraveyardX) <= 6 }
            val w = near.sumOf { weight(it).toDouble() }
            // Do not spend four elixir on a single defender. A Graveyard follow-up needs
            // at least two confidently detected troops and a meaningful combined value.
            if (near.size >= 2 && w >= 3.0) {
                val cx = Math.round(near.map { it.tx }.average()).toInt().coerceIn(0, 17)
                val cy = Math.round(near.map { it.ty }.average()).toInt().coerceIn(17, 30)
                return Spot(cx, cy, "مدافعان گریوریارد", "%.1f".format(w))
            }
        }
        // 2) Troops walking toward our tower: cast ahead of them (toward us) so they walk into it and stay inside.
        val walking = foes.filter { it.ty <= 22 }
        var best: Spot? = null
        var bestW = 0.0
        for (u in walking) {
            val ay = if (u.ty <= 6) u.ty else (u.ty - 2)
            val ax = u.tx
            val inside = walking.filter {
                val dx = (it.tx - ax).toDouble(); val dy = (it.ty - ay).toDouble()
                dx * dx + dy * dy <= 3.3 * 3.3
            }
            val w = inside.sumOf { weight(it).toDouble() }
            // Poison is a 4-elixir spell: require a real cluster, not one high-weight
            // detection or a lone troop. This also reduces casts caused by duplicate/noisy detections.
            if (inside.size >= 2 && w > bestW) {
                bestW = w
                best = Spot(ax.coerceIn(0, 17), ay.coerceIn(1, 30), "جلوی نیروی دشمن", "%.1f".format(w))
            }
        }
        // Worth four elixir only when it hits about four elixir of troops (a swarm, or a support behind a tank).
        return if (best != null && bestW >= 4.0) best else null
    }
}
