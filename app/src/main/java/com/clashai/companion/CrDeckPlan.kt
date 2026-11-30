package com.aiplayer.companion

/**
 * A plan written for one deck: Electro Giant (evolves after 1 use), Bowler (hero), Baby Dragon (evolves after
 * 2 uses), Goblin Hut, Barbarian Barrel, Tornado, Lightning and Witch / Mother Witch (the 8th card).
 *
 * It is used only while the cards in hand belong to this deck (see [matches]); with any other deck the bot
 * keeps using the general brain. It reads the same state as the brain (enemy units, elixir, towers, the
 * opponent's cards seen so far) and answers three questions:
 *   1. defence: which card of THIS deck counters what is attacking, and where to put it;
 *   2. attack: start a push with Electro Giant behind the tower, then add support behind it and use the
 *      spells (Tornado, Lightning, Barrel) when the push meets defenders;
 *   3. elixir: keep a reserve when the opponent is known to own fast cards, punish when the opponent is low.
 */
object CrDeckPlan {
    private val deck = setOf(
        "electro_giant", "bowler", "baby_dragon", "goblin_hut",
        "barbarian_barrel", "tornado", "lightning", "witch", "mother_witch"
    )
    private val tanks = setOf(
        "giant", "golem", "royal_giant", "lava_hound", "pekka", "mega_knight", "electro_giant",
        "goblin_giant", "giant_skeleton", "elixir_golem_large", "rune_giant", "goblin_machine"
    )
    private val fast = setOf(
        "hog", "hog_rider", "royal_hog", "ram_rider", "battle_ram", "wall_breaker", "miner",
        "goblin_drill", "skeleton_barrel", "balloon", "bandit", "boss_bandit", "prince", "dark_prince"
    )
    private val swarm = setOf(
        "skeleton", "bat", "goblin", "spear_goblin", "minion", "barbarian", "ice_spirit",
        "fire_spirit", "electro_spirit", "heal_spirit", "zappy"
    )
    private val ranged = setOf(
        "archer", "musketeer", "wizard", "princess", "dart_goblin", "firecracker", "hunter", "magic_archer",
        "electro_wizard", "ice_wizard", "witch", "night_witch", "mother_witch", "executioner", "bomber",
        "flying_machine", "baby_dragon", "inferno_dragon", "electro_dragon", "archer_queen", "fisherman"
    )
    // Opponent cards (card names) that tell us what to keep an answer for.
    private val fastCards = setOf(
        "hog_rider", "balloon", "ram_rider", "battle_ram", "royal_hogs", "miner", "goblin_drill",
        "skeleton_barrel", "wall_breakers", "goblin_barrel", "bandit", "prince", "dark_prince"
    )
    private val airCards = setOf(
        "balloon", "minions", "minion_horde", "lava_hound", "inferno_dragon", "electro_dragon", "baby_dragon",
        "phoenix", "bats", "mega_minion", "skeleton_dragons", "flying_machine", "minion"
    )

    private val ownTowerTiles: Set<Int> = run {
        val s = HashSet<Int>()
        for (r in listOf(intArrayOf(2, 5, 4, 7), intArrayOf(13, 5, 15, 7), intArrayOf(7, 1, 10, 4))) {
            for (x in r[0]..r[2]) for (y in r[1]..r[3]) s.add(y * 18 + x)
        }
        s
    }

    private var lastLeft = false

    private class Cluster(val cx: Int, val cy: Int, val value: Int, val count: Int)

    /** True while the hand shows this deck's cards (and not the cards of another deck). */
    fun matches(st: CrState): Boolean {
        var inDeck = 0
        var outDeck = 0
        for (c in st.hand) {
            if (c == null) continue
            if (c.name in deck) inDeck++ else outDeck++
        }
        var seenOut = 0
        for (n in st.ownDeck) if (n !in deck) seenOut++
        return seenOut < 2 && (inDeck >= 3 || (inDeck >= 2 && outDeck == 0))
    }

