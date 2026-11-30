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
    val playsUntilHand: Map<String, Int>,
    /** Chance that the card is the one shown as "next" (it enters their hand with their next play). */
    val next: Map<String, Float> = emptyMap(),
    /** Chance that the "next" slot holds a card we have never seen. */
    val hiddenNext: Float = 0f
) {
    /** True once all eight cards are known: the hand prediction is then reliable. */
    val complete: Boolean get() = unknownSlots == 0

    fun chance(card: String): Float = inHand[card] ?: 0f

    fun chanceNext(card: String): Float = next[card] ?: 0f

    fun chanceAny(cards: Set<String>): Float {
        var p = 0f
        for ((c, v) in inHand) if (c in cards) p += v
        return p.coerceAtMost(4f)
    }
}

/**
 * Counts the opponent's cycle with a particle filter.
 *
 * Every deck has 8 places: 4 in hand, 1 "next" and 3 waiting. A played card goes to the back of the line, so it is
 * back in the hand after exactly 4 other plays. The catch is that we only see plays that leave a unit on the field:
 * spells, and any card the reader missed, shift the line without us noticing. A fixed rule ("played 4 plays ago, so
 * it is in the hand") is then wrong exactly when it matters.
 *
 * Instead we keep a few hundred guesses (particles) of the whole line. Each play we see keeps only the guesses in
 * which that card could really be played, and guesses are allowed to contain one or two unseen plays right before it
 * (with a price). The chance of a card being in the hand is the share of surviving guesses that have it there.
 * Cards we never saw are placeholders that fill the remaining places of the deck.
 * (On simulated games with two unseen spells this halves the error of the old fixed rule.)
 */
object CrOppCycle {
    private const val DECK = 8
    private const val HAND = 4
    private const val PARTICLES = 320
    /** Weight factor of a guess that needed an unseen play to make the observed play legal. */
    private const val HIDDEN_PRICE = 0.9
    /** Weight of a guess in which the card could not be in the hand at all (a misread). */
    private const val FORCED_WEIGHT = 0.02

    private var cacheKey: String? = null
    private var cacheVal: CycleInfo? = null

    /** The line after playing card [c] (it should be in the hand, places 0..3). */
    private fun applyPlay(l: IntArray, c: Int): IntArray {
        val n = l.copyOf()
        var h = 0
        while (h < HAND && l[h] != c) h++
        if (h >= HAND) h = 0
        n[h] = l[4]
        n[4] = l[5]
        n[5] = l[6]
        n[6] = l[7]
        n[7] = c
        return n
    }

    private fun inHand(l: IntArray, c: Int): Boolean {
        for (i in 0 until HAND) if (l[i] == c) return true
        return false
    }

    @Synchronized
    fun analyse(known: List<String>, plays: List<OppPlay>): CycleInfo {
        val names = LinkedHashSet<String>()
        names.addAll(known)
        for (p in plays) names.add(p.card)
        val list = names.toList().take(DECK)
        val sb = StringBuilder()
        for (n in list) sb.append(n).append(',')
        sb.append('|')
        for (p in plays) sb.append(p.card).append(',')
        val key = sb.toString()
        val cached = cacheVal
        if (key == cacheKey && cached != null) return cached
        val info = compute(list, plays)
        cacheKey = key
        cacheVal = info
        return info
    }

    private fun compute(list: List<String>, plays: List<OppPlay>): CycleInfo {
        val k = list.size
        val unk = DECK - k
        val rnd = java.util.Random(list.hashCode().toLong() * 31L + plays.size)
        var parts = ArrayList<IntArray>(PARTICLES)
        for (p in 0 until PARTICLES) {
            val l = IntArray(DECK) { it }
            for (i in DECK - 1 downTo 1) {          // Fisher-Yates shuffle
                val j = rnd.nextInt(i + 1)
                val t = l[i]
                l[i] = l[j]
                l[j] = t
            }
            parts.add(l)
        }
        // How likely an unseen play happened right before a seen one: more unseen cards, more unseen plays.
        val q = if (unk > 0) Math.min(0.5, unk / 8.0) * 0.8 else 0.0

        for (p in plays) {
            val c = list.indexOf(p.card)
            if (c < 0) continue                      // a ninth "card": a misread, ignore it
            val cand = ArrayList<IntArray>(parts.size * 2)
            val wts = ArrayList<Double>(parts.size * 2)
            for (l in parts) {
                var any = false
                if (inHand(l, c)) {
                    cand.add(applyPlay(l, c))
                    wts.add(1.0 - q)
                    any = true
                }
                if (q > 0.0) {
                    var cur = l
                    var w = 1.0
                    for (hidden in 1..2) {
                        // The unseen play is one of the unseen cards that sit in the hand.
                        val slots = ArrayList<Int>()
                        for (i in 0 until HAND) if (cur[i] >= k) slots.add(cur[i])
                        if (slots.isEmpty()) break
                        cur = applyPlay(cur, slots[rnd.nextInt(slots.size)])
                        w *= q * HIDDEN_PRICE
                        if (inHand(cur, c)) {
                            cand.add(applyPlay(cur, c))
                            wts.add(w)
                            any = true
                        }
                    }
                }
                if (!any) {
                    // Not possible in this guess at all: count it as a misread, keep the guess alive but cheap.
                    val f = l.copyOf()
                    var pos = 0
                    while (pos < DECK && f[pos] != c) pos++
                    if (pos < DECK) {
                        val t = f[0]
                        f[0] = f[pos]
                        f[pos] = t
                        cand.add(applyPlay(f, c))
                        wts.add(FORCED_WEIGHT)
                    }
                }
            }
            if (cand.isEmpty()) continue
            var total = 0.0
            for (w in wts) total += w
            if (total <= 0.0) continue
            // Systematic resampling back to a fixed number of guesses.
            val resampled = ArrayList<IntArray>(PARTICLES)
            val step = total / PARTICLES
            var pointer = rnd.nextDouble() * step
            var acc = 0.0
            var idx = 0
            for (n in 0 until PARTICLES) {
                while (idx < cand.size - 1 && acc + wts[idx] < pointer) {
                    acc += wts[idx]
                    idx++
                }
                resampled.add(cand[idx])
                pointer += step
            }
            parts = resampled
        }

        val inHandCount = IntArray(DECK)
        val nextCount = IntArray(DECK)
        val untilSum = IntArray(DECK)
        var hiddenInHand = 0
        var hiddenNext = 0
        for (l in parts) {
            for (pos in 0 until DECK) {
                val card = l[pos]
                if (card >= k) {
                    if (pos < HAND) hiddenInHand++
                    if (pos == HAND) hiddenNext++
                    continue
                }
                if (pos < HAND) inHandCount[card]++
                if (pos == HAND) nextCount[card]++
                untilSum[card] += if (pos < HAND) 0 else pos - (HAND - 1)
            }
        }
        val n = parts.size.toFloat()
        val inHandMap = LinkedHashMap<String, Float>()
        val nextMap = LinkedHashMap<String, Float>()
        val until = LinkedHashMap<String, Int>()
        for (i in 0 until k) {
            inHandMap[list[i]] = inHandCount[i] / n
            nextMap[list[i]] = nextCount[i] / n
            until[list[i]] = Math.round(untilSum[i] / n)
        }
        val unknownInHand = if (unk == 0) 0f else hiddenInHand / n
        return CycleInfo(inHandMap, k, unk, unknownInHand, until, nextMap, if (unk == 0) 0f else hiddenNext / n)
    }
}
