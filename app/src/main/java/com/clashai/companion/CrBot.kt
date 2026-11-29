package com.aiplayer.companion

import android.content.Context
import android.graphics.Bitmap

object CrBot {
    @Volatile var enabled = true
    private var vision: CrVision? = null
    private var policy: CrPolicy? = null
    private var brain: CrBrain? = null
    private var failures = 0
    private var lastReadAt = 0L
    private var lastInBattle = false
    @Volatile private var queuedTap: GameAction? = null
    private data class PendingLearning(val card: String, val role: String, val ownDeck: List<String>, val opponentDeck: List<String>, val elixir: Int, val threats: Int)
    @Volatile private var pendingLearning: PendingLearning? = null
    private var noPlayUntil = 0L
    private var lastHandSig = ""
    private var lastElixir = 0
    private var wasInBattle = false
    private const val MIN_READ_MS = 240L

    /** The vision engine, shared with the learner. */
    fun visionFor(ctx: Context): CrVision? {
        var v = vision
        if (v == null) {
            try {
                v = CrVision(ctx)
                vision = v
                policy = CrPolicy(v.data)
            } catch (e: Throwable) {
                return null
            }
        }
        return v
    }

    fun decide(frame: Bitmap): GameAction? {
        if (CrMode.learning) return null   // learning only watches
        if (!enabled) return null
        val ctx = AiSettings.appContext ?: return null
        CrLearning.init(ctx)
        CrPlayMemory.init(ctx)
        val now = System.currentTimeMillis()
        // The placement tap is released only by the Accessibility callback after
        // Android confirms that the card-selection gesture completed.
        if (queuedTap != null) return GameAction.Wait
        if (now - lastReadAt < MIN_READ_MS) return if (lastInBattle) GameAction.Wait else null
        var v = vision
        if (v == null) {
            try {
                v = CrVision(ctx)
                vision = v
                policy = CrPolicy(v.data)
            } catch (e: Throwable) {
                enabled = false
                AdviceLog.error("بارگذاری موتور بینایی ناموفق بود: ${e.message ?: e.javaClass.simpleName}")
                return null
            }
        }
        val vv = v ?: return null
        lastReadAt = now
        val st = try { vv.read(frame) } catch (e: Throwable) {
            failures++
            if (failures >= 3) {
                enabled = false
                AdviceLog.error("خوانش تصویر چند بار خطا داد؛ لمس خودکار برای ایمنی متوقف شد: ${e.message}")
            }
            return null
        }
        failures = 0
        lastInBattle = st.inBattle
        if (!st.inBattle) {
            if (wasInBattle) { vv.reset(); wasInBattle = false }
            return null
        }
        wasInBattle = true
        val handText = (0..3).joinToString(" ") { i ->
            val c = st.hand[i]
            if (c == null) "?" else c.name + "(" + c.cost + ")" + (if (st.handArt.getOrNull(i)?.endsWith("_ev1") == true) " EVO" else "") + (if (st.ready[i]) "✓" else "")
        }
        val own = if (st.ownDeck.isEmpty()) "" else " | دک خودی: " + st.ownDeck.take(8).joinToString(",")
        val opp = if (st.opponentCards.isEmpty()) "" else " | حریف: " + st.opponentCards.joinToString(",")
        val head = "کلش رویال محلی | الکسیر ${st.elixir} | دشمن ${st.enemies.size} | $handText$own$opp"
        val sig = st.handArt.joinToString(",")
        if (now < noPlayUntil && sig == lastHandSig && st.elixir >= lastElixir) {
            AdviceLog.info("$head | منتظر اثر حرکت")
            return GameAction.Wait
        }
        // Fail safe: never play a guessed card when any of the four hand slots is not recognised.
        if (st.hand.size < 4 || (0..3).any { st.hand[it] == null }) {
            AdviceLog.info("$head | تشخیص کارت نامطمئن؛ حرکت انجام نشد")
            return GameAction.Wait
        }
        // What was learned from watching comes first, when it fits the situation well; else the built-in play.
        val learned = if (CrPlayMemory.useLearned) CrPlayMemory.suggest(st) else null
        if (brain == null && CrPlayMemory.useBrain) brain = try { CrBrain(ctx) } catch (e: Throwable) { null }
        val b = if (CrPlayMemory.useBrain) brain else null
        val brainPlay = try { b?.choose(st, learned) } catch (e: Throwable) { null }
        val play = brainPlay ?: learned ?: policy?.choose(st)
        if (play == null) {
            AdviceLog.info("$head | صبر")
            return GameAction.Wait
        }
        if (play.handIndex !in 0..3 || play.tx !in 0..17 || play.ty !in 0..31) {
            AdviceLog.error("حرکت نامعتبر تشخیص داده شد؛ لمس لغو شد")
            return GameAction.Wait
        }
        val card = CrGeo.handCenter(play.handIndex, frame.width, frame.height)
        val tile = CrGeo.tileCenter(play.tx, play.ty, frame.width, frame.height)
        if (card.any { !it.isFinite() || it !in 0.02f..0.98f } || tile.any { !it.isFinite() || it !in 0.02f..0.98f }) {
            AdviceLog.error("مختصات کارت یا زمین خارج از محدوده است؛ لمس لغو شد")
            return GameAction.Wait
        }
        lastHandSig = sig
        lastElixir = st.elixir
        val chosenCard = st.hand[play.handIndex]!!
        val role = if (play.note.contains("دفاع")) "defense" else if (play.note.contains("حمله") || play.note.contains("پشتیبان")) "attack" else "cycle"
        pendingLearning = PendingLearning(chosenCard.name, role, st.ownDeck.toList(), st.opponentCards.toList(), st.elixir, st.enemies.size)
        queuedTap = GameAction.Tap(tile[0], tile[1], "محل استقرار ${play.note}")
        noPlayUntil = now + 1400L
        AdviceLog.info("$head | انتخاب ${st.hand[play.handIndex]?.name} | ${play.note} | ${b?.lastExplain ?: ""} | در انتظار تأیید لمس کارت")
        return GameAction.Tap(card[0], card[1], "انتخاب کارت ${st.hand[play.handIndex]?.name}", cardSelection = true)
    }


