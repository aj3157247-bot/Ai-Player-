package com.aiplayer.companion

/** One card the opponent put down: which card, when, and where it first appeared. */
class OppPlay(val card: String, val at: Long, val x: Int, val y: Int, val cost: Int)

/**
 * Estimate of the opponent's elixir. It starts at 5, fills at the real rate of the game (single, double and triple
 * elixir) and is reduced by the cost of every card whose units we see them put down. It is how the bot knows
 * when the opponent is empty (time to punish) and when he is full (time to be careful).
 *
 * Two kinds of drift are corrected: plays we cannot see (spells, misreads) make the estimate too high, so a long
 * stretch at the 10 cap without any play we saw is pulled back a little; and the estimate never goes below zero.
 */
class CrElixirModel {
    private var elixir = 5.0
    private var lastAt = 0L
    private var cappedSince = 0L
    private val counted = HashSet<Int>()
    private val lastCard = HashMap<String, Long>()
    /** Every card of the opponent we saw played, in order (the input of the cycle counter). */
    val plays = ArrayList<OppPlay>()
    private var unitCards: HashMap<String, List<CrCard>>? = null

    fun reset() {
        elixir = 5.0
        lastAt = 0L
        cappedSince = 0L
        counted.clear()
        lastCard.clear()
        plays.clear()
    }

    val estimate: Float get() = elixir.toFloat()

    /**
     * The card that made [unit]. A unit made by exactly one card names it. A unit shared by several cards (skeletons,
     * goblins, barbarians ...) is resolved with the opponent's known cards: only when exactly one of the candidates
     * is a known card of theirs it is that card, otherwise nothing is guessed.
     */
    private fun cardOfUnit(data: CrData, unit: String, known: List<String>): CrCard? {
        var map = unitCards
        if (map == null) {
            val built = HashMap<String, ArrayList<CrCard>>()
            for (c in data.cards.values) for (u in c.units) built.getOrPut(u) { ArrayList() }.add(c)
            val frozen = HashMap<String, List<CrCard>>()
            for ((u, l) in built) frozen[u] = l
            unitCards = frozen
            map = frozen
        }
        val cands = map[unit] ?: return null
        if (cands.size == 1) return cands[0]
        val hit = cands.filter { it.name in known }
        return if (hit.size == 1) hit[0] else null
    }

    /** Moves the estimate forward to [nowMs] and subtracts what the opponent has just played. */
    fun update(st: CrState, data: CrData, nowMs: Long): Float {
        if (lastAt == 0L) lastAt = nowMs
        val dt = Math.min((nowMs - lastAt) / 1000.0, 2.0)
        lastAt = nowMs
        val rate = if (st.overtime && st.timeLeft in 0..60) 1.0 / 0.93
        else if (st.overtime || st.timeLeft in 0..60) 1.0 / 1.4
        else 1.0 / 2.8
        elixir = Math.min(10.0, elixir + dt * rate)
        var sawPlay = false
        for (t in st.tracks) {
            // Ignore weak or short-lived tracks: a false unit name must not spend imaginary elixir.
            if (t.ally || t.hits < 3 || t.conf < 0.48) continue
            if (t.id in counted) continue
            // Resolve the unit against the opponent deck BEFORE marking this track as handled.
            // An initially ambiguous unit may become identifiable after more cards are observed.
            val card = cardOfUnit(data, t.unit, st.opponentCards) ?: continue
            counted.add(t.id)
            val last = lastCard[card.name] ?: 0L
            if (nowMs - last < 1500L) continue
            lastCard[card.name] = nowMs
            plays.add(OppPlay(card.name, nowMs, t.startX.toInt(), t.startY.toInt(), card.cost))
            sawPlay = true
            // Every card costs its elixir, spell-like ones (Goblin Barrel, Drill) included.
            if (card.cost > 0) elixir = Math.max(0.0, elixir - card.cost)
        }
        // At the cap with no play seen for a long time: they are probably spending on things we cannot see.
        if (elixir >= 9.95 && !sawPlay) {
            if (cappedSince == 0L) cappedSince = nowMs
            if (nowMs - cappedSince > 9000L) {
                elixir = 8.5
                cappedSince = nowMs
            }
        } else {
            cappedSince = 0L
        }
        return elixir.toFloat()
    }
}
