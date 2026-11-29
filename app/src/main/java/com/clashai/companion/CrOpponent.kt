package com.aiplayer.companion

/** The opponent's cards, worked out from the units they put down (a port of the Windows project's OpponentDeck). */
class CrOpponent(private val data: CrData) {
    var cards: List<String> = emptyList()
        private set
    private var unresolved: Set<String> = emptySet()
    private val seen = LinkedHashMap<Int, Pair<String, Double?>>()
    private val observedUnique = LinkedHashSet<String>()
    private val cardsOf = HashMap<String, MutableList<String>>()

    init {
        for (c in data.cards.values) for (u in c.units) cardsOf.getOrPut(u) { ArrayList() }.add(c.name)
    }

    fun reset() {
        cards = emptyList()
        unresolved = emptySet()
        seen.clear()
        observedUnique.clear()
    }

    fun update(tracks: List<CrTrack>) {
        var changed = false
        for (t in tracks) {
            if (t.ally || t.hits < MIN_FRAMES) continue
            val unit = data.units[t.bestUnit(1, emptySet(), 1.0, false)].name
            val possibleCards = cardsOf[unit].orEmpty()
            if (possibleCards.size == 1) observedUnique.add(possibleCards[0])
            val cur = Pair(unit, t.born as Double?)
            if (seen[t.id] != cur) {
                seen[t.id] = cur
                changed = true
            }
        }
        if (changed) rebuild()
    }

    /** (favoured unit names, others' weight) for naming the opponent's units. */
    fun favour(): Pair<Set<String>, Float> {
        val possible = possibleUnits()
        if (possible.isEmpty()) return Pair(emptySet(), 1f)
        return Pair(possible, if (complete()) 0f else NEW_CARD_WEIGHT)
    }

    private fun playedTwice(): List<String> {
        val starts = LinkedHashMap<String, MutableList<Double?>>()
        for (e in seen.values) starts.getOrPut(e.first) { ArrayList() }.add(e.second)
        val out = ArrayList<String>()
        for ((unit, born) in starts) {
            val times = born.filterNotNull()
            val sure = times.size < born.size
            if (sure || (times.isNotEmpty() && times.max() - times.min() >= REPLAY_GAP)) out.add(unit)
        }
        return out
    }

    private fun rebuild() {
        val support = LinkedHashMap<String, Int>()
        val ambiguous = ArrayList<String>()
        for (unit in playedTwice()) {
            val cs = cardsOf[unit] ?: continue
            if (cs.size == 1) {
                var n = 0
                for (e in seen.values) if (e.first == unit) n++
                support[cs[0]] = (support[cs[0]] ?: 0) + n
            } else if (cs.isNotEmpty()) ambiguous.add(unit)
        }
        val merged = LinkedHashSet<String>()
        merged.addAll(observedUnique)
        merged.addAll(support.keys.sortedByDescending { support[it] ?: 0 })
        var list: List<String> = merged.toList()
        if (list.size > DECK_SIZE) list = list.take(DECK_SIZE)
        cards = list
        unresolved = ambiguous.filter { !madeByKnown(it) }.toSet()
    }

    private fun madeByKnown(unit: String): Boolean = cards.any { (data.cards[it]?.units ?: emptyList()).contains(unit) }

    private fun cover(): List<String> {
        val cand = HashSet<String>()
        for (u in unresolved) cand.addAll(cardsOf[u] ?: emptyList())
        val sorted = cand.sorted()
        for (size in 0..unresolved.size) {
            val r = findCover(sorted, size, 0, ArrayList())
            if (r != null) return r
        }
        return emptyList()
    }

    private fun findCover(cand: List<String>, size: Int, start: Int, cur: ArrayList<String>): List<String>? {
        if (cur.size == size) {
            val made = HashSet<String>()
            for (c in cur) made.addAll(data.cards[c]?.units ?: emptyList())
            return if (made.containsAll(unresolved)) ArrayList(cur) else null
        }
        for (i in start until cand.size) {
            cur.add(cand[i])
            val r = findCover(cand, size, i + 1, cur)
            cur.removeAt(cur.size - 1)
            if (r != null) return r
        }
        return null
    }

    fun complete(): Boolean = cards.size + cover().size >= DECK_SIZE

    private fun possibleUnits(): Set<String> {
        val units = HashSet<String>()
        for (c in cards) units.addAll(data.cards[c]?.units ?: emptyList())
        units.addAll(unresolved)
        if (complete()) {
            for (u in unresolved) for (c in cardsOf[u] ?: emptyList()) units.addAll(data.cards[c]?.units ?: emptyList())
        }
        return units
    }

    companion object {
        const val DECK_SIZE = 8
        const val MIN_FRAMES = 2
        const val REPLAY_GAP = 5.0
        const val NEW_CARD_WEIGHT = 0.5f
    }
}
