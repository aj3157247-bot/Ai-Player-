package com.aiplayer.companion

/**
 * The Windows project's built-in scoring actions for its 14 example cards, ported as they are: every affordable card
 * is scored on every tile it can go on, and the best score (compared like Python lists, from the first element)
 * is played if its first element is above 0.
 */
object CrActions {
    private const val INF = Double.POSITIVE_INFINITY

    private val spellRadius = mapOf("zap" to 2.5, "arrows" to 3.5, "fireball" to 2.5)
    private val king = setOf("witch")
    private val bridge = setOf("giant", "minipekka")
    private val overhead = setOf("bats", "minions")
    private val defense = setOf("cannon", "knight")
    private val custom = setOf("archers", "baby_dragon", "musketeer", "goblin_barrel")

    fun covered(card: String): Boolean =
        card in spellRadius || card in king || card in bridge || card in overhead || card in defense || card in custom

    private fun hp(st: CrState, name: String): Double {
        val v = st.towers[name] ?: -1f
        return if (v < 0f) INF else v.toDouble()
    }

    private fun b(v: Boolean) = if (v) 1.0 else 0.0

    private val allyTowerTiles: Set<Int>
    private val allTiles: List<IntArray>
    private val allyTiles: List<IntArray>
    private val leftPrincessTiles: List<IntArray>
    private val rightPrincessTiles: List<IntArray>

    init {
        val s = HashSet<Int>()
        for (r in listOf(intArrayOf(2, 5, 4, 7), intArrayOf(13, 5, 15, 7), intArrayOf(7, 1, 10, 4))) {
            for (x in r[0]..r[2]) for (y in r[1]..r[3]) s.add(y * 18 + x)
        }
        allyTowerTiles = s
        val ally = ArrayList<IntArray>()
        for (x in 6..11) ally.add(intArrayOf(x, 0))
        for (x in 0..17) for (y in 1..14) ally.add(intArrayOf(x, y))
        allyTiles = ally
        val all = ArrayList<IntArray>(ally)
        for (t in ally) all.add(intArrayOf(t[0], 31 - t[1]))
        allTiles = all
        val left = ArrayList<IntArray>()
        left.add(intArrayOf(3, 15))
        left.add(intArrayOf(3, 16))
        for (x in 0..8) for (y in 17..20) left.add(intArrayOf(x, y))
        leftPrincessTiles = left
        val right = ArrayList<IntArray>()
        right.add(intArrayOf(14, 15))
        right.add(intArrayOf(14, 16))
        for (x in 9..17) for (y in 17..20) right.add(intArrayOf(x, y))
        rightPrincessTiles = right
    }

    fun placeableTiles(st: CrState): List<IntArray> {
        val out = ArrayList<IntArray>()
        for (t in allyTiles) if ((t[1] * 18 + t[0]) !in allyTowerTiles) out.add(t)
        if ((st.towers["left_enemy_princess"] ?: -1f) == 0f) out.addAll(leftPrincessTiles)
        if ((st.towers["right_enemy_princess"] ?: -1f) == 0f) out.addAll(rightPrincessTiles)
        return out
    }

    fun tilesFor(card: CrCard, st: CrState): List<IntArray> = if (card.anywhere) allTiles else placeableTiles(st)

    private fun spell(radius: Double, tx: Int, ty: Int, st: CrState): DoubleArray {
        var hit = 0.0
        var maxD = INF
        for (d in st.enemies) {
            val dist = Math.hypot((tx - d.tx).toDouble(), (ty - d.ty + 2).toDouble())
            if (dist <= radius - 1) {
                hit += if (d.unit.name == "skeleton") 1.0 else 2.0
                maxD = Math.min(maxD, -dist)
            }
        }
        return doubleArrayOf(if (hit >= 5) 1.0 else 0.0, hit, maxD)
    }

    private fun kingScore(tx: Int, ty: Int, st: CrState): DoubleArray {
        if (!((tx == 8 || tx == 9) && ty == 0)) return doubleArrayOf(0.0)
        var minD = INF
        for (d in st.enemies) minD = Math.min(minD, Math.hypot((d.tx - tx).toDouble(), (d.ty - ty).toDouble()))
        return doubleArrayOf(0.5, -minD)
    }

    private fun defenseScore(tx: Int, ty: Int, st: CrState): DoubleArray {
        if (!(ty == 9 && (tx == 8 || tx == 9))) return doubleArrayOf(0.0)
        var lhs = 0
        var rhs = 0
        for (d in st.enemies) {
            if (d.ty > 16) continue
            if (d.tx >= 9) rhs++ else lhs++
        }
        if (lhs == 0 && rhs == 0) return doubleArrayOf(0.0)
        if (lhs >= rhs && tx == 9) return doubleArrayOf(0.0)
        if (rhs > lhs && tx == 8) return doubleArrayOf(0.0)
        return doubleArrayOf(1.0)
    }

