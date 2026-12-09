
package com.aiplayer.companion

/** One card the opponent put down: which card, when, and where it first appeared. */
class OppPlay(
    val card: String,
    val at: Long,
    val x: Int,
    val y: Int,
    val cost: Int
)

/**
 * Estimates opponent elixir from elapsed time and detected opponent card plays.
 */
class CrElixirModel {
    private var elixir = 5.0
    private var lastAt = 0L
    private var cappedSince = 0L

    private val counted = HashSet<Int>()
    private val lastCard = HashMap<String, Long>()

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

    val estimate: Float
        get() = elixir.toFloat()

    /**
     * Finds the card responsible for a detected unit.
     * Ambiguous units are not guessed unless exactly one candidate
     * belongs to the opponent's known deck.
     */
    private fun cardOfUnit(
        data: CrData,
        unit: String,
        known: List<String>
    ): CrCard? {
        var map = unitCards

        if (map == null) {
            val built = HashMap<String, ArrayList<CrCard>>()

            for (card in data.cards.values) {
                for (unitName in card.units) {
                    built.getOrPut(unitName) { ArrayList() }.add(card)
                }
            }

            val frozen = HashMap<String, List<CrCard>>()

            for ((unitName, cards) in built) {
                frozen[unitName] = cards
            }

            unitCards = frozen
            map = frozen
        }

        val candidates = map[unit] ?: return null

        if (candidates.size == 1) {
            return candidates[0]
        }

        val matches = candidates.filter { it.name in known }

        return if (matches.size == 1) matches[0] else null
    }

    /**
     * Updates opponent elixir and records detected opponent card plays.
     */
    fun update(
        st: CrState,
        data: CrData,
        nowMs: Long
    ): Float {

        if (lastAt == 0L) {
            lastAt = nowMs
        }

        val dt = ((nowMs - lastAt) / 1000.0)
            .coerceIn(0.0, 2.0)

        lastAt = nowMs

        val rate = when {
            st.overtime && st.timeLeft in 0..60 -> 1.0 / 0.93
            st.overtime || st.timeLeft in 0..60 -> 1.0 / 1.4
            else -> 1.0 / 2.8
        }

        elixir = (elixir + dt * rate).coerceAtMost(10.0)

        var sawPlay = false

        for (track in st.tracks) {

            // Ignore friendly and short-lived detections.
            if (track.ally || track.hits < 3) {
                continue
            }

            // Do not process a track twice.
            if (track.id in counted) {
                continue
            }

            // Resolve the card BEFORE marking the track as counted.
            // An ambiguous unit can become identifiable later.
            val card = cardOfUnit(
                data,
                track.unit,
                st.opponentCards
            ) ?: continue

            counted.add(track.id)

            val previous = lastCard[card.name] ?: 0L

            // Avoid counting duplicate detections of the same card.
            if (nowMs - previous < 1500L) {
                continue
            }

            lastCard[card.name] = nowMs

            plays.add(
                OppPlay(
                    card.name,
                    nowMs,
                    track.startX.toInt(),
                    track.startY.toInt(),
                    card.cost
                )
            )

            sawPlay = true

            // Subtract the actual card cost.
            if (card.cost > 0) {
                elixir = (elixir - card.cost).coerceAtLeast(0.0)
            }
        }

        // Correct possible estimation drift when opponent remains
        // at maximum elixir for an extended period without detected plays.
        if (elixir >= 9.95 && !sawPlay) {

            if (cappedSince == 0L) {
                cappedSince = nowMs
            }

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