    fun choose(st: CrState, enemyElixir: Float): CrPlay? {
        if (st.elixir < 0) return null
        val playable = ArrayList<Int>()
        for (i in 0..3) {
            val c = st.hand[i] ?: continue
            if (st.ready[i] && c.cost >= 0 && c.cost <= st.elixir && c.name in deck) playable.add(i)
        }
        if (playable.isEmpty()) return null
        val dbl = st.overtime || st.timeLeft in 0..60
        val threats = st.enemies.filter { !it.unit.building && (it.ty <= 16 || (it.ty <= 22 && it.unit.name in fast)) }
        if (threats.isNotEmpty()) {
            val d = defend(st, playable, threats)
            if (d != null) return d
            // Something serious is close but nothing good can be played yet: keep the elixir for the next card.
            val serious = threats.any { it.ty <= 14 && weight(it) >= 2 }
            if (serious && st.elixir < 9) return null
        }
        return attack(st, playable, enemyElixir, dbl, threats.isNotEmpty())
    }

    // ------------------------------------------------------------------ helpers

    private fun weight(d: CrDet): Int = when {
        d.unit.name in fast -> 4
        d.unit.name in tanks -> 3
        d.unit.name in swarm -> 1
        else -> 2
    }

    private fun dist(ax: Int, ay: Int, bx: Int, by: Int): Float =
        Math.hypot((ax - bx).toDouble(), (ay - by).toDouble()).toFloat()

    private fun bestCluster(us: List<CrDet>, radius: Float, w: (CrDet) -> Int): Cluster? {
        var best: Cluster? = null
        for (a in us) {
            var v = 0
            var n = 0
            var sx = 0
            var sy = 0
            for (o in us) {
                if (dist(a.tx, a.ty, o.tx, o.ty) <= radius) {
                    v += w(o)
                    n++
                    sx += o.tx
                    sy += o.ty
                }
            }
            if (n == 0) continue
            val cur = best
            if (cur == null || v > cur.value) best = Cluster(sx / n, sy / n, v, n)
        }
        return best
    }

    private fun placeable(x: Int, y: Int): Boolean {
        if (x !in 0..17 || y !in 0..14) return false
        if (y == 0 && x !in 6..11) return false
        return (y * 18 + x) !in ownTowerTiles
    }

    private fun nearestPlaceable(x: Int, y: Int): IntArray? {
        var best: IntArray? = null
        var bd = Int.MAX_VALUE
        for (yy in 0..14) for (xx in 0..17) {
            if (!placeable(xx, yy)) continue
            val d = (xx - x) * (xx - x) + (yy - y) * (yy - y)
            if (d < bd) {
                bd = d
                best = intArrayOf(xx, yy)
            }
        }
        return best
    }

    private fun place(i: Int, tx: Int, ty: Int, note: String): CrPlay? {
        val p = nearestPlaceable(tx, ty) ?: return null
        return CrPlay(i, p[0], p[1], note)
    }

    // ------------------------------------------------------------------ defence

