package com.aiplayer.companion

/** How the opponent plays: deck style, favourite lane, tempo, and where their elixir has just gone. */
class OppProfile(
    /** cycle, beatdown, siege, air, control or unknown. */
    val style: String,
    /** -1 (always right) .. +1 (always left); 0 when balanced or unknown. */
    val leftBias: Float,
    /** Average seconds between their last plays (0 when unknown). */
    val tempoSec: Float,
    val avgCost: Float,
    /** Elixir they put into the left / right lane in the last seconds (older plays count less). */
    val busyLeft: Float,
    val busyRight: Float,
    /** Elixir spent in the last 8 seconds, and the lane where most of it went. */
    val recentSpend: Float,
    val recentLeft: Boolean,
    /** Extra elixir we keep for defence against this kind of deck. */
    val reserveBonus: Int,
    /** How much their possible answers count against our attacks (1 = normal). */
    val counterWeight: Float
)

/** Everything the brain knows about the opponent at this moment. */
class OppContext(
    val cycle: CycleInfo,
    val plays: List<OppPlay>,
    val profile: OppProfile,
    /** Chance that each card is the next one they play (the key "?" stands for a card we never saw). */
    val nextProb: Map<String, Float>,
    val enemyElixir: Float
) {
    /** The cards that are probably in their hand now (chance at least [min]), most likely first. */
    fun likelyHand(min: Float): List<Pair<String, Float>> =
        cycle.inHand.entries.filter { it.value >= min }.sortedByDescending { it.value }.map { Pair(it.key, it.value) }

    fun busy(left: Boolean): Float = if (left) profile.busyLeft else profile.busyRight
}

/**
 * Builds the picture of the opponent from what we saw: their deck, the order of their plays (cycle counter), the lane
 * they use, how fast they play, how much elixir they have, and which card they are most likely to play next.
 */
object CrOppProfile {
    private val tanks = setOf(
        "giant", "golem", "royal_giant", "lava_hound", "pekka", "mega_knight", "electro_giant", "goblin_giant",
        "giant_skeleton", "elixir_golem", "rune_giant", "goblin_machine", "goblinstein"
    )
    private val fast = setOf(
        "hog_rider", "balloon", "ram_rider", "battle_ram", "royal_hogs", "miner", "goblin_drill", "skeleton_barrel",
        "wall_breakers", "goblin_barrel", "bandit", "boss_bandit", "prince", "dark_prince", "golden_knight", "mighty_miner"
    )
    private val air = setOf(
        "balloon", "minions", "minion_horde", "lava_hound", "inferno_dragon", "electro_dragon", "baby_dragon",
        "phoenix", "bats", "mega_minion", "skeleton_dragons", "flying_machine"
    )
    private val siege = setOf("x_bow", "mortar")

    fun isFast(card: String) = card in fast
    fun isTank(card: String) = card in tanks

