package com.aiplayer.companion

class CrPlay(val handIndex: Int, val tx: Int, val ty: Int, val note: String)

/**
 * Chooses what to play from the exact state read by CrVision. Built on the ideas of the Windows project's scoring
 * actions (defend behind the tower, bridge push at full elixir, spells on groups, a card behind the king), but it
 * works for any card, using each card's cost and units, and it reads the enemy units on the field.
 */
class CrPolicy(private val data: CrData) {
    private val rnd = java.util.Random()

    private val tanks = setOf(
        "giant", "golem", "royal_giant", "lava_hound", "pekka", "mega_knight", "electro_giant",
        "goblin_giant", "giant_skeleton", "elixir_golem", "rune_giant"
    )
    private val winCons = tanks + setOf("hog_rider", "balloon", "ram_rider", "battle_ram", "royal_hogs", "prince", "dark_prince", "miner")
    private val swarm = setOf(
        "skeleton", "bat", "goblin", "spear_goblin", "ice_spirit", "fire_spirit", "electro_spirit",
        "wall_breaker", "minion", "heal_spirit", "bomber", "barbarian"
    )
    private val spellRadius = mapOf(
        "zap" to 2.5f, "arrows" to 4f, "fireball" to 2.5f, "the_log" to 2f, "poison" to 3.5f, "rocket" to 2f,
        "lightning" to 3.5f, "tornado" to 4f, "giant_snowball" to 2.5f, "barbarian_barrel" to 2f,
        "freeze" to 3.5f, "earthquake" to 3f
    )
    private val spellMin = mapOf(
        "zap" to 4, "arrows" to 5, "fireball" to 6, "the_log" to 4, "poison" to 6, "rocket" to 8,
        "lightning" to 7, "tornado" to 5, "giant_snowball" to 4, "barbarian_barrel" to 4, "freeze" to 6, "earthquake" to 6
    )

    private val allyTowerTiles: Set<Int>
    init {
        val s = HashSet<Int>()
        for (r in listOf(intArrayOf(2, 5, 4, 7), intArrayOf(13, 5, 15, 7), intArrayOf(7, 1, 10, 4))) {
            for (x in r[0]..r[2]) for (y in r[1]..r[3]) s.add(y * 18 + x)
        }
        allyTowerTiles = s
    }

