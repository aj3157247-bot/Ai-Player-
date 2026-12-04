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
    private val fastThreats = setOf("wall_breaker", "hog", "hog_rider", "balloon", "ram_rider", "battle_ram", "royal_hog", "miner", "goblin_drill", "skeleton_barrel")
    private val slowTanks = setOf("golem", "lava_hound", "giant", "goblin_giant", "giant_skeleton", "electro_giant", "pekka", "rune_giant")
    private val winCons = tanks + setOf("hog_rider", "hog", "balloon", "ram_rider", "battle_ram", "royal_hogs", "royal_hog", "prince", "dark_prince", "miner", "wall_breakers", "goblin_drill", "goblin_barrel", "graveyard", "mortar", "x_bow", "skeleton_barrel")
    private val swarm = setOf(
        "skeleton", "bat", "goblin", "spear_goblin", "ice_spirit", "fire_spirit", "electro_spirit",
        "wall_breaker", "minion", "heal_spirit", "bomber", "barbarian"
    )
    private val spellRadius = mapOf(
        "zap" to 2.5f, "arrows" to 4f, "fireball" to 2.5f, "the_log" to 2f, "poison" to 3.5f, "rocket" to 2f,
        "lightning" to 3.5f, "tornado" to 4f, "giant_snowball" to 2.5f, "barbarian_barrel" to 2f,
        "freeze" to 3.5f, "earthquake" to 3f, "goblin_curse" to 3.5f, "vines" to 3f,
        "void" to 2.5f, "graveyard" to 4f, "clone" to 3f, "rage" to 3f
    )
    private val spellMin = mapOf(
        "zap" to 2, "arrows" to 3, "fireball" to 4, "the_log" to 2, "poison" to 4, "rocket" to 7,
        "lightning" to 5, "tornado" to 3, "giant_snowball" to 2, "barbarian_barrel" to 2, "freeze" to 3, "earthquake" to 3,
        "goblin_curse" to 3, "vines" to 2, "void" to 2, "graveyard" to 4, "clone" to 4, "rage" to 3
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
        d.unit.name in fastThreats -> 4
        d.unit.name in tanks -> 3
        d.unit.name in swarm -> 1
        else -> 2
    }

    private fun isSpell(c: CrCard) = c.anywhere && c.name in spellRadius

    private fun roleFor(note: String): String = when {
        note.contains("دفاع") -> "defense"
        note.contains("حمله") || note.contains("پشتیبان") -> "attack"
        else -> "cycle"
    }

    /**
     * [enemyElixir] is the estimate of the opponent's elixir (low: punish sooner). With [allowDefense] false the
     * defending is left to the tactical brain, which picks the counter by how the cards really fight.
     */
    fun choose(st: CrState, enemyElixir: Float = 5f, allowDefense: Boolean = true, opp: OppContext? = null): CrPlay? {
        val playable = (0..3).filter { i ->
            val c = st.hand[i]
            st.ready[i] && c != null && c.cost >= 0 && c.cost <= st.elixir
        }
        if (playable.isEmpty()) return null
        val enemies = st.enemies
        // Include fast building-target threats while they are still crossing the bridge;
        // waiting until they enter our half is too late for Wall Breakers and similar cards.
        val threats = enemies.filter {
            it.ty <= 16 || (it.ty <= 22 && (it.unit.name in fastThreats || it.unit.name == "goblin_drill"))
        }

        // 1. A spell that hits enough enemy units.
        var bestSpell: CrPlay? = null
        var bestSpellScore = 0f
        // Lightning and Rocket (6 elixir) are left to the tactical brain, which checks what they would really hit.
        val defensiveSpells = spellRadius.keys - setOf("graveyard", "clone", "rage", "lightning", "rocket")
        val spellTargets = if (threats.isNotEmpty()) threats else enemies
        for (i in playable) {
            val c = st.hand[i]!!
            if (!isSpell(c) || c.name !in defensiveSpells) continue
            val radius = spellRadius[c.name] ?: continue
            val min = spellMin[c.name] ?: 5
            for (e in spellTargets) {
                val cx = e.tx
                val cy = (e.ty - 2).coerceIn(0, 31)
                var v = 0
                var n = 0
                for (o in spellTargets) {
                    val dx = (o.tx - cx).toFloat()
                    val dy = (o.ty - cy - 2).toFloat()
                    if (Math.hypot(dx.toDouble(), dy.toDouble()) <= radius) {
                        v += weight(o)
                        n++
                    }
                }
                val score = (v.toFloat() / c.cost.coerceAtLeast(1)) * CrLearning.preference(c.name, "defense", st.ownDeck)
                // At least two units: a single Hog or Giant used to be enough to spend Arrows, Zap or Fireball.
                if (v >= min && n >= 2 && score > bestSpellScore) {
                    bestSpellScore = score
                    bestSpell = CrPlay(i, cx.coerceIn(0, 17), cy, c.name + " x" + v)
                }
            }
        }
        if (bestSpell != null) return bestSpell

        // 2. Defend.
        if (allowDefense && threats.isNotEmpty()) {
            var value = 0
            var left = 0
            var right = 0
            val hasAir = threats.any { it.unit.air }
            val hasGround = threats.any { !it.unit.air }
            for (t in threats) {
                value += weight(t)
                if (t.tx < 9) left += weight(t) else right += weight(t)
            }
            val closest = threats.minByOrNull { it.ty }!!
            val leftLane = if (left == right) closest.tx < 9 else left > right
            val laneThreat = threats.filter { (it.tx < 9) == leftLane }
            val target = laneThreat.minByOrNull { it.ty } ?: closest
            val needs = value >= 2 || closest.ty <= 13 || st.elixir >= 8
            if (needs) {
                val desired = (value * 1.5f).coerceIn(2f, 6f)
                var best: CrPlay? = null
                var bestScore = -100f
                for (i in playable) {
                    val c = st.hand[i]!!
                    if (isSpell(c) || (c.anywhere && c.name != "barbarian_barrel")) continue
                    val cardUnits = c.units.mapNotNull { name -> data.units.firstOrNull { it.name == name } }
                    val canHitAir = cardUnits.any { it.target == "all" || it.target == "air" || it.target.isBlank() }
                    val canHitGround = cardUnits.any { it.target == "all" || it.target == "ground" || it.target.isBlank() }
                    if (hasAir && !hasGround && !canHitAir && !c.anywhere) continue
                    if (hasGround && !hasAir && !canHitGround && !c.anywhere) continue
                    if (hasAir && hasGround && !canHitAir && !canHitGround && !c.anywhere) continue
                    val hasBuilding = cardUnits.any { it.building }
                    var score = 10f - Math.abs(c.cost - desired)
                    if (c.name in tanks) score -= 3f
                    if (hasBuilding && !hasAir) score += 1.5f
                    if (c.name in setOf("arrows", "zap", "giant_snowball", "the_log", "barbarian_barrel") && threats.any { it.unit.name in swarm }) score += 2f
                    if (st.handArt.getOrNull(i)?.endsWith("_ev1") == true) score += 1.25f
                    score *= CrLearning.preference(c.name, "defense", st.ownDeck)
                    val tile: IntArray = if (target.unit.name == "goblin_drill") {
                        intArrayOf(target.tx.coerceIn(4, 13), (target.ty - 1).coerceIn(5, 13))
                    } else if (hasBuilding) {
                        intArrayOf(if (leftLane) 8 else 9, 10)
                    } else {
                        val ranged = cardUnits.any { it.target == "all" || it.target == "air" } && c.cost <= 5 && c.name !in tanks
                        val y = if (ranged) (target.ty - 3).coerceIn(8, 12) else (target.ty - 2).coerceIn(10, 14)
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
        val dbl = st.overtime || st.timeLeft in 0..60
        val needElixir = (if (opening) 6 else if (enemyElixir <= 3.5f) 5 else if (dbl) 7 else 8) +
            (if (opening || dbl || enemyElixir <= 3.5f) 0 else (opp?.profile?.reserveBonus ?: 0))
        val lh = st.towers["left_enemy_princess"] ?: -1f
        val rh = st.towers["right_enemy_princess"] ?: -1f
        val heavyL = enemies.any { it.tx < 9 && it.unit.name in tanks }
        val heavyR = enemies.any { it.tx >= 9 && it.unit.name in tanks }
        val leftWeak = when {
            // Never push into the lane where a heavy enemy unit (a Pekka, a Golem...) already stands.
            heavyL != heavyR -> heavyR
            lh == 0f -> false
            rh == 0f -> true
            // The lane where they have just put their cards is busy: push the other one.
            opp != null && Math.abs(opp.busy(true) - opp.busy(false)) >= 2f -> opp.busy(true) < opp.busy(false)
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
                    if (c.name in winCons && !isSpell(c) && !c.anywhere &&
                        (pick < 0 || (c.cost.toFloat() + CrLearning.preference(c.name, "attack", st.ownDeck)) >
                            (st.hand[pick]!!.cost.toFloat() + CrLearning.preference(st.hand[pick]!!.name, "attack", st.ownDeck)))) pick = i
                }
                if (pick >= 0) {
                    // Slow tanks start behind the princess tower; fast win conditions go to the bridge.
                    val slow = st.hand[pick]!!.name in slowTanks
                    val p = nearestPlaceable(laneX, if (slow) 3 else 14)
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
            val cycleThreshold = if (dbl) 8 else 9
            if (st.elixir >= cycleThreshold || opening) {
                var cheap = -1
                for (i in playable) {
                    val c = st.hand[i]!!
                    if (isSpell(c) || c.anywhere || c.cost !in 1..3) continue
                    val candidateValue = CrLearning.preference(c.name, "cycle", st.ownDeck) - c.cost * 0.04f
                    val currentValue = if (cheap < 0) -100f else CrLearning.preference(st.hand[cheap]!!.name, "cycle", st.ownDeck) - st.hand[cheap]!!.cost * 0.04f
                    if (cheap < 0 || candidateValue > currentValue) cheap = i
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