    fun build(st: CrState, data: CrData, plays: List<OppPlay>, enemyElixir: Float, nowMs: Long): OppContext {
        val cycle = CrOppCycle.analyse(st.opponentCards, plays)
        val deck = LinkedHashSet<String>()
        deck.addAll(st.opponentCards)
        for (p in plays) deck.add(p.card)

        var costSum = 0
        var costN = 0
        var nTank = 0
        var nFast = 0
        var nAir = 0
        var nSiege = 0
        for (c in deck) {
            val cc = data.cards[c]
            if (cc != null && cc.cost > 0) {
                costSum += cc.cost
                costN++
            }
            if (c in tanks) nTank++
            if (c in fast) nFast++
            if (c in air) nAir++
            if (c in siege) nSiege++
        }
        val avgCost = if (costN > 0) costSum.toFloat() / costN else 3.8f

        // Lane, tempo and recent spending from the plays.
        var left = 0f
        var right = 0f
        var busyL = 0f
        var busyR = 0f
        var recent = 0f
        var recentL = 0f
        var recentR = 0f
        for (p in plays) {
            val cost = Math.max(p.cost, 1).toFloat()
            val isLeft = p.x < 9
            if (isLeft) left += cost else right += cost
            val age = Math.max(nowMs - p.at, 0L) / 1000f
            val w = cost * Math.exp(-age / 10.0).toFloat()
            if (isLeft) busyL += w else busyR += w
            if (age <= 8f) {
                recent += cost
                if (isLeft) recentL += cost else recentR += cost
            }
        }
        val laneTotal = left + right
        val bias = if (plays.size >= 3 && laneTotal > 0f) (left - right) / laneTotal else 0f
        var tempo = 0f
        if (plays.size >= 3) {
            val from = Math.max(0, plays.size - 8)
            tempo = (plays[plays.size - 1].at - plays[from].at) / 1000f / (plays.size - 1 - from)
        }

        val style = when {
            deck.size < 3 -> "unknown"
            nSiege > 0 -> "siege"
            nTank >= 1 && avgCost >= 3.9f -> "beatdown"
            nFast >= 3 || avgCost <= 3.3f -> "cycle"
            nAir >= 2 -> "air"
            else -> "control"
        }
        val reserveBonus = when (style) {
            "cycle" -> 1
            "air" -> 1
            else -> 0
        }
        val counterWeight = when (style) {
            "control" -> 1.2f
            "siege" -> 1.1f
            "cycle" -> 0.8f
            "beatdown" -> 0.9f
            else -> 1.0f
        }
        val profile = OppProfile(
            style, bias, tempo, avgCost, busyL, busyR, recent, recentL >= recentR, reserveBonus, counterWeight
        )
        return OppContext(cycle, plays, profile, predictNext(data, cycle, profile, enemyElixir), enemyElixir)
    }

    /**
     * Which card they will play next: a card must probably be in their hand, they must be able to pay for it soon,
     * fast cheap cards come early in a cycle deck, and tanks come when their elixir is high. Normalised to 1.
     */
    private fun predictNext(data: CrData, cycle: CycleInfo, profile: OppProfile, elixir: Float): Map<String, Float> {
        val raw = LinkedHashMap<String, Float>()
        val soon = elixir + 0.8f                 // about the elixir they will have when the next card comes
        var total = 0f
        for ((c, p) in cycle.inHand) {
            val cost = data.cards[c]?.cost ?: 4
            if (cost < 0) continue
            var w = p * ((soon - cost + 1f) / 2f).coerceIn(0.05f, 1f)
            if (profile.style == "cycle" && cost <= 3) w *= 1.3f
            if (c in tanks) w *= if (elixir >= 7f) 1.3f else 0.6f
            if (c in fast && elixir >= 5f) w *= 1.15f
            raw[c] = w
            total += w
        }
        if (cycle.unknownSlots > 0) {
            val w = cycle.unknownInHand * 0.5f
            raw["?"] = w
            total += w
        }
        val out = LinkedHashMap<String, Float>()
        if (total <= 0f) return out
        for ((c, w) in raw) out[c] = w / total
        return out
    }

    /** One line for the bot log (Persian, like the rest of the log). */
    fun describe(ctx: OppContext): String {
        val p = ctx.profile
        val styleFa = when (p.style) {
            "cycle" -> "سیکل"
            "beatdown" -> "بیت‌داون"
            "siege" -> "سیج"
            "air" -> "هوایی"
            "control" -> "کنترل"
            else -> "نامعلوم"
        }
        val lane = if (p.leftBias > 0.35f) "چپ" else if (p.leftBias < -0.35f) "راست" else "متعادل"
        val best = ctx.nextProb.entries.sortedByDescending { it.value }.take(2)
            .joinToString(",") { it.key + " " + Math.round(it.value * 100) + "%" }
        return "حریف: $styleFa/لاین $lane/تمپو ${"%.1f".format(p.tempoSec)}ث | بازی بعدی: $best"
    }
}
