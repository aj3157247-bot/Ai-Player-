package com.aiplayer.companion

/** One detection of a unit with the model's raw scores for every unit on both sides at its tile. */
class CrScoredDet(val unit: Int, val tx: Int, val ty: Int, val conf: Float, val scores: Array<FloatArray>)

/** Hungarian algorithm (minimum cost assignment), like scipy's linear_sum_assignment. */
object CrHungarian {
    /** For each of the n rows the matched column of the n x m cost matrix, or -1; min(n, m) pairs are made. */
    fun solve(cost: Array<DoubleArray>, n: Int, m: Int): IntArray {
        val k = Math.max(n, m)
        val a = Array(k + 1) { DoubleArray(k + 1) }
        for (i in 1..k) for (j in 1..k) a[i][j] = if (i <= n && j <= m) cost[i - 1][j - 1] else 0.0
        val u = DoubleArray(k + 1)
        val v = DoubleArray(k + 1)
        val p = IntArray(k + 1)
        val way = IntArray(k + 1)
        for (i in 1..k) {
            p[0] = i
            var j0 = 0
            val minv = DoubleArray(k + 1) { Double.MAX_VALUE }
            val used = BooleanArray(k + 1)
            do {
                used[j0] = true
                val i0 = p[j0]
                var delta = Double.MAX_VALUE
                var j1 = 0
                for (j in 1..k) {
                    if (!used[j]) {
                        val cur = a[i0][j] - u[i0] - v[j]
                        if (cur < minv[j]) {
                            minv[j] = cur
                            way[j] = j0
                        }
                        if (minv[j] < delta) {
                            delta = minv[j]
                            j1 = j
                        }
                    }
                }
                for (j in 0..k) {
                    if (used[j]) {
                        u[p[j]] += delta
                        v[j] -= delta
                    } else {
                        minv[j] -= delta
                    }
                }
                j0 = j1
            } while (p[j0] != 0)
            do {
                val j1 = way[j0]
                p[j0] = p[j1]
                j0 = j1
            } while (j0 != 0)
        }
        val res = IntArray(n) { -1 }
        for (j in 1..k) {
            val i = p[j]
            if (i in 1..n && j <= m) res[i - 1] = j - 1
        }
        return res
    }
}

/** One unit followed over frames (tile coordinates: x from the left, y up from the bottom). */
class CrTrack(val id: Int, var x: Double, var y: Double, var seen: Double, var conf: Double, det: CrScoredDet, val born: Double, val nUnits: Int) {
    val sideVotes = doubleArrayOf(0.0, 0.0)
    private val motion = CrKalman2D(x, y)
    var vx = 0.0
        private set
    var vy = 0.0
        private set
    var hits = 1
    /** Unit index fixed from our own play history (the card we put down there); -1 when not known. Only used for our side. */
    var forced = -1
    /** Last time (seconds) the filtered speed was above the stop threshold. */
    var movedAt = born
    /** Frames in a row without a matching detection (hidden behind a building or an effect); 0 when just seen. */
    var coasted = 0

    /** "moving", "stopped" (not moving for a while: attacking or blocked) or "hidden" (no detection right now). */
    fun motionState(now: Double): String = when {
        coasted > 0 -> "hidden"
        now - movedAt >= 0.8 -> "stopped"
        else -> "moving"
    }

    fun predict(dt: Double) {
        motion.predict(dt)
        x = motion.x
        y = motion.y
        vx = motion.vx
        vy = motion.vy
    }

    fun correctMotion(mx: Double, my: Double, confidence: Double) {
        motion.correct(mx, my, confidence)
        x = motion.x
        y = motion.y
        vx = motion.vx
        vy = motion.vy
    }

    fun stopMotion() {
        // Buildings are stationary; do not let detector jitter create artificial movement.
        motion.freeze()
        vx = 0.0
        vy = 0.0
    }
    val scores = Array(2) { s -> DoubleArray(nUnits) { u -> det.scores[s][u].toDouble() } }
    val totalScores = Array(2) { s -> DoubleArray(nUnits) { u -> det.scores[s][u].toDouble() } }
    /** The tile where it was first detected (a unit is first seen close to where it was deployed). */
    val startX: Double = x
    val startY: Double = y

    init {
        countSides(det)
    }