    /** Reset all per-session/per-battle memory so a newly selected deck is never constrained by the previous one. */
    @Synchronized
    fun resetSession() {
        vision?.reset()
        queuedTap = null
        pendingLearning = null
        noPlayUntil = 0L
        lastHandSig = ""
        lastElixir = 0
        lastReadAt = 0L
        lastInBattle = false
        wasInBattle = false
        failures = 0
    }

    /** Clear a queued placement when screen capture or the bot is stopped. */
    @Synchronized
    fun cancelPendingTouch() {
        queuedTap = null
        noPlayUntil = System.currentTimeMillis() + 900L
    }

    /** Called only from the Accessibility gesture result callback. */
    @Synchronized
    fun onCardSelectionCompleted(success: Boolean): GameAction? {
        val next = queuedTap
        queuedTap = null
        if (!success) {
            pendingLearning = null
            AdviceLog.error("انتخاب کارت تأیید نشد؛ لمس محل استقرار لغو شد")
            noPlayUntil = System.currentTimeMillis() + 900L
            return null
        }
        noPlayUntil = System.currentTimeMillis() + 1400L
        return next
    }

    /** Count a move only after Android confirms the placement gesture, not just the card tap. */
    @Synchronized
    fun onPlacementCompleted(success: Boolean) {
        val pending = pendingLearning
        pendingLearning = null
        if (success && pending != null) {
            CrLearning.recordMove(pending.card, pending.role, pending.ownDeck, pending.opponentDeck, pending.elixir, pending.threats)
        } else if (!success) {
            AdviceLog.error("قرار دادن کارت تأیید نشد؛ این حرکت در حافظهٔ یادگیری ثبت نشد")
        }
    }
}