    private fun defend(st: CrState, playable: List<Int>, threats: List<CrDet>): CrPlay? {
        var left = 0
        var right = 0
        for (t in threats) {
            if (t.tx < 9) left += weight(t) else right += weight(t)
        }
        val closestAll = threats.minByOrNull { it.ty } ?: return null
        val leftLane = if (left == right) closestAll.tx < 9 else left > right
        var lane = threats.filter { (it.tx < 9) == leftLane }
        if (lane.isEmpty()) lane = threats
        val target = lane.minByOrNull { it.ty } ?: return null
        var value = 0
        for (t in lane) value += weight(t)
        if (!(value >= 2 || target.ty <= 13)) return null
        val groundFast = lane.any { !it.unit.air && it.unit.name in fast }
        val urgent = target.ty <= 14 || lane.any { it.unit.name in fast }
        if (!urgent && st.elixir < 9) return null

        val hasAir = lane.any { it.unit.air }
        val hasGround = lane.any { !it.unit.air }
        val airOnly = hasAir && !hasGround
        val airCount = lane.count { it.unit.air }
        val swarmUnits = lane.filter { !it.unit.air && it.unit.name in swarm }
        val groundSwarm = swarmUnits.size
        val hasTank = lane.any { it.unit.name in tanks }
        val swarmClump = bestCluster(swarmUnits, 2.0f) { 1 }
        val anyClump = bestCluster(lane, 2.5f) { 1 }
        val bigGroup = bestCluster(lane, 3.5f) { weight(it) }
        val heavy = bestCluster(lane.filter { weight(it) >= 3 }, 3.5f) { 1 }
        val clumpCount = anyClump?.count ?: 0

        val sideX = if (leftLane) 5 else 12
        var best: CrPlay? = null
        var bestScore = 3.99f
        for (i in playable) {
            val c = st.hand[i] ?: continue
            val ev = st.handArt.getOrNull(i)?.endsWith("_ev1") == true
            var score = -100f
            var tx = sideX
            var ty = (target.ty - 4).coerceIn(7, 12)
            var spell = false
            when (c.name) {
                "bowler" -> if (hasGround) {
                    score = 7f
                    if (groundSwarm >= 3 || clumpCount >= 3) score += 2f
                    if (groundFast) score += 2f
                    if (hasAir) score -= 1f
                }
                "baby_dragon" -> {
                    score = 6f
                    if (hasAir) score += 3f
                    if (groundSwarm >= 3) score += 2f
                    if (hasTank && !hasAir) score -= 1f
                    if (ev) score += 1.5f
                }
                "witch", "mother_witch" -> {
                    score = 6f
                    if (groundSwarm >= 3 || airCount >= 3) score += 2f
                    if (hasAir) score += 1f
                    if (groundFast) score -= 1f
                }
                "goblin_hut" -> {
                    score = 5f
                    if (groundFast) score += 3f
                    if (hasTank) score += 2f
                    if (airOnly) score = 2f
                    tx = if (leftLane) 8 else 9
                    ty = (target.ty - 3).coerceIn(8, 12)
                }
                "barbarian_barrel" -> if (swarmClump != null && swarmClump.count >= 2) {
                    score = 5f + swarmClump.count
                    spell = true
                    tx = swarmClump.cx
                    ty = swarmClump.cy - 2
                }
                "tornado" -> if (bigGroup != null && bigGroup.count >= 4 && bigGroup.value >= 6) {
                    score = 4.5f
                    spell = true
                    tx = bigGroup.cx
                    ty = bigGroup.cy - 2
                }
                "lightning" -> if (heavy != null && heavy.count >= 2) {
                    score = 7f
                    spell = true
                    tx = heavy.cx
                    ty = heavy.cy - 2
                }
                else -> {}   // Electro Giant is never used to defend
            }
            if (score <= bestScore) continue
            val note = "دفاع " + c.name
            val p = if (spell) CrPlay(i, tx.coerceIn(0, 17), ty.coerceIn(0, 31), note) else place(i, tx, ty, note)
            if (p != null) {
                best = p
                bestScore = score
            }
        }
        return best
    }

    // ------------------------------------------------------------------ attack

    /** True: attack the left lane. Prefers the weaker tower, then the lane with fewer enemy defenders. */
    private fun attackLeft(st: CrState): Boolean {
        val lh = st.towers["left_enemy_princess"] ?: -1f
        val rh = st.towers["right_enemy_princess"] ?: -1f
        if (lh == 0f && rh != 0f) return true
        if (rh == 0f && lh != 0f) return false
        if (lh > 0f && rh > 0f && lh != rh) return lh < rh
        var l = 0
        var r = 0
        for (e in st.enemies) {
            if (e.ty < 16) continue
            if (e.tx < 9) l += weight(e) else r += weight(e)
        }
        if (l != r) return l < r
        lastLeft = !lastLeft
        return lastLeft
    }

