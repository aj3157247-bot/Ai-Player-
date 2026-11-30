package com.aiplayer.companion

/** One card the opponent put down: which card, when, and where it first appeared. */
class OppPlay(val card: String, val at: Long, val x: Int, val y: Int, val cost: Int)

/**
 * Estimate of the opponent's elixir. It starts at 5, fills at the real rate of the game (single, double and triple
 * elixir) and is reduced by the cost of every card whose units we see them put down. It is how the bot knows
 * when the opponent is empty (time to punish) and when he is full (time to be careful).
 */
class CrElixirModel {
    private var elixir = 5.0
    private var lastAt = 0L
    private val counted = HashSet<Int>()
    private val lastCard = HashMap<String, Long>()
    /** Every card of the opponent we saw played, in order (the input of the cycle counter). */
    val plays = ArrayList<OppPlay>()
    private var unitCard: HashMap<String, CrCard?>? = null

    fun reset() {
        elixir = 5.0
        lastAt = 0L
        counted.clear()
        lastCard.clear()
        plays.clear()
    }

    val estimate: Float get() = elixir.toFloat()

    private fun cardOfUnit(data: CrData, unit: String): CrCard? {
        var map = unitCard
        if (map == null) {
            map = HashMap()
            val seen = HashMap<String, Int>()
            val first = HashMap<String, CrCard>()
            for (c in data.cards.values) for (u in c.units) {
                seen[u] = (seen[u] ?: 0) + 1
                first[u] = c
            }
            for ((u, n) in seen) map[u] = if (n == 1) first[u] else null
            unitCard = map
        }
        return map[unit]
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
        for (t in st.tracks) {
            if (t.ally || t.hits < 3) continue
            if (!counted.add(t.id)) continue
            val card = cardOfUnit(data, t.unit) ?: continue
            val last = lastCard[card.name] ?: 0L
            if (nowMs - last < 1500L) continue
            lastCard[card.name] = nowMs
            plays.add(OppPlay(card.name, nowMs, t.startX.toInt(), t.startY.toInt(), card.cost))
            if (card.anywhere) continue
            elixir = Math.max(0.0, elixir - card.cost)
        }
        return elixir.toFloat()
    }
}
