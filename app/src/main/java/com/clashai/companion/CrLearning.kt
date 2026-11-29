package com.aiplayer.companion

import android.content.Context
import android.content.SharedPreferences

/**
 * Hybrid-learning facade. Stores confirmed moves and match outcomes locally.
 * The current learner is a contextual reward model; it does not fine-tune ONNX weights.
 */
object CrLearning {
    @Volatile private var prefs: SharedPreferences? = null
    @Volatile private var store: CrExperienceStore? = null

    fun init(context: Context) {
        if (prefs == null || store == null) synchronized(this) {
            if (prefs == null) prefs = context.applicationContext.getSharedPreferences("cr_ai_learning_v2", Context.MODE_PRIVATE)
            if (store == null) store = CrExperienceStore(context.applicationContext)
        }
    }

    fun isEnabled(): Boolean = prefs?.getBoolean("enabled", true) ?: true

    fun setEnabled(enabled: Boolean) {
        prefs?.edit()?.putBoolean("enabled", enabled)?.apply()
        AdviceLog.info(if (enabled) "یادگیری تجربه‌ای فعال شد" else "ثبت تجربهٔ یادگیری متوقف شد")
    }

    @Synchronized
    fun recordMove(card: String, role: String, ownDeck: List<String>, opponentDeck: List<String>, elixir: Int, threatCount: Int) {
        if (!isEnabled()) return
        val p = prefs
        store?.record(card, role, ownDeck, opponentDeck, elixir, threatCount)
        p?.edit()
            ?.putString("last_own_deck", ownDeck.distinct().joinToString(","))
            ?.putString("last_opponent_deck", opponentDeck.distinct().joinToString(","))
            ?.putInt("last_elixir", elixir)
            ?.putInt("last_threat_count", threatCount)
            ?.apply()
    }

    /** The user confirms the result; the app never guesses a win/loss from an arbitrary frame. */
    @Synchronized
    fun finishMatch(won: Boolean) {
        if (!isEnabled()) return
        val changed = store?.finishMatch(won) ?: false
        if (changed) {
            val p = prefs
            if (p != null) {
                p.edit()
                    .putInt("matches", p.getInt("matches", 0) + 1)
                    .putInt("wins", p.getInt("wins", 0) + if (won) 1 else 0)
                    .apply()
            }
            AdviceLog.info(if (won) "نتیجهٔ برد در حافظهٔ یادگیری ثبت شد" else "نتیجهٔ باخت برای اصلاح تصمیم‌ها ثبت شد")
        } else {
            AdviceLog.info("تجربهٔ معلقی برای ثبت نتیجه وجود ندارد")
        }
    }

    fun preference(card: String, role: String, ownDeck: List<String> = emptyList()): Float {
        if (!isEnabled()) return 1f
        return store?.preference(card, role, ownDeck) ?: 1f
    }

    fun summary(): String {
        val p = prefs ?: return "حافظهٔ یادگیری هنوز آماده نیست"
        val enabled = if (isEnabled()) "فعال" else "خاموش"
        val stats = store?.summary() ?: "پایگاه تجربه هنوز آماده نیست"
        val own = p.getString("last_own_deck", "").orEmpty().split(',').filter { it.isNotBlank() }
        return "یادگیری: $enabled\n$stats\nآخرین دک خودی: ${own.joinToString(", ").ifBlank { "هنوز ثبت نشده" }}"
    }
}
