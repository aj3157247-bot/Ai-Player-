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

    private fun unitsOf(card: CrCard): List<CrUnit> =
        card.units.mapNotNull { name -> data.units.firstOrNull { it.name == name } }

    private data class DeckProfile(
        val cycle: Boolean,
        val beatdown: Boolean,
        val siege: Boolean,
        val bait: Boolean,
        val air: Boolean,
        val averageCost: Float,
        val knownCount: Int
    )

    /** Profile is rebuilt from cards actually seen this battle; no fixed player deck is assumed. */
    private fun profile(st: CrState): DeckProfile {
        val names = (st.ownDeckCards + st.hand.mapNotNull { it?.name } + listOfNotNull(st.next?.name)).toSet()
        val cards = names.mapNotNull { data.cards[it] }
        val avg = if (cards.isEmpty()) 4f else cards.map { it.cost }.average().toFloat()
        val has: (String) -> Boolean = { it in names }
        val siege = has("mortar") || has("x_bow")
        val bait = listOf("goblin_barrel", "skeleton_army", "goblin_gang", "princess", "rascals").count { has(it) } >= 2
        val air = has("lava_hound") || has("balloon") || has("electro_dragon") || has("lava_pup")
        val beatdown = listOf("golem", "giant", "electro_giant", "goblin_giant", "lava_hound").any { has(it) }
        val cycle = avg <= 3.15f && cards.size >= 4 && !beatdown && !siege
        return DeckProfile(cycle, beatdown, siege, bait, air, avg, cards.size)
    }

    private fun cardCanHitAir(card: CrCard): Boolean {
        if (isSpell(card)) return true
        val us = unitsOf(card)
        return us.isEmpty() || us.any { it.target.isBlank() || it.target == "all" || it.target == "air" || it.air }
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
            st.ready[i] && c != null && c.cost <= st.elixir
        }
        if (playable.isEmpty()) return null
        val dbl = st.overtime || (st.timeLeft in 0..60)
        val enemies = st.enemies
        val threats = enemies.filter { it.ty <= 16 }
        val deck = profile(st)
        val opponentCards = st.opponentCards.toSet()
        val opponentAirThreat = opponentCards.any { it in setOf("lava_hound", "balloon", "lava_pup", "phoenix") }
        val opponentHeavyThreat = opponentCards.any { it in tanks || it in setOf("goblin_giant", "royal_giant") }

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
                    val cardUnits = unitsOf(c)
                    val hitsAir = cardCanHitAir(c)
                    if (air && !hitsAir) continue
                    var score = 10f - Math.abs(c.cost - desired)
                    if (c.name in tanks) score -= 4f
                    if (cardUnits.any { it.building } && !air) score += if (target.unit.name in winCons) 4f else 1.5f
                    if (air && cardUnits.any { it.target == "air" || it.target == "all" }) score += 2f
                    if (!air && cardUnits.any { it.target == "ground" }) score += 1f
                    // When their revealed deck contains an air/heavy win condition, value the matching
                    // defensive answer more highly without assuming the opponent has a fixed archetype.
                    if (opponentAirThreat && cardCanHitAir(c)) score += 0.8f
                    if (opponentHeavyThreat && cardUnits.any { it.building }) score += 0.8f
                    // Cheap cycle decks should retain a low-cost answer when the threat is not immediate.
                    if (deck.cycle && c.cost <= 3) score += 1.2f
                    if (deck.beatdown && c.cost >= 4 && cardUnits.any { it.building }) score += 0.8f
                    val tile: IntArray = if (cardUnits.any { it.building }) {
                        intArrayOf(if (leftLane) 8 else 9, 10)
                    } else {
                        val ranged = cardUnits.any { it.target == "all" || it.target == "air" } && c.cost <= 5 && c.name !in tanks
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
        // Different player decks require different pacing; thresholds adapt to the cards seen this match.
        val baseNeed = when {
            deck.cycle -> 6
            deck.siege -> 7
            deck.beatdown -> 9
            deck.bait -> 7
            deck.air -> 8
            else -> 8
        }
        val needElixir = when {
            opening -> if (deck.beatdown) 8 else 6
            dbl -> (baseNeed - 1).coerceAtLeast(5)
            else -> baseNeed
        }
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
                    if (c.name in winCons && !isSpell(c) && !c.anywhere) {
                        val score = (if (deck.cycle) 5 - c.cost else c.cost) +
                            (if (deck.beatdown && c.name in tanks) 2 else 0)
                        val oldScore = if (pick < 0) Int.MIN_VALUE else {
                            val old = st.hand[pick]!!
                            (if (deck.cycle) 5 - old.cost else old.cost) +
                                (if (deck.beatdown && old.name in tanks) 2 else 0)
                        }
                        if (pick < 0 || score > oldScore) pick = i
                    }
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
                    val candidateScore = (if (deck.cycle) 4 - c.cost else c.cost) +
                        (if (c.name in winCons) -3 else 0)
                    val currentScore = if (support < 0) Int.MIN_VALUE else
                        (if (deck.cycle) 4 - st.hand[support]!!.cost else st.hand[support]!!.cost) +
                        (if (st.hand[support]!!.name in winCons) -3 else 0)
                    if (support < 0 || candidateScore > currentScore) support = i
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
