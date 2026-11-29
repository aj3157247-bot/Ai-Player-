package com.aiplayer.companion

import android.content.Context
import kotlin.random.Random

/** Synthetic tactical drills for offline experimentation, not a faithful Clash Royale game simulator. */
object CrOfflineSelfPlay {
    data class CardProfile(val name: String, val cost: Int, val roles: Set<String>)
    data class DrillResult(val episodes: Int, val samplesSaved: Int, val averageReward: Double)

    /** Uses arbitrary supplied decks, so neither side is hard-coded to one deck. */
    fun train(context: Context, ownDeck: List<CardProfile>, enemyDeck: List<CardProfile>, episodes: Int = 300, seed: Int = 7): DrillResult {
        require(ownDeck.isNotEmpty() && enemyDeck.isNotEmpty())
        val rng = Random(seed)
        var total = 0.0
        var saved = 0
        repeat(episodes.coerceIn(1, 5000)) { episode ->
            val elixir = rng.nextInt(0, 11)
            val pressure = rng.nextInt(0, 11)
            val enemyThreat = enemyDeck.random(rng)
            val affordable = ownDeck.filter { it.cost <= elixir }
            if (affordable.isEmpty()) return@repeat
            val roleNeeded = when {
                pressure >= 7 -> "defense"
                enemyThreat.roles.contains("air") && rng.nextBoolean() -> "anti_air"
                elixir >= 8 -> "support"
                else -> "cycle"
            }
            val chosen = affordable.maxByOrNull { card ->
                val roleFit = if (card.roles.any { it.equals(roleNeeded, true) }) 1.0 else 0.0
                val efficiency = (11 - card.cost) / 10.0
                val overcommitPenalty = if (pressure < 5 && card.cost >= 6) 0.25 else 0.0
                roleFit * 0.65 + efficiency * 0.25 - overcommitPenalty + rng.nextDouble(-0.08, 0.08)
            } ?: return@repeat
            val role = if (chosen.roles.any { it.equals(roleNeeded, true) }) roleNeeded else chosen.roles.firstOrNull() ?: "cycle"
            val fit = if (role == roleNeeded) 1.0 else -0.25
            val economy = ((elixir - chosen.cost).coerceAtLeast(0) / 10.0)
            val pressureValue = if (pressure >= 7 && role == "defense") 0.35 else if (pressure >= 7) -0.35 else 0.0
            val reward = (fit * 0.55 + economy * 0.25 + pressureValue + rng.nextDouble(-0.12, 0.12)).coerceIn(-1.0, 1.0)
            val situation = CrHybridLearning.Situation(chosen.name, role, ownDeck.map { it.name }, enemyDeck.map { it.name }, elixir, pressure, if (rng.nextBoolean()) "left" else "right", when { episode % 3 == 0 -> "early"; episode % 3 == 1 -> "mid"; else -> "late" })
            CrHybridLearning.record(context, CrHybridLearning.Experience(situation, reward, "self_play", "synthetic tactical drill; not a match replay"))
            total += reward; saved++
        }
        return DrillResult(episodes, saved, if (saved == 0) 0.0 else total / saved)
    }
}