    private fun countSides(det: CrScoredDet) {
        for (s in 0..1) {
            var mx = 0f
            for (u in 0 until nUnits) if (det.scores[s][u] > mx) mx = det.scores[s][u]
            sideVotes[s] += mx.toDouble()
        }
    }

    fun record(det: CrScoredDet) {
        for (s in 0..1) for (u in 0 until nUnits) {
            scores[s][u] = FADE * scores[s][u] + det.scores[s][u]
            totalScores[s][u] += det.scores[s][u].toDouble()
        }
        countSides(det)
    }

    fun bestSide(): Int = if (sideVotes[0] >= sideVotes[1]) 0 else 1

    val ally: Boolean get() = bestSide() == 0

    /** The unit (index) it most likely is, from the scores for [side] (best side if -1). */
    fun bestUnit(side: Int = -1, favoured: Set<Int> = emptySet(), others: Double = 1.0, recent: Boolean = true): Int {
        if (forced >= 0 && (side == 0 || (side < 0 && bestSide() == 0))) return forced
        val summed = if (recent) scores else totalScores
        val sd = if (side < 0) bestSide() else side
        var rated = summed[sd].copyOf()
        if (favoured.isNotEmpty()) {
            val weighted = DoubleArray(nUnits) { u -> rated[u] * (if (u in favoured) 1.0 else others) }
            var any = false
            for (v in weighted) if (v != 0.0) any = true
            if (any) rated = weighted
        }
        var best = 0
        for (u in 1 until nUnits) if (rated[u] > rated[best]) best = u
        return best
    }

    companion object {
        const val FADE = 0.9
    }
}

/** Follows the units the detector finds from one frame to the next (a port of the Windows project's Tracker). */
class CrTracker(private val data: CrData) {
    val tracks = ArrayList<CrTrack>()
    private var nextId = 0
    /** Matches that jumped far and changed the unit name: a rough measure of identity swaps (for the match report). */
    var suspectSwaps = 0
        private set
    private var last: Double? = null

    fun reset() {
        tracks.clear()
        last = null
    }

    fun step(dets: List<CrScoredDet>, sides: List<Int>, now: Double) {
        val l = last
        val dt = if (l == null) 0.0 else Math.max(now - l, 0.0)
        last = now
        if (dt > MAX_COAST) tracks.clear()
        for (t in tracks) t.predict(dt)
        val matchedTracks = HashSet<Int>()
        val matchedDets = HashSet<Int>()
        if (tracks.isNotEmpty() && dets.isNotEmpty()) {
            val cost = Array(tracks.size) { DoubleArray(dets.size) { 1e6 } }
            val gates = DoubleArray(tracks.size) { GATE }
            for (t in tracks.indices) {
                val tr = tracks[t]
                val unit = tr.bestUnit()
                val side = tr.bestSide()
                for (d in dets.indices) {
                    val det = dets[d]
                    val dist = Math.hypot(det.tx - tr.x, det.ty - tr.y)
                    // Moving units can travel farther between slow screen captures; the gate expands
                    // with predicted speed but remains bounded to avoid identity swaps in crowded fights.
                    val gate = GATE + Math.min(1.6, Math.hypot(tr.vx, tr.vy) * Math.min(dt, 1.0) * 0.55)
                    gates[t] = gate
                    if (dist > gate) continue
                    val confidenceCost = (1.0 - det.conf.coerceIn(0f, 1f)) * 0.35
                    cost[t][d] = dist + confidenceCost + (if (det.unit != unit) RENAME_COST else 0.0) + (if (sides[d] != side) SIDE_COST else 0.0)
                }
            }
            val match = CrHungarian.solve(cost, tracks.size, dets.size)
            for (t in tracks.indices) {
                val d = match[t]
                if (d >= 0 && cost[t][d] < gates[t] + RENAME_COST + SIDE_COST + 0.5) {
                    match(tracks[t], dets[d], now)
                    matchedTracks.add(t)
                    matchedDets.add(d)
                }
            }
        }
        for (i in tracks.indices) if (i !in matchedTracks) tracks[i].coasted++
        val kept = ArrayList<CrTrack>()
        for (i in tracks.indices) if (i in matchedTracks || now - tracks[i].seen <= MAX_COAST) kept.add(tracks[i])
        tracks.clear()
        tracks.addAll(kept)
        for (i in dets.indices) if (i !in matchedDets) tracks.add(newTrack(dets[i], now))
    }

