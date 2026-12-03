package com.aiplayer.companion

/**
 * A plan written for one deck: Electro Giant, Bowler, Baby Dragon, Goblin Hut, Barbarian Barrel, Tornado,
 * Lightning and Witch / Mother Witch (the 8th card).
 *
 * It is used only while the cards in hand belong to this deck (see [matches]); with any other deck the bot
 * keeps using the general brain. What it does:
 *   1. Opponent: reads the opponent's deck (CrOpponent) and counts their cycle (CrOppCycle) to know which cards
 *      they can play right now and how well those cards stop an Electro Giant push.
 *   2. Defence: for every attack it scores each card of our hand against the units that really attack (the
 *      simulated matchup of the brain, our deck's own rules, elixir trade, cards that must be kept) and puts the
 *      winner on the tile that works for that card.
 *   3. Attack: only in double elixir ([ATTACK_ONLY_IN_DOUBLE]). It starts an Electro Giant push when the
 *      opponent's possible hand is weak against it, or when they are out of elixir, or when Lightning is ready to
 *      clear the answer; otherwise it waits and defends.
 *   4. Lightning: it hits only the 3 units with the most hit points in its circle, so the value of every spot is
 *      worked out from exactly those three (towers included), never from everything inside the circle.
 */
object CrDeckPlan {
    /** Owner's rule: no attack before double elixir. Set to false to also open pushes at full elixir. */
    const val ATTACK_ONLY_IN_DOUBLE = true

    /**
     * Elixir at which the "no attack before double elixir" rule is lifted. Standing at full elixir only wastes it
     * (it cannot go above 10), so at this level the bot always starts something. Set to 11 to restore the strict rule.
     */
    private const val SINGLE_ELIXIR_ATTACK_AT = 9

    // ---- Tuning knobs: all the thresholds in one place, so they can be adjusted after real matches ----
    /** Opponent-hand risk (see pushRisk) up to which a push is always safe enough. */
    private const val RISK_SAFE = 2.4f
    /** Highest risk accepted when Lightning is ready to clear their answer. */
    private const val RISK_WITH_LIGHTNING = 5.0f
    /** Highest risk accepted when the opponent is out of elixir, or when our elixir is full. */
    private const val RISK_PUNISH = 4.0f
    /** The opponent counts as out of elixir at or below this estimate. */
    private const val THEIR_ELIXIR_LOW = 4.0f
    /** The opponent counts as full at or above this estimate (any answer can be played at once). */
    private const val THEIR_ELIXIR_FULL = 9f
    /** Minimum Lightning value (elixir) in defence, in a push, and as a free play with no push running. */
    private const val LIGHTNING_DEFENCE_MIN = 5.5f
    private const val LIGHTNING_PUSH_MIN = 5.0f
    private const val LIGHTNING_FREE_MIN = 7.5f
    /** A defender must score at least this to be played (lower when our tower is nearly gone). */
    private const val DEFENCE_MIN_SCORE = 3.9f

    /** Why the last call chose to wait (or what it chose): shown in the bot log to help tune the plan. */
    @Volatile var lastWhy: String = ""
        private set

