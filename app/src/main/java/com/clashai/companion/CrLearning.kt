package com.aiplayer.companion

import android.content.Context
import android.content.SharedPreferences

/**
 * Small on-device reinforcement memory. It does not retrain ONNX weights: it learns which
 * card/role choices correlate with user-confirmed wins and losses, and gently reweights future choices.
 */
object CrLearning {
    @Volatile private var prefs: SharedPreferences? = null

    fun init(context: Context) {
        if (prefs == null) synchronized(this) {
            if (prefs == null) prefs = context.applicationContext.getSharedPreferences("cr_ai_learning_v1", Context.MODE_PRIVATE)
        }
    }

    @Synchronized
    fun recordMove(card: String, role: String, ownDeck: List<String>, opponentDeck: List<String>, elixir: Int, threatCount: Int) {
        val p = prefs ?: return
        val generalKey = "$card|$role|*"
        val deckKey = ownDeck.distinct().sorted().joinToString("+").ifBlank { "unknown" }
        val contextualKey = "$card|$role|$deckKey"
        val pending = (p.getStringSet("pending", emptySet()) ?: emptySet()).toMutableSet()
        pending.add(generalKey)
        pending.add(contextualKey)
        p.edit()
            .putStringSet("pending", pending)
            .putString("last_own_deck", ownDeck.distinct().joinToString(","))
            .putString("last_opponent_deck", opponentDeck.distinct().joinToString(","))
            .putInt("last_elixir", elixir)
            .putInt("last_threat_count", threatCount)
            .apply()
    }

    /** User must confirm the result; no unverified win/loss is inferred from a screenshot. */
    @Synchronized
    fun finishMatch(won: Boolean) {
        val p = prefs ?: return
        val pending = p.getStringSet("pending", emptySet()) ?: emptySet()
        if (pending.isEmpty()) return
        val edit = p.edit()
        for (key in pending) {
            val suffix = if (won) "wins" else "losses"
            val prefKey = "$suffix:$key"
            edit.putInt(prefKey, p.getInt(prefKey, 0) + 1)
        }
        edit.putInt("matches", p.getInt("matches", 0) + 1)
        if (won) edit.putInt("wins", p.getInt("wins", 0) + 1)
        edit.putStringSet("pending", emptySet())
        edit.apply()
    }

    fun preference(card: String, role: String, ownDeck: List<String> = emptyList()): Float {
        val p = prefs ?: return 1f
        val deckKey = ownDeck.distinct().sorted().joinToString("+").ifBlank { "unknown" }
        val contextual = "$card|$role|$deckKey"
        val general = "$card|$role|*"
        fun factor(key: String): Pair<Int, Float> {
            val wins = p.getInt("wins:$key", 0)
            val losses = p.getInt("losses:$key", 0)
            return Pair(wins + losses, (wins + 2f) / (wins + losses + 4f))
        }
        val local = factor(contextual)
        val global = factor(general)
        val rate = if (local.first >= 2) local.second else global.second
        val samples = if (local.first >= 2) local.first else global.first
        if (samples < 2) return 1f
        return (0.85f + rate * 0.30f).coerceIn(0.85f, 1.15f)
    }

    fun summary(): String {
        val p = prefs ?: return "حافظهٔ یادگیری هنوز آماده نیست"
        val matches = p.getInt("matches", 0)
        val wins = p.getInt("wins", 0)
        val pending = ((p.getStringSet("pending", emptySet())?.size ?: 0) + 1) / 2
        val own = p.getString("last_own_deck", "").orEmpty().split(',').filter { it.isNotBlank() }
        return "حافظهٔ مسابقات: $matches | برد ثبت‌شده: $wins | حرکت‌های تأییدشده در انتظار نتیجه: $pending\nآخرین دک خودی: ${own.joinToString(", ").ifBlank { "هنوز ثبت نشده" }}"
    }
}