    private fun attack(st: CrState, playable: List<Int>, enemyElixir: Float, dbl: Boolean, underThreat: Boolean): CrPlay? {
        val idx = HashMap<String, Int>()
        for (i in playable) idx[st.hand[i]!!.name] = i
        val witchIdx = idx["mother_witch"] ?: idx["witch"]
        val opp = st.opponentCards
        val oppFast = opp.any { it in fastCards }
        val oppAir = opp.any { it in airCards }

        var front: CrDet? = null
        for (a in st.allies) {
            if (a.unit.name != "electro_giant" && a.unit.name != "bowler") continue
            if (a.ty < 2) continue
            val cur = front
            if (cur == null || a.ty > cur.ty) front = a
        }
        val f = front

        if (f == null) {
            // No push yet: start one behind the tower. Keep a reserve when the opponent owns fast cards.
            val left = attackLeft(st)
            val laneX = if (left) 3 else 14
            val reserve = if (!dbl && oppFast && enemyElixir > 4f) 3 else 0
            val eg = idx["electro_giant"]
            if (eg != null && st.elixir >= 7 + reserve && (!underThreat || st.elixir >= 9)) {
                val p = place(eg, laneX, 3, "حمله electro_giant")
                if (p != null) return p
            }
            val bw = idx["bowler"]
            if (bw != null && st.elixir >= 8 + reserve && (!underThreat || st.elixir >= 9)) {
                val p = place(bw, laneX, 4, "حمله bowler")
                if (p != null) return p
            }
            if (st.elixir >= 9) {
                val bd = idx["baby_dragon"]
                if (bd != null && (!oppAir || st.elixir >= 10)) {
                    val p = place(bd, laneX, 5, "حمله baby_dragon")
                    if (p != null) return p
                }
                if (witchIdx != null) {
                    val p = place(witchIdx, laneX, 5, "حمله " + st.hand[witchIdx]!!.name)
                    if (p != null) return p
                }
                val hut = idx["goblin_hut"]
                if (hut != null) {
                    val p = place(hut, if (left) 4 else 13, 12, "حمله goblin_hut")
                    if (p != null) return p
                }
            }
            return overflow(st, idx, left)
        }

        // A push is under way (Electro Giant or Bowler in front).
        val fl = f.tx < 9
        val defenders = st.enemies.filter { it.ty >= 15 }
        if (f.ty >= 15 && defenders.isNotEmpty()) {
            val near = defenders.filter { dist(it.tx, it.ty, f.tx, f.ty) <= 9f }
            val lightning = idx["lightning"]
            if (lightning != null && st.elixir >= 6) {
                val cl = bestCluster(near, 3.5f) { if (it.unit.building || it.unit.name in ranged) 3 else 1 }
                if (cl != null && cl.value >= 5) {
                    return CrPlay(lightning, cl.cx.coerceIn(0, 17), (cl.cy - 2).coerceIn(0, 31), "حمله lightning x" + cl.value)
                }
            }
            val tornado = idx["tornado"]
            if (tornado != null) {
                val cl = bestCluster(near.filter { !it.unit.building }, 4.0f) { 1 }
                if (cl != null && cl.count >= 2) {
                    return CrPlay(tornado, cl.cx.coerceIn(0, 17), (cl.cy - 2).coerceIn(0, 31), "حمله tornado x" + cl.count)
                }
            }
            val barrel = idx["barbarian_barrel"]
            if (barrel != null) {
                val sw = near.filter { !it.unit.air && it.unit.name in swarm }
                val cl = bestCluster(sw, 2.0f) { 1 }
                if (cl != null && cl.count >= 3) {
                    return CrPlay(barrel, cl.cx.coerceIn(0, 17), (cl.cy - 2).coerceIn(0, 31), "حمله barbarian_barrel x" + cl.count)
                }
            }
        }
        if (f.ty in 4..17) {
            var supporters = 0
            for (a in st.allies) {
                if (a === f) continue
                if ((a.tx < 9) != fl) continue
                val n = a.unit.name
                if (n == "witch" || n == "mother_witch" || n == "baby_dragon" || n == "bowler" || n == "electro_giant") supporters++
            }
            if (supporters < 2) {
                val sy = (f.ty - 3).coerceIn(2, 13)
                val sx = f.tx.coerceIn(1, 16)
                val order = ArrayList<Int>()
                if (witchIdx != null) order.add(witchIdx)
                if (f.unit.name != "bowler") idx["bowler"]?.let { order.add(it) }
                if (!oppAir || st.elixir >= 9) idx["baby_dragon"]?.let { order.add(it) }
                for (i in order) {
                    val p = place(i, sx, sy, "پشتیبان " + st.hand[i]!!.name)
                    if (p != null) return p
                }
            }
        }
        return overflow(st, idx, fl)
    }

    /** At full elixir never stay idle: the most expensive troop goes behind the tower, else a Barrel on the tower. */
    private fun overflow(st: CrState, idx: Map<String, Int>, left: Boolean): CrPlay? {
        if (st.elixir < 10) return null
        val laneX = if (left) 3 else 14
        var pick = -1
        for ((_, i) in idx) {
            val c = st.hand[i] ?: continue
            if (c.anywhere) continue
            if (pick < 0 || c.cost > (st.hand[pick]?.cost ?: -1)) pick = i
        }
        if (pick >= 0) {
            val p = place(pick, laneX, 5, "حمله " + st.hand[pick]!!.name)
            if (p != null) return p
        }
        val barrel = idx["barbarian_barrel"]
        if (barrel != null) return CrPlay(barrel, laneX, 24, "حمله barbarian_barrel")
        return null
    }
}