    /** Lightning strikes this many targets, the ones with the highest hit points. */
    private const val LIGHTNING_TARGETS = 3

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
        "goblin_drill", "skeleton_barrel", "balloon", "bandit", "boss_bandit", "prince", "dark_prince", "golden_knight"
    )
    private val swarm = setOf(
        "skeleton", "bat", "goblin", "spear_goblin", "minion", "barbarian", "ice_spirit",
        "fire_spirit", "electro_spirit", "heal_spirit", "zappy"
    )
    // Units that walk straight to a building and ignore our troops: a Goblin Hut pulls them.
    private val buildingTargeters = setOf(
        "hog", "hog_rider", "royal_hog", "ram_rider", "battle_ram", "giant", "golem", "royal_giant",
        "electro_giant", "goblin_giant", "lava_hound", "balloon", "wall_breaker"
    )
    // Opponent cards (card names) that tell us what to keep an answer for.
    private val fastCards = setOf(
        "hog_rider", "balloon", "ram_rider", "battle_ram", "royal_hogs", "miner", "goblin_drill",
        "skeleton_barrel", "wall_breakers", "goblin_barrel", "bandit", "prince", "dark_prince", "golden_knight"
    )
    private val airCards = setOf(
        "balloon", "minions", "minion_horde", "lava_hound", "inferno_dragon", "electro_dragon", "baby_dragon",
        "phoenix", "bats", "mega_minion", "skeleton_dragons", "flying_machine", "minion"
    )
    // How hard an opponent card stops an Electro Giant push (0 = not at all, 3+ = stops it alone).
    private val antiTank = mapOf(
        "inferno_tower" to 3.2f, "inferno_dragon" to 3.0f, "pekka" to 3.0f, "sparky" to 2.6f,
        "mega_knight" to 2.2f, "minipekka" to 2.2f, "mighty_miner" to 2.2f, "prince" to 2.0f,
        "hunter" to 1.8f, "electro_wizard" to 1.6f, "golden_knight" to 1.5f, "skeleton_king" to 1.5f,
        "monk" to 1.5f, "skeleton_army" to 1.3f, "dark_prince" to 1.2f, "valkyrie" to 1.2f,
        "lumberjack" to 1.2f, "tesla" to 1.2f, "cannon" to 1.0f, "knight" to 1.0f, "rune_giant" to 1.0f,
        "executioner" to 1.0f, "minion_horde" to 1.0f, "zappies" to 0.9f, "bandit" to 0.8f
    )
    // Units Lightning also stuns, which resets their charge: extra value when they are among the three hit.
    private val resetTargets = setOf("inferno_tower", "inferno_dragon", "sparky", "electro_wizard", "electro_dragon")
    private val rangedNames = setOf(
        "archer", "musketeer", "wizard", "princess", "dart_goblin", "firecracker", "hunter", "magic_archer",
        "electro_wizard", "ice_wizard", "witch", "night_witch", "mother_witch", "executioner", "bomber",
        "flying_machine", "baby_dragon", "inferno_dragon", "electro_dragon", "archer_queen", "fisherman"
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

    private class LightningPick(val tx: Int, val ty: Int, val value: Float, val kills: Int, val hits: Int)

    private class LTarget(val name: String, val hp: Float, val value: Float, val tower: Boolean, val x: Float, val y: Float)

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

    /**
     * The hero Bowler card has its own art (golden headband and frame) that the card catalogue may not hold, so
     * its hand slot reads as unknown ("?") and the bot would never play it. While the hand clearly shows this deck
     * (3 or more known deck cards) and exactly one slot is unknown, that slot is the Bowler.
     */
    fun fillMissingBowler(st: CrState, data: CrData): CrState {
        if (!st.inBattle || st.hand.size < 4) return st
        val missing = (0..3).filter { st.hand[it] == null }
        if (missing.size != 1) return st
        if (!matches(st)) return st
        if (st.hand.any { it?.name == "bowler" } || st.next?.name == "bowler") return st
        val bowler = data.cards["bowler"] ?: return st
        val i = missing[0]
        val hand = st.hand.toMutableList()
        hand[i] = bowler
        val art = st.handArt.toMutableList()
        while (art.size < 4) art.add("")
        art[i] = "bowler"
        return CrState(
            st.inBattle, st.elixir, st.timeLeft, st.overtime, hand, art, st.next, st.ready, st.towers,
            st.allies, st.enemies, st.opponentCards, st.ownDeck, st.tracks, st.handVisible
        )
    }

    /** The double-elixir check used by the bot everywhere else (a minute left, or overtime). */
    fun isDouble(st: CrState): Boolean = st.overtime || st.timeLeft in 0..60

    fun choose(
        st: CrState, enemyElixir: Float, brain: CrBrain? = null,
        plays: List<OppPlay> = emptyList(), ownPlays: List<String> = emptyList()
    ): CrPlay? {
        lastWhy = ""
        if (st.elixir < 0) return null
        val playable = ArrayList<Int>()
        for (i in 0..3) {
            val c = st.hand[i] ?: continue
            if (st.ready[i] && c.cost >= 0 && c.cost <= st.elixir && c.name in deck) playable.add(i)
        }
        if (playable.isEmpty()) return null
        val dbl = isDouble(st)
        val cycle = CrOppCycle.analyse(st.opponentCards, plays)
        val threats = st.enemies.filter { !it.unit.building && (it.ty <= 16 || (it.ty <= 22 && it.unit.name in fast)) }
        if (threats.isNotEmpty()) {
            val d = defend(st, playable, threats, brain, cycle, false)
            if (d != null) return d
            // Nothing scored well enough, but the attackers are already at our tower: a decent answer now beats
            // sitting on the elixir (this was the bot standing still with 9 elixir while its tower fell).
            if (threats.any { it.ty <= 14 } && st.elixir >= 5) {
                val e = defend(st, playable, threats, brain, cycle, true)
                if (e != null) return e
            }
            // Something serious is close but nothing good can be played yet: keep the elixir for the next card.
            val serious = threats.any { it.ty <= 14 && weight(it) >= 2 }
            if (serious && st.elixir < 9) return null
        }
        return attack(st, playable, enemyElixir, dbl, threats.isNotEmpty(), brain, cycle, ownPlays, plays)
    }

    /** One line about the opponent for the log: style of deck, how well their hand stops us, what they hold. */
    fun opponentSummary(st: CrState, plays: List<OppPlay>): String {
        val opp = st.opponentCards
        if (opp.isEmpty()) return ""
        val cycle = CrOppCycle.analyse(opp, plays)
        val style = when {
            opp.any { it == "x_bow" || it == "mortar" } -> "سیج"
            opp.count { it in fastCards } >= 3 -> "سیکل/پل‌اسپم"
            opp.any { it in tanks } -> "بیت‌داون"
            opp.count { it in airCards } >= 2 -> "هوایی"
            else -> "کنترل"
        }
        val hand = cycle.inHand.filter { it.value >= 0.6f }.keys.joinToString(",")
        return "سبک حریف: $style | خطر دست حریف برای حمله: ${"%.1f".format(pushRisk(cycle))} | احتمالاً در دست: $hand"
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

    private fun handHas(st: CrState, name: String): Boolean {
        for (c in st.hand) if (c != null && c.name == name) return true
        return false
    }

    private fun lightningNear(st: CrState): Boolean = handHas(st, "lightning") || st.next?.name == "lightning"

    /** Crowns (destroyed princess/king towers) we have taken minus the ones we have lost. */
    private fun crownLead(st: CrState): Int {
        var ours = 0
        var theirs = 0
        if ((st.towers["left_enemy_princess"] ?: -1f) == 0f) ours++
        if ((st.towers["right_enemy_princess"] ?: -1f) == 0f) ours++
        if ((st.towers["enemy_king"] ?: -1f) == 0f) ours += 3
        if ((st.towers["left_ally_princess"] ?: -1f) == 0f) theirs++
        if ((st.towers["right_ally_princess"] ?: -1f) == 0f) theirs++
        if ((st.towers["ally_king"] ?: -1f) == 0f) theirs += 3
        return ours - theirs
    }

    /**
     * Plays until [card] of ours is in hand: 0 in hand, 1 next, otherwise its place in the waiting line (the card
     * played longest ago comes first). Exact once we know the order of our own plays.
     */
    private fun playsUntilInHand(st: CrState, ownPlays: List<String>, card: String): Int {
        for (c in st.hand) if (c != null && c.name == card) return 0
        if (st.next?.name == card) return 1
        val inView = HashSet<String>()
        for (c in st.hand) if (c != null) inView.add(c.name)
        st.next?.let { inView.add(it.name) }
        val last = HashMap<String, Int>()
        for (i in ownPlays.indices) last[ownPlays[i]] = i
        val source = if (st.ownDeck.isEmpty()) deck.toList() else st.ownDeck
        val rest = source.filter { it in deck && it !in inView }.distinct().sortedBy { last[it] ?: -1 }
        val pos = rest.indexOf(card)
        return if (pos < 0) 3 else Math.min(2 + pos, 4)
    }

    /** How many cards in hand can shoot at air (Baby Dragon, Witch): the answers to air we must not waste. */
    private fun airAnswersInHand(st: CrState): Int {
        var n = 0
        for (c in st.hand) {
            if (c == null) continue
            if (c.name == "baby_dragon" || c.name == "witch" || c.name == "mother_witch") n++
        }
        return n
    }

    // ------------------------------------------------------------------ opponent hand against our push

    /**
     * How well the opponent's possible hand stops an Electro Giant push: the two strongest answers they may hold,
     * each weighted by the chance it is in their hand now. About 2 or less is safe, above 4 is a wall.
     */
    private fun pushRisk(cycle: CycleInfo): Float {
        val ws = ArrayList<Float>()
        // A card that comes into their hand with their very next play is nearly as good as one already there.
        for ((c, p) in cycle.inHand) ws.add((antiTank[c] ?: 0.4f) * Math.min(1f, p + 0.4f * cycle.chanceNext(c)))
        // Unseen cards (often spells and small cards) are taken as mildly useful.
        if (cycle.unknownSlots > 0) ws.add(0.8f * cycle.unknownInHand)
        ws.sortDescending()
        var sum = 0f
        for (i in 0 until Math.min(2, ws.size)) sum += ws[i]
        return sum
    }

    // ------------------------------------------------------------------ Lightning (3 targets only)

    /**
     * The best place for Lightning among [enemies]. Lightning strikes only the three targets with the most hit
     * points inside the circle, so for every candidate centre the targets are sorted by hit points, cut to three,
     * and only those three are valued: a kill is worth the unit's elixir, a hit that does not kill is worth the
     * damaged part, the princess/king tower is worth little (it takes a quarter of the damage), and stunning an
     * Inferno or similar is a bonus. Cheap high-hit-point units that steal a slot lower the value, as they should.
     */
    private fun lightningPick(st: CrState, brain: CrBrain?, enemies: List<CrDet>, includeTowers: Boolean): LightningPick? {
        val info = brain?.cardInfo("lightning")
        val m = brain?.matchLevel(st) ?: 3.2f
        val baseDmg = if (info != null && info.spellDmg > 0f) info.spellDmg else 413f
        val dmg = baseDmg * m
        val towerPct = (if (info != null && info.towerPct in 1f..100f) info.towerPct else 25f) / 100f
        val radius = (if (info != null && info.spellR > 0f) info.spellR else 3.5f) - 0.4f   // margin for reading noise

        val targets = ArrayList<LTarget>()
        for (e in enemies) {
            val stats = brain?.unitStats(e.unit.name)
            val hp = (stats?.hp ?: 300f) * m
            val value = brain?.unitValue(e.unit.name) ?: (weight(e) * 1.2f)
            // Detected units sit 2 tiles higher than where they really stand (the same offset every spell uses).
            targets.add(LTarget(e.unit.name, hp, value, false, e.tx + 0.5f, e.ty - 2 + 0.5f))
        }
        val fullTower = 1400f * m
        val towerSpots = ArrayList<Triple<String, Float, Float>>()
        if (includeTowers) {
            towerSpots.add(Triple("left_enemy_princess", 3.5f, 25.5f))
            towerSpots.add(Triple("right_enemy_princess", 14.5f, 25.5f))
            for (t in towerSpots) {
                val hp = st.towers[t.first] ?: -1f
                val real = if (hp < 0f) fullTower else hp
                if (hp == 0f) continue
                val worth = 6f * (dmg * towerPct / fullTower).coerceAtMost(1f)
                targets.add(LTarget(t.first, real, worth, true, t.second, t.third))
            }
        }
        if (targets.isEmpty()) return null

        var best: LightningPick? = null
        for (centre in targets) {
            val inside = targets.filter { Math.hypot((it.x - centre.x).toDouble(), (it.y - centre.y).toDouble()) <= radius }
                .sortedByDescending { it.hp }
                .take(LIGHTNING_TARGETS)
            var value = 0f
            var kills = 0
            var hits = 0
            for (t in inside) {
                hits++
                if (t.tower) {
                    value += t.value
                } else if (dmg >= t.hp * 0.95f) {
                    value += t.value
                    kills++
                } else {
                    value += t.value * (dmg / t.hp).coerceAtMost(1f) * 0.7f
                }
                if (t.name in resetTargets) value += 0.6f
            }
            val tx = Math.round(centre.x - 0.5f).coerceIn(0, 17)
            val ty = Math.round(centre.y - 0.5f).coerceIn(0, 31)
            val cur = best
            if (cur == null || value > cur.value) best = LightningPick(tx, ty, value, kills, hits)
        }
        return best
    }

    // ------------------------------------------------------------------ defence

    /** Plain rule of thumb used only when the simulated matchup is not available. */
    private fun fallbackMatchup(name: String, lane: List<CrDet>): Float {
        val hasAir = lane.any { it.unit.air }
        val hasGround = lane.any { !it.unit.air }
        val swarmCount = lane.count { !it.unit.air && it.unit.name in swarm }
        val hasTank = lane.any { it.unit.name in tanks }
        return when (name) {
            "bowler" -> if (hasGround) (if (swarmCount >= 3) 1.8f else 1.2f) else 0.1f
            "baby_dragon" -> if (hasAir) 1.6f else if (swarmCount >= 3) 1.5f else 1.0f
            "witch", "mother_witch" -> if (swarmCount >= 3 || hasAir) 1.5f else 1.0f
            "goblin_hut" -> if (lane.any { it.unit.name in buildingTargeters }) 1.5f else if (hasTank) 1.2f else 0.6f
            else -> 0.5f
        }
    }

    /** The king tower wakes up when it is hit or when a princess tower falls; its bar shows only after that. */
    private fun kingActivated(st: CrState): Boolean =
        (st.towers["ally_king"] ?: -1f) >= 0f ||
            (st.towers["left_ally_princess"] ?: -1f) == 0f ||
            (st.towers["right_ally_princess"] ?: -1f) == 0f

    /**
     * Where a Tornado drags [lane] toward our king tower: the centre must be near the king (so the pulled units end
     * inside its range) and cover the attackers (radius about 5.5, 4.8 used for reading noise). Returns
     * (tile x, tile y, units covered, their weight) or null when it would not catch a tank or at least two units.
     */
    private fun kingPullSpot(lane: List<CrDet>): IntArray? {
        var best: IntArray? = null
        var bestScore = 0f
        for (cx in 6..12) for (cy in 4..10) {
            val kd = Math.hypot((cx - 9).toDouble(), (cy - 2.5).toDouble()).toFloat()
            if (kd > 5.5f) continue
            var n = 0
            var v = 0
            for (u in lane) {
                // Detected units sit 2 tiles higher than they really stand.
                val d = Math.hypot((u.tx - cx).toDouble(), (u.ty - 2 - cy).toDouble())
                if (d <= 4.8) {
                    n++
                    v += weight(u)
                }
            }
            if (n == 0 || !(n >= 2 || v >= 3)) continue
            val sc = v - 0.15f * kd
            if (sc > bestScore) {
                bestScore = sc
                best = intArrayOf(cx, cy, n, v)
            }
        }
        return best
    }

    private fun defend(st: CrState, playable: List<Int>, threats: List<CrDet>, brain: CrBrain?, cycle: CycleInfo, relax: Boolean): CrPlay? {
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
        val urgent = target.ty <= 15 || lane.any { it.unit.name in fast }
        if (!urgent && st.elixir < 9) return null

        val m = brain?.matchLevel(st) ?: 3.2f
        val hasAir = lane.any { it.unit.air }
        val hasGround = lane.any { !it.unit.air }
        val airCount = lane.count { it.unit.air }
        val swarmUnits = lane.filter { !it.unit.air && it.unit.name in swarm }
        val groundSwarm = swarmUnits.size
        val hasTank = lane.any { it.unit.name in tanks }
        val swarmClump = bestCluster(swarmUnits, 2.0f) { 1 }
        val bigGroup = bestCluster(lane, 3.5f) { weight(it) }
        var threatElixir = 0f
        for (t in lane) threatElixir += brain?.unitValue(t.unit.name) ?: (weight(t) * 1.2f)
        // Do not spend our only answers to air on a ground attack when the opponent is known to have air cards.
        val oppHasAir = st.opponentCards.any { it in airCards }
        val keepAir = oppHasAir && !hasAir && airAnswersInHand(st) <= 1

        val sideX = if (leftLane) 5 else 12
        // Our tower in this lane is nearly gone: accept a weaker answer and ignore the price.
        val towerHp = st.towers[if (leftLane) "left_ally_princess" else "right_ally_princess"] ?: -1f
        val panic = towerHp > 0f && towerHp <= 420f * m
        // The attackers are almost at the tower: a decent answer now beats a perfect one too late.
        val critical = target.ty <= 10
        // Our own troops already in this lane may handle the attack: do not pile more elixir on top.
        var ownValue = 0f
        for (a in st.allies) {
            if (a.ty > 17 || a.unit.building || a.unit.name == "electro_giant") continue
            if ((a.tx < 9) != leftLane) continue
            ownValue += brain?.unitValue(a.unit.name) ?: (weight(a) * 1.2f)
        }
        val covered = !panic && !critical && ownValue > 0f && ownValue >= threatElixir * 0.9f
        var best: CrPlay? = null
        var bestScore = if (relax) 1.0f else if (panic || critical) 2.5f else DEFENCE_MIN_SCORE
        val kingAsleep = !kingActivated(st)
        val kingPull = if (kingAsleep) kingPullSpot(lane) else null
        for (i in playable) {
            val c = st.hand[i] ?: continue
            val ev = st.handArt.getOrNull(i)?.endsWith("_ev1") == true
            var score = -100f
            var tx = sideX
            var ty = (target.ty - 4).coerceIn(7, 12)
            var spell = false
            when (c.name) {
                "bowler", "baby_dragon", "witch", "mother_witch", "goblin_hut" -> {
                    val mu = brain?.matchup(c.name, lane, m) ?: fallbackMatchup(c.name, lane)
                    if (mu >= (if (relax) 0.25f else 0.45f)) {
                        score = 6f * Math.min(mu, 2.5f)
                        // Do not pay far more than the attack is worth.
                        if (!panic) score -= Math.max(0f, c.cost - (threatElixir + 1.5f)) * 0.8f
                        if (ev) score += 1.2f
                        if (keepAir && (c.name == "baby_dragon" || c.name == "witch" || c.name == "mother_witch")) score -= 2.5f
                    }
                    when (c.name) {
                        "bowler" -> {
                            if (!hasGround) score = -100f
                            if (groundSwarm >= 3) score += 1.5f
                            if (groundFast) score += 1f
                            ty = (target.ty - 5).coerceIn(7, 10)
                        }
                        "baby_dragon" -> {
                            if (hasAir) score += 1.5f
                            if (groundSwarm >= 3) score += 1f
                            ty = (target.ty - 5).coerceIn(7, 10)
                        }
                        "witch", "mother_witch" -> {
                            if (groundSwarm >= 3 || airCount >= 3) score += 1f
                            if (groundFast) score -= 1f
                            ty = (target.ty - 6).coerceIn(6, 9)
                        }
                        else -> {   // goblin_hut: the middle of our half, pulls hogs, rams and giants away from the tower
                            if (lane.any { it.unit.name in buildingTargeters && !it.unit.air }) score += 3f
                            if (!hasGround) score = -100f
                            tx = if (leftLane) 8 else 9
                            ty = (target.ty - 4).coerceIn(9, 12)
                        }
                    }
                }
                "barbarian_barrel" -> if (swarmClump != null && swarmClump.count >= 2) {
                    score = 5f + swarmClump.count
                    spell = true
                    tx = swarmClump.cx
                    ty = swarmClump.cy - 2
                }
                "tornado" -> if (kingPull != null) {
                    // The king tower is still asleep: drag the attackers into its range so it wakes up and shoots them.
                    score = 9.5f + 0.3f * kingPull[3]
                    spell = true
                    tx = kingPull[0]
                    ty = kingPull[1]
                } else if (bigGroup != null && bigGroup.count >= 3 && bigGroup.value >= 6) {
                    score = 4.5f + 0.4f * (bigGroup.count - 3)
                    // With a Bowler or Baby Dragon already on the field the pulled units die faster.
                    if (st.allies.any { (it.unit.name == "bowler" || it.unit.name == "baby_dragon") && it.ty <= 14 }) score += 2f
                    spell = true
                    tx = bigGroup.cx
                    ty = bigGroup.cy - 2
                }
                "lightning" -> {
                    val pick = lightningPick(st, brain, threats, false)
                    if (pick != null && pick.value >= LIGHTNING_DEFENCE_MIN && pick.hits >= 2) {
                        score = 6f + 0.6f * pick.value
                        spell = true
                        tx = pick.tx
                        ty = pick.ty
                    }
                }
                else -> {}   // Electro Giant is never used to defend
            }
            if (score <= bestScore) continue
            if (covered && !spell && !relax) continue
            val note = "دفاع " + c.name
            val p = if (spell) CrPlay(i, tx.coerceIn(0, 17), ty.coerceIn(0, 31), note) else place(i, tx, ty, note)
            if (p != null) {
                best = p
                bestScore = score
            }
        }
        return refineTile(st, best, brain, leftLane)
    }

    /**
     * The rules pick the card; the simulation then looks for the best place for it. The rule's own tile is kept
     * unless another tile of the threatened lane gains clearly more (Goblin Hut and spells keep their place).
     */
    private fun refineTile(st: CrState, play: CrPlay?, brain: CrBrain?, leftLane: Boolean): CrPlay? {
        if (play == null || brain == null) return play
        val c = st.hand[play.handIndex] ?: return play
        if (c.name != "bowler" && c.name != "baby_dragon" && c.name != "witch" && c.name != "mother_witch") return play
        val tiles = ArrayList<IntArray>()
        tiles.add(intArrayOf(play.tx, play.ty))
        val xs = if (leftLane) intArrayOf(3, 5, 6, 8) else intArrayOf(14, 12, 11, 9)
        for (x in xs) for (y in intArrayOf(6, 8, 10, 12)) if (placeable(x, y)) tiles.add(intArrayOf(x, y))
        val pick = try { brain.bestTile(st, c.name, tiles) } catch (e: Throwable) { null } ?: return play
        if (pick.net < pick.firstNet + 0.6f) return play
        return CrPlay(play.handIndex, pick.tx, pick.ty, play.note)
    }

    // ------------------------------------------------------------------ attack

    /**
     * True: attack the left lane. Prefers the lane where the opponent has fewer defenders (counting the answers
     * they just put down), then the weaker tower.
     */
    private fun attackLeft(st: CrState, plays: List<OppPlay>): Boolean {
        val lh = st.towers["left_enemy_princess"] ?: -1f
        val rh = st.towers["right_enemy_princess"] ?: -1f
        if (lh == 0f && rh != 0f) return true
        if (rh == 0f && lh != 0f) return false
        var l = 0f
        var r = 0f
        for (e in st.enemies) {
            if (e.ty < 16) continue
            val w = weight(e) + (antiTank[e.unit.name] ?: 0f) * 2f
            if (e.tx < 9) l += w else r += w
        }
        // Cards they put down in the last seconds are still busy in that lane: push the other one.
        val now = System.currentTimeMillis()
        for (p in plays) {
            if (now - p.at > 12000L) continue
            val w = 1f + (antiTank[p.card] ?: 0.4f) + p.cost * 0.15f
            if (p.x < 9) l += w else r += w
        }
        if (Math.abs(l - r) >= 1f) return l < r
        if (lh > 0f && rh > 0f && lh != rh) return lh < rh
        lastLeft = !lastLeft
        return lastLeft
    }

    private fun attack(
        st: CrState, playable: List<Int>, enemyElixir: Float, dbl: Boolean, underThreat: Boolean,
        brain: CrBrain?, cycle: CycleInfo, ownPlays: List<String>, plays: List<OppPlay>
    ): CrPlay? {
        val idx = HashMap<String, Int>()
        for (i in playable) idx[st.hand[i]!!.name] = i
        // Finisher: a Lightning that takes a weakened princess tower down is a crown, worth more than any push.
        // Lightning strikes the three highest-hit-point targets, so it only counts when fewer than three
        // stronger units stand around the tower and steal the strikes.
        val finisherIdx = idx["lightning"]
        if (finisherIdx != null && st.elixir >= 6 && !underThreat) {
            val lInfo = brain?.cardInfo("lightning")
            val lvl = brain?.matchLevel(st) ?: 3.2f
            val lBase = if (lInfo != null && lInfo.spellDmg > 0f) lInfo.spellDmg else 413f
            val lPct = (if (lInfo != null && lInfo.towerPct in 1f..100f) lInfo.towerPct else 25f) / 100f
            val lTowerDmg = lBase * lvl * lPct
            for ((towerName, towerX) in listOf("left_enemy_princess" to 3, "right_enemy_princess" to 14)) {
                val towerHp = st.towers[towerName] ?: -1f
                if (towerHp <= 0f || towerHp > lTowerDmg * 0.97f) continue
                var stronger = 0
                for (e in st.enemies) {
                    val d = Math.hypot((e.tx - towerX).toDouble(), (e.ty - 2 - 25).toDouble())
                    if (d > 3.1) continue
                    val unitHp = (brain?.unitStats(e.unit.name)?.hp ?: 300f) * lvl
                    if (unitHp > towerHp) stronger++
                }
                if (stronger < 3) return CrPlay(finisherIdx, towerX, 25, "حمله ضربهٔ نهایی lightning روی تاور")
            }
        }
        // The owner's rule: before double elixir nothing is attacked; at full elixir only a defensive bank play.
        if (ATTACK_ONLY_IN_DOUBLE && !dbl && st.elixir < SINGLE_ELIXIR_ATTACK_AT) {
            lastWhy = "قبل از اکسیر دوبرابر: فقط دفاع (اکسیر ${st.elixir})"
            return bank(st, idx, underThreat)
        }

        // Match state: protect a lead at the end, go all-in when behind at the end.
        val lead = crownLead(st)
        val endgame = st.overtime || st.timeLeft in 0..40
        if (lead > 0 && endgame) {
            lastWhy = "جلو هستیم و آخر بازی است: فقط دفاع"
            return null
        }
        val allIn = lead < 0 && endgame

        val witchIdx = idx["mother_witch"] ?: idx["witch"]
        val oppAir = st.opponentCards.any { it in airCards }
        val risk = pushRisk(cycle)
        val fastChance = cycle.chanceAny(fastCards)

        var front: CrDet? = null
        for (a in st.allies) {
            if (a.unit.name != "electro_giant" && a.unit.name != "bowler") continue
            if (a.ty < 2) continue
            val cur = front
            if (cur == null || a.ty > cur.ty) front = a
        }
        val f = front

        // No blind pushes: before we have seen what the opponent plays, an Electro Giant goes into an unknown hand.
        // We start only after they showed two cards, or just spent their elixir, or once the match is well on.
        val scoutedOpp = cycle.knownCount >= 1 || plays.isNotEmpty()
        val oppSpent = enemyElixir <= THEIR_ELIXIR_LOW
        val lateGame = dbl || st.timeLeft in 0..150

        if (f == null) {
            // A Baby Dragon / Witch that survived a defence: Electro Giant right behind it is a free counter-push.
            val survivor = st.allies.filter {
                val n = it.unit.name
                (n == "baby_dragon" || n == "witch" || n == "mother_witch") && it.ty in 2..14
            }.maxByOrNull { it.ty }
            val egCounter = idx["electro_giant"]
            if (survivor != null && egCounter != null && st.elixir >= 7 && !underThreat && (risk <= RISK_PUNISH || allIn) && (scoutedOpp || oppSpent || lateGame)) {
                val p = place(egCounter, survivor.tx.coerceIn(1, 16), (survivor.ty - 3).coerceIn(2, 12), "ضدحمله electro_giant")
                if (p != null) return p
            }
            // No push yet. Open one only at a good moment: their possible hand is weak against Electro Giant, or
            // they have just spent their elixir, or Lightning is ready to clear their answer, or we would waste elixir.
            // Lightning counts as ready when it is in hand or arrives within two plays (the push itself is one).
            val lightning = lightningNear(st) || playsUntilInHand(st, ownPlays, "lightning") <= 2
            val punish = enemyElixir <= THEIR_ELIXIR_LOW
            val window = allIn || when {
                !scoutedOpp && !oppSpent && !lateGame -> false
                // They are full: any answer can be played at once, so only a nearly harmless hand is worth pushing into.
                st.elixir >= 10 && risk <= RISK_PUNISH -> true
                enemyElixir >= THEIR_ELIXIR_FULL && risk > 1.5f -> false
                risk <= RISK_SAFE -> true
                lightning && risk <= RISK_WITH_LIGHTNING -> true
                punish && risk <= RISK_PUNISH -> true
                st.elixir >= 10 && risk <= RISK_PUNISH -> true
                else -> false
            }
            val lightningIdx = idx["lightning"]
            if (lightningIdx != null && st.elixir >= 6 && !underThreat) {
                val siege = st.enemies.any { it.unit.building && (it.unit.name == "x_bow" || it.unit.name == "mortar") }
                val pick = lightningPick(st, brain, st.enemies, true)
                if (pick != null && pick.value >= (if (siege) 3.5f else LIGHTNING_FREE_MIN) && (siege || pick.kills >= 2)) {
                    return CrPlay(lightningIdx, pick.tx, pick.ty, "lightning سودمند (" + pick.hits + " هدف)")
                }
            }
            if (!window) {
                lastWhy = "منتظر پنجرهٔ حمله | خطر دست حریف %.1f | اکسیر حریف %.1f | لایتنینگ %s".format(
                    risk, enemyElixir, if (lightning) "آماده" else "دور")
                return bank(st, idx, underThreat)
            }
            val left = attackLeft(st, plays)
            val laneX = if (left) 3 else 14
            // Keep some elixir back for the defence when they probably hold a fast card and are full.
            val reserve = if (!allIn && fastChance >= 0.6f && enemyElixir > 4.5f) 2 else 0
            val eg = idx["electro_giant"]
            if (eg != null && st.elixir >= 7 + reserve && (!underThreat || st.elixir >= 9)) {
                val p = place(eg, laneX, 3, "حمله electro_giant")
                if (p != null) return p
            }
            val bw = idx["bowler"]
            if (bw != null && eg == null && st.elixir >= 8 + reserve && (!underThreat || st.elixir >= 9)) {
                val p = place(bw, laneX, 4, "حمله bowler")
                if (p != null) return p
            }
            if (st.elixir >= 10) {
                val bd = idx["baby_dragon"]
                if (bd != null && (!oppAir || st.elixir >= 10)) {
                    val p = place(bd, laneX, 5, "حمله baby_dragon")
                    if (p != null) return p
                }
                if (witchIdx != null) {
                    val p = place(witchIdx, laneX, 5, "حمله " + st.hand[witchIdx]!!.name)
                    if (p != null) return p
                }
            }
            return bank(st, idx, underThreat)
        }

        // A push is under way (Electro Giant or Bowler in front).
        val fl = f.tx < 9
        val defenders = st.enemies.filter { it.ty >= 15 }
        val near = defenders.filter { dist(it.tx, it.ty, f.tx, f.ty) <= 9f }
        if (f.ty >= 12 && near.isNotEmpty()) {
            val lightningIdx = idx["lightning"]
            if (lightningIdx != null && st.elixir >= 6) {
                val pick = lightningPick(st, brain, near, f.ty >= 15)
                if (pick != null && pick.value >= LIGHTNING_PUSH_MIN) {
                    return CrPlay(lightningIdx, pick.tx, pick.ty, "حمله lightning (" + pick.hits + " هدف)")
                }
            }
            val tornado = idx["tornado"]
            if (tornado != null && f.ty >= 14) {
                val cl = bestCluster(near.filter { !it.unit.building }, 4.5f) { weight(it) }
                if (cl != null && (cl.count >= 2 || cl.value >= 4)) {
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
        // Counter-push: a Bowler that survived a defence gets Electro Giant behind it.
        if (f.unit.name == "bowler" && (risk <= 4.0f || allIn)) {
            val egI = idx["electro_giant"]
            if (egI != null && st.elixir >= 7 && st.allies.none { it.unit.name == "electro_giant" }) {
                val p = place(egI, f.tx.coerceIn(1, 16), (f.ty - 2).coerceIn(2, 13), "حمله electro_giant پشت bowler")
                if (p != null) return p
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
                    // Keep 6 elixir for Lightning when it is in hand and their answers are already on the field.
                    val cost = st.hand[i]?.cost ?: 0
                    if (handHas(st, "lightning") && near.isNotEmpty() && st.elixir - cost < 6) continue
                    val p = place(i, sx, sy, "پشتیبان " + st.hand[i]!!.name)
                    if (p != null) return p
                }
            }
        }
        return overflow(st, idx, fl)
    }

    /**
     * Full elixir with nothing to do: a Goblin Hut in the middle of our half (it defends and bothers), never a push
     * before double elixir. Does nothing otherwise, so elixir is saved for the defence.
     */
    private fun bank(st: CrState, idx: Map<String, Int>, underThreat: Boolean): CrPlay? {
        if (st.elixir < 9 || underThreat) return null
        val hut = idx["goblin_hut"]
        if (hut != null && st.allies.none { it.unit.name == "goblin_hut" } &&
            st.opponentCards.none { it in fastCards || it in tanks }
        ) {
            val p = place(hut, 9, 10, "بانک اکسیر goblin_hut")
            if (p != null) return p
        }
        // Full elixir and nothing to do: a support troop behind the king tower builds a counter-push instead of wasting elixir.
        val oppAir = st.opponentCards.any { it in airCards }
        val order = ArrayList<Int>()
        (idx["mother_witch"] ?: idx["witch"])?.let { order.add(it) }
        if (!oppAir) idx["baby_dragon"]?.let { order.add(it) }
        idx["bowler"]?.let { order.add(it) }
        for (i in order) {
            val c = st.hand[i] ?: continue
            if (st.allies.any { it.unit.name == c.name && it.ty <= 14 }) continue
            val p = place(i, 9, 5, "بانک اکسیر " + c.name)
            if (p != null) return p
        }
        return null
    }

    /** At full elixir in double elixir never stay idle: the most expensive troop goes behind the tower. */
    private fun overflow(st: CrState, idx: Map<String, Int>, left: Boolean): CrPlay? {
        if (st.elixir < 10) return null
        val laneX = if (left) 3 else 14
        var pick = -1
        for ((_, i) in idx) {
            val c = st.hand[i] ?: continue
            if (c.anywhere) continue
            if (c.name == "electro_giant" && st.allies.any { it.unit.name == "electro_giant" }) continue
            if (pick < 0 || c.cost > (st.hand[pick]?.cost ?: -1)) pick = i
        }
        if (pick >= 0) {
            val p = place(pick, laneX, 5, "حمله " + st.hand[pick]!!.name)
            if (p != null) return p
        }
        return null
    }
}