    private fun placeable(x: Int, y: Int): Boolean {
        if (x !in 0..17 || y !in 0..14) return false
        if (y == 0 && x !in 6..11) return false
        return (y * 18 + x) !in allyTowerTiles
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

    private fun unitOf(card: CrCard): CrUnit? {
        val n = card.units.firstOrNull() ?: return null
        return data.units.firstOrNull { it.name == n }
    }

    private fun weight(d: CrDet): Int = when {
        d.unit.name in tanks -> 3
        d.unit.name in swarm -> 1
        else -> 2
    }

    private fun isSpell(c: CrCard) = c.anywhere && c.name in spellRadius

    fun choose(st: CrState): CrPlay? {
        val playable = (0..3).filter { i ->
            val c = st.hand[i]
            st.ready[i] && c != null && c.cost <= st.elixir && !CrActions.covered(c.name)
        }
        if (playable.isEmpty()) return null
        val dbl = st.overtime || (st.timeLeft in 0..60)
        val enemies = st.enemies
        val threats = enemies.filter { it.ty <= 16 }

        // 1. A spell that hits enough enemy units.
        var bestSpell: CrPlay? = null
        var bestSpellScore = 0f
        for (i in playable) {
            val c = st.hand[i]!!
            if (!isSpell(c)) continue
            val radius = spellRadius[c.name] ?: continue
            val min = spellMin[c.name] ?: 5
            for (e in enemies) {
                val cx = e.tx
                val cy = (e.ty - 2).coerceIn(0, 31)
                var v = 0
                for (o in enemies) {
                    val dx = (o.tx - cx).toFloat()
                    val dy = (o.ty - cy - 2).toFloat()
                    if (Math.hypot(dx.toDouble(), dy.toDouble()) <= radius) v += weight(o)
                }
                val score = v.toFloat() / c.cost
                if (v >= min && score > bestSpellScore) {
                    bestSpellScore = score
                    bestSpell = CrPlay(i, cx.coerceIn(0, 17), cy, c.name + " x" + v)
                }
            }
        }
        if (bestSpell != null) return bestSpell

        // 2. Defend.
        if (threats.isNotEmpty()) {
            var value = 0
            var left = 0
            var right = 0
            var air = false
            for (t in threats) {
                value += weight(t)
                if (t.tx < 9) left += weight(t) else right += weight(t)
                if (t.unit.air) air = true
            }
            val closest = threats.minByOrNull { it.ty }!!
            val leftLane = if (left == right) closest.tx < 9 else left > right
            val laneThreat = threats.filter { (it.tx < 9) == leftLane }
            val target = laneThreat.minByOrNull { it.ty } ?: closest
            val needs = value >= 2 || closest.ty <= 11 || st.elixir >= 8
            if (needs) {
                val desired = (value * 1.5f).coerceIn(2f, 6f)
                var best: CrPlay? = null
                var bestScore = -100f
                for (i in playable) {
                    val c = st.hand[i]!!
                    if (isSpell(c) || c.anywhere) continue
                    val u = unitOf(c)
                    val hitsAir = u == null || u.target == "all" || u.target == "air" || u.target == ""
                    if (air && !hitsAir && u != null && !u.building) continue
                    if (air && u != null && u.building && !hitsAir) continue
                    var score = 10f - Math.abs(c.cost - desired)
                    if (c.name in tanks) score -= 4f
                    if (u != null && u.building && !air) score += 1f
                    val tile: IntArray = if (u != null && u.building) {
                        intArrayOf(if (leftLane) 8 else 9, 10)
                    } else {
                        val ranged = u != null && (u.target == "all" || u.target == "air") && c.cost <= 5 && c.name !in tanks
                        val y = if (ranged) 8 else (target.ty - 2).coerceIn(9, 12)
                        intArrayOf(if (leftLane) 5 else 12, y)
                    }
                    val p = nearestPlaceable(tile[0], tile[1]) ?: continue
                    if (score > bestScore) {
                        bestScore = score
                        best = CrPlay(i, p[0], p[1], "دفاع " + c.name)
                    }
                }
                if (best != null) return best
            }
        }

        // 3. Built-in card-specific actions are considered only after the threat-aware
        // spell and defence passes above, so a scripted attack cannot pre-empt an urgent defence.
        val builtin = CrActions.choose(st, rnd)
        if (builtin != null) return builtin

        // 4. Attack or save elixir.
        val opening = st.timeLeft >= 160 && st.allies.isEmpty()
        val needElixir = if (opening) 7 else if (dbl) 7 else 9
        val lh = st.towers["left_enemy_princess"] ?: -1f
        val rh = st.towers["right_enemy_princess"] ?: -1f
        val leftWeak = when {
            lh == 0f -> false
            rh == 0f -> true
            lh >= 0f && rh >= 0f && lh != rh -> lh < rh
            else -> rnd.nextBoolean()
        }
        val laneX = if (leftWeak) 3 else 14

        if (st.elixir >= needElixir) {
            if (!opening) {
                // A win condition at the bridge on the side of the weaker tower.
                var pick = -1
                for (i in playable) {
                    val c = st.hand[i]!!
                    if (c.name in winCons && !isSpell(c) && !c.anywhere && (pick < 0 || c.cost > st.hand[pick]!!.cost)) pick = i
                }
                if (pick >= 0) {
                    val p = nearestPlaceable(laneX, 14)
                    if (p != null) return CrPlay(pick, p[0], p[1], "حمله " + st.hand[pick]!!.name)
                }
                // Barrel and similar cards go on the tower itself.
                for (i in playable) {
                    val c = st.hand[i]!!
                    if ((c.name == "goblin_barrel" || c.name == "goblin_drill") && st.elixir >= c.cost + 2) {
                        return CrPlay(i, laneX, 25, c.name)
                    }
                }
                // Support behind our own front unit in that lane, else a troop at the bridge.
                val front = st.allies.filter { (it.tx < 9) == leftWeak && it.ty in 4..16 }.maxByOrNull { it.ty }
                var support = -1
                for (i in playable) {
                    val c = st.hand[i]!!
                    if (isSpell(c) || c.anywhere) continue
                    if (c.name in winCons) continue
                    if (support < 0 || c.cost > st.hand[support]!!.cost) support = i
                }
                if (support >= 0 && front != null) {
                    val p = nearestPlaceable(laneX, (front.ty - 3).coerceIn(2, 13))
                    if (p != null) return CrPlay(support, p[0], p[1], "پشتیبان " + st.hand[support]!!.name)
                }
            }
            // Never waste elixir: the cheapest troop behind the king, on the side of the nearest enemy.
            if (st.elixir >= 10 || opening) {
                var cheap = -1
                for (i in playable) {
                    val c = st.hand[i]!!
                    if (isSpell(c) || c.anywhere) continue
                    if (cheap < 0 || c.cost < st.hand[cheap]!!.cost) cheap = i
                }
                if (cheap >= 0) {
                    val nearest = enemies.minByOrNull { Math.hypot((it.tx - 9).toDouble(), (it.ty).toDouble()) }
                    val kx = if (nearest != null && nearest.tx >= 9) 9 else 8
                    val p = nearestPlaceable(kx, 0)
                    if (p != null) return CrPlay(cheap, p[0], p[1], "پشت شاه " + st.hand[cheap]!!.name)
                }
            }
        }
        return null
    }
}