    private fun bridgeScore(tx: Int, ty: Int, st: CrState): DoubleArray {
        val isLeft = tx == 3 && ty == 14
        val isRight = tx == 14 && ty == 14
        if (!isLeft && !isRight) return doubleArrayOf(0.0)
        if (st.elixir != 10) return doubleArrayOf(0.0)
        val l = hp(st, "left_enemy_princess")
        val r = hp(st, "right_enemy_princess")
        return if (isLeft) doubleArrayOf(1.0, b(l > 0), b(l <= r)) else doubleArrayOf(1.0, b(r > 0), b(r <= l))
    }

    private fun overheadScore(tx: Int, ty: Int, st: CrState): DoubleArray {
        // Bats/minions must not be dropped on a random tile just because elixir is full.
        // Only use them when an enemy is actually close enough to be intercepted.
        var best = 0.0
        var bestDistance = INF
        for (d in st.enemies) {
            val dist = Math.hypot((d.tx - tx).toDouble(), (d.ty - ty).toDouble())
            if (dist <= 2.0 && dist < bestDistance) {
                best = 1.0
                bestDistance = dist
            }
        }
        return if (best > 0.0) doubleArrayOf(best, -bestDistance) else doubleArrayOf(0.0)
    }

    private fun archersScore(tx: Int, ty: Int, st: CrState): DoubleArray {
        var score = if (st.elixir == 10) doubleArrayOf(0.5) else doubleArrayOf(0.0)
        for (d in st.enemies) {
            val lhs = d.tx <= 8 && tx == 7
            val rhs = d.tx > 8 && tx == 10
            if (ty < d.ty && d.ty <= 14 && (lhs || rhs)) score = doubleArrayOf(1.0, (ty - d.ty).toDouble())
        }
        return score
    }

    private fun rangedScore(tx: Int, ty: Int, st: CrState): DoubleArray {
        for (d in st.enemies) {
            val dist = Math.hypot((d.tx - tx).toDouble(), (d.ty - ty).toDouble())
            if (dist > 5 && dist < 6) return doubleArrayOf(1.0)
            if (dist < 5) return doubleArrayOf(0.0)
        }
        return doubleArrayOf(0.0)
    }

    private fun barrelScore(tx: Int, ty: Int, st: CrState): DoubleArray {
        val l = hp(st, "left_enemy_princess")
        val r = hp(st, "right_enemy_princess")
        if (tx == 3 && ty == 25 && l > 0) return doubleArrayOf(1.0, b(l <= r))
        if (tx == 14 && ty == 25 && r > 0) return doubleArrayOf(1.0, b(r <= l))
        if ((tx == 8 || tx == 9) && (ty == 27 || ty == 28)) return doubleArrayOf(0.5)
        return doubleArrayOf(0.0)
    }

    /** The score of the card on the tile, or null when the card has no built-in action. */
    fun score(card: String, tx: Int, ty: Int, st: CrState): DoubleArray? {
        val r = spellRadius[card]
        if (r != null) return spell(r, tx, ty, st)
        return when {
            card in king -> kingScore(tx, ty, st)
            card in defense -> defenseScore(tx, ty, st)
            card in bridge -> bridgeScore(tx, ty, st)
            card in overhead -> overheadScore(tx, ty, st)
            card == "archers" -> archersScore(tx, ty, st)
            card == "baby_dragon" || card == "musketeer" -> rangedScore(tx, ty, st)
            card == "goblin_barrel" -> barrelScore(tx, ty, st)
            else -> null
        }
    }

    /** Python-style list comparison: is a greater than b? */
    private fun greater(a: DoubleArray, b: DoubleArray): Boolean {
        val n = Math.min(a.size, b.size)
        for (i in 0 until n) {
            if (a[i] != b[i]) return a[i] > b[i]
        }
        return a.size > b.size
    }

    fun choose(st: CrState, rnd: java.util.Random): CrPlay? {
        class Cand(val i: Int, val tx: Int, val ty: Int, val name: String)
        val cands = ArrayList<Cand>()
        for (i in 0..3) {
            val c = st.hand[i] ?: continue
            if (!st.ready[i] || st.elixir < c.cost || !covered(c.name)) continue
            for (t in tilesFor(c, st)) cands.add(Cand(i, t[0], t[1], c.name))
        }
        if (cands.isEmpty()) return null
        java.util.Collections.shuffle(cands, rnd)
        var best = doubleArrayOf(0.0)
        var bestCand: Cand? = null
        for (c in cands) {
            val s = score(c.name, c.tx, c.ty, st) ?: continue
            if (greater(s, best)) {
                best = s
                bestCand = c
            }
        }
        val bc = bestCand ?: return null
        if (best[0] == 0.0) return null
        return CrPlay(bc.i, bc.tx, bc.ty, bc.name)
    }
}
