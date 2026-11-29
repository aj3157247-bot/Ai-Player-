package com.aiplayer.companion

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kotlin.math.max
import kotlin.math.min

/**
 * On-device experience store for the hybrid learner.
 *
 * This is an online contextual-bandit foundation, not a neural-network trainer.
 * It stores confirmed actions and match outcomes, then exposes smoothed card/role
 * preferences to CrPolicy. Professional replay decisions can be imported later
 * through the same experience schema once a replay decoder is added.
 */
class CrExperienceStore(context: Context) : SQLiteOpenHelper(
    context.applicationContext, "cr_hybrid_learning.db", null, 1
) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE matches(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                started_at INTEGER NOT NULL,
                finished_at INTEGER,
                outcome INTEGER
            )""".trimIndent()
        )
        db.execSQL(
            """CREATE TABLE experiences(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                match_id INTEGER NOT NULL,
                card TEXT NOT NULL,
                role TEXT NOT NULL,
                own_deck TEXT NOT NULL,
                opponent_deck TEXT NOT NULL,
                elixir INTEGER NOT NULL,
                threat_count INTEGER NOT NULL,
                reward REAL,
                created_at INTEGER NOT NULL,
                FOREIGN KEY(match_id) REFERENCES matches(id)
            )""".trimIndent()
        )
        db.execSQL("CREATE INDEX idx_experience_card_role ON experiences(card, role)")
        db.execSQL("CREATE INDEX idx_experience_deck ON experiences(own_deck, card, role)")
        db.execSQL("CREATE INDEX idx_experience_match ON experiences(match_id)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    @Synchronized
    fun record(card: String, role: String, ownDeck: List<String>, opponentDeck: List<String>, elixir: Int, threats: Int) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            var matchId = -1L
            db.rawQuery("SELECT id FROM matches WHERE outcome IS NULL ORDER BY id DESC LIMIT 1", null).use {
                if (it.moveToFirst()) matchId = it.getLong(0)
            }
            if (matchId < 0L) {
                val values = android.content.ContentValues().apply { put("started_at", System.currentTimeMillis()) }
                matchId = db.insertOrThrow("matches", null, values)
            }
            val values = android.content.ContentValues().apply {
                put("match_id", matchId)
                put("card", card)
                put("role", role)
                put("own_deck", normalizeDeck(ownDeck))
                put("opponent_deck", normalizeDeck(opponentDeck))
                put("elixir", elixir.coerceIn(0, 10))
                put("threat_count", threats.coerceAtLeast(0))
                put("created_at", System.currentTimeMillis())
            }
            db.insertOrThrow("experiences", null, values)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    @Synchronized
    fun finishMatch(won: Boolean): Boolean {
        val db = writableDatabase
        val values = android.content.ContentValues().apply {
            put("finished_at", System.currentTimeMillis())
            put("outcome", if (won) 1 else 0)
        }
        val changed = db.update("matches", values, "outcome IS NULL", null) > 0
        if (changed) {
            db.execSQL(
                "UPDATE experiences SET reward=? WHERE match_id IN (SELECT id FROM matches WHERE outcome IS NOT NULL AND reward IS NULL)",
                arrayOf(if (won) 1.0 else -1.0)
            )
        }
        return changed
    }

    /** Smoothed win/loss preference; requires evidence and is deliberately bounded. */
    @Synchronized
    fun preference(card: String, role: String, ownDeck: List<String>): Float {
        val db = readableDatabase
        val deck = normalizeDeck(ownDeck)
        fun stats(where: String, args: Array<String>): Pair<Int, Double> {
            db.rawQuery(
                "SELECT COUNT(reward), COALESCE(SUM(CASE WHEN reward > 0 THEN 1 ELSE 0 END),0) FROM experiences WHERE reward IS NOT NULL AND $where",
                args
            ).use { c ->
                if (c.moveToFirst()) return Pair(c.getInt(0), c.getDouble(1))
            }
            return Pair(0, 0.0)
        }
        val local = stats("card=? AND role=? AND own_deck=?", arrayOf(card, role, deck))
        val global = stats("card=? AND role=?", arrayOf(card, role))
        val chosen = if (local.first >= 3) local else global
        if (chosen.first < 3) return 1f
        val rate = (chosen.second + 2.0) / (chosen.first + 4.0)
        return (0.80 + rate * 0.40).toFloat().coerceIn(0.80f, 1.20f)
    }

    @Synchronized
    fun summary(): String {
        val db = readableDatabase
        var matches = 0
        var wins = 0
        var actions = 0
        var pending = 0
        db.rawQuery("SELECT COUNT(*), COALESCE(SUM(CASE WHEN outcome=1 THEN 1 ELSE 0 END),0), COALESCE(SUM(CASE WHEN outcome IS NULL THEN 1 ELSE 0 END),0) FROM matches", null).use {
            if (it.moveToFirst()) { matches = it.getInt(0); wins = it.getInt(1); pending = it.getInt(2) }
        }
        db.rawQuery("SELECT COUNT(*) FROM experiences", null).use { if (it.moveToFirst()) actions = it.getInt(0) }
        return "مسابقات ثبت‌شده: $matches | بردها: $wins\nتجربه‌های حرکتی: $actions | مسابقات در انتظار نتیجه: $pending"
    }

    private fun normalizeDeck(cards: List<String>): String =
        cards.filter { it.isNotBlank() }.distinct().sorted().joinToString("+").ifBlank { "unknown" }
}
