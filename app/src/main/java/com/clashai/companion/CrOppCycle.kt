package com.aiplayer.companion

/**
 * What the opponent's cycle says about the cards they can play right now.
 * [inHand] maps each known card to the chance (0..1) that it is in their hand at this moment.
 */
class CycleInfo(
    val inHand: Map<String, Float>,
    /** Cards of their deck seen so far (played at least once, or named by the deck reader). */
    val knownCount: Int,
    /** Cards of their deck we have not seen yet (often spells, which leave no unit behind to see). */
    val unknownSlots: Int,
    /** Expected number of those unseen cards that sit in their hand. */
    val unknownInHand: Float,
    /** Number of plays still needed before the card is back in their hand (0 = it is there now). */
    val playsUntilHand: Map<String, Int>
) {
    /** True once all eight cards are known: the hand prediction is then reliable. */
    val complete: Boolean get() = unknownSlots == 0

    fun chance(card: String): Float = inHand[card] ?: 0f

    fun chanceAny(cards: Set<String>): Float {
        var p = 0f
        for ((c, v) in inHand) if (c in cards) p += v
        return p.coerceAtMost(4f)
    }
}

/**
 * Counts the opponent's cycle. Every card has 8 places: 4 in hand and 4 waiting. A card that was just played goes to
 * the back of the line, so it comes back after exactly 4 other plays. From the order of the plays we see we can tell
 * which cards the opponent holds now. Spells and other cards that leave nothing to see are invisible; that is why
 * the answer is a chance, not a certainty, until all eight cards are known.
 */
object CrOppCycle {
    private const val DECK = 8
    private const val HAND = 4

    fun analyse(known: List<String>, plays: List<OppPlay>): CycleInfo {
        val last = HashMap<String, Int>()
        for (i in plays.indices) last[plays[i].card] = i
        val cards = LinkedHashSet<String>()
        cards.addAll(known)
        for (p in plays) cards.add(p.card)
        val n = plays.size
        val inHand = LinkedHashMap<String, Float>()
        val until = LinkedHashMap<String, Int>()
        var expected = 0f
        for (c in cards) {
            val li = last[c]
            if (li == null) {
                // Named by the deck reader but never played: it was in the starting line, about half of them in hand.
                inHand[c] = 0.5f
                until[c] = 0
                expected += 0.5f
                continue
            }
            val after = n - 1 - li          // plays since this card was played
            val p = when {
                after >= HAND -> 0.95f       // back in the hand
                after == HAND - 1 -> 0.2f    // the "next" card: arrives with their next play
                after == HAND - 2 -> 0.08f
                else -> 0.03f                // just played: at the back of the line
            }
            inHand[c] = p
            until[c] = (HAND - after).coerceAtLeast(0)
            expected += p
        }
        val unknown = (DECK - cards.size).coerceAtLeast(0)
        // The hand always holds four cards; what the known cards do not explain belongs to the unseen ones.
        val unknownInHand = if (unknown == 0) 0f else (HAND - expected).coerceIn(0f, unknown.toFloat())
        return CycleInfo(inHand, cards.size, unknown, unknownInHand, until)
    }
}