    private fun match(tr: CrTrack, det: CrScoredDet, now: Double) {
        if (det.unit != tr.bestUnit() && Math.hypot(det.tx - tr.x, det.ty - tr.y) > 1.5) suspectSwaps++
        val x = det.tx.toDouble()
        val y = det.ty.toDouble()
        tr.correctMotion(x, y, det.conf.toDouble())
        tr.record(det)
        if (data.units[tr.bestUnit()].building) tr.stopMotion()
        tr.conf += 0.45 * (det.conf - tr.conf)
        tr.seen = now
        tr.hits += 1
        tr.coasted = 0
        if (Math.hypot(tr.vx, tr.vy) > STOP_SPEED) tr.movedAt = now
    }

    private fun newTrack(det: CrScoredDet, now: Double): CrTrack {
        nextId++
        return CrTrack(nextId, det.tx.toDouble(), det.ty.toDouble(), now, det.conf.toDouble(), det, now, data.units.size)
    }

    companion object {
        const val GATE = 2.5
        const val RENAME_COST = 1.0
        const val SIDE_COST = 2.0
        const val MAX_COAST = 2.5  // a phone read takes 0.5-1 s; with 0.6 every track was dropped before its second sighting
        const val MAX_SPEED = 3.5
        const val STOP_SPEED = 0.35  // tiles per second
    }
}

/** Tracks our units and the opponent's and names them (a port of the Windows project's UnitTracker). */
class CrUnitTracker(private val data: CrData) {
    val tracker = CrTracker(data)
    val tracks: List<CrTrack> get() = tracker.tracks

    /** A card we put down: its units, where, and when (same clock as [update]'s now). */
    private class Deploy(val t: Double, val tx: Int, val ty: Int, val units: List<Int>)
    private val deploys = ArrayList<Deploy>()

    fun reset() {
        tracker.reset()
        deploys.clear()
    }

    /** We know which card we played where: a new unit of ours appearing there is that card's unit, whatever the model says. */
    fun notePlay(units: List<Int>, tx: Int, ty: Int, now: Double) {
        if (units.isNotEmpty()) deploys.add(Deploy(now, tx, ty, units))
    }

    private fun claim(now: Double) {
        deploys.removeAll { now - it.t > 12.0 }
        if (deploys.isEmpty()) return
        for (t in tracks) {
            if (t.forced >= 0 || !t.ally) continue
            var best: Deploy? = null
            var bestD = 1e9
            for (d in deploys) {
                if (t.born < d.t - 0.5 || t.born > d.t + 6.0) continue
                val dist = Math.hypot(t.startX - d.tx, t.startY - d.ty)
                if (dist <= 5.5 && dist < bestD) { best = d; bestD = dist }
            }
            val d = best ?: continue
            var u = d.units[0]
            if (d.units.size > 1) for (c in d.units) if (t.totalScores[0][c] > t.totalScores[0][u]) u = c
            t.forced = u
        }
    }

    fun update(allies: List<CrScoredDet>, enemies: List<CrScoredDet>, now: Double, opponent: CrOpponent, allyUnits: Set<Int>): Pair<List<CrDet>, List<CrDet>> {
        val dets = ArrayList<CrScoredDet>()
        dets.addAll(allies)
        dets.addAll(enemies)
        val sides = ArrayList<Int>()
        for (i in allies.indices) sides.add(0)
        for (i in enemies.indices) sides.add(1)
        tracker.step(dets, sides, now)
        claim(now)
        val fav = opponent.favour()
        val favIdx = HashSet<Int>()
        for (u in data.units.indices) if (data.units[u].name in fav.first) favIdx.add(u)
        val outA = ArrayList<CrDet>()
        val outE = ArrayList<CrDet>()
        for (t in tracks) {
            if (!(t.hits >= 2 || t.conf >= 0.55)) continue
            val tx = Math.min(Math.max(Math.round(t.x).toInt(), 0), 17)
            val ty = Math.min(Math.max(Math.round(t.y).toInt(), 0), 31)
            if (t.ally) {
                val u = t.bestUnit(0, allyUnits, 0.0)
                outA.add(CrDet(data.units[u], true, tx, ty, t.conf.toFloat()))
            } else {
                val u = t.bestUnit(1, favIdx, fav.second.toDouble())
                outE.add(CrDet(data.units[u], false, tx, ty, t.conf.toFloat()))
            }
        }
        return Pair(outA, outE)
    }
}
