package com.aiplayer.companion

import android.graphics.Bitmap

object CrBot {
    @Volatile var enabled = true
    private var vision: CrVision? = null
    private var policy: CrPolicy? = null
    private var failures = 0
    private var lastReadAt = 0L
    private var lastInBattle = false
    @Volatile private var queuedTap: GameAction? = null
    private var noPlayUntil = 0L
    private var lastHandSig = ""
    private var lastElixir = 0
    private var wasInBattle = false
    private const val MIN_READ_MS = 330L

    fun decide(frame: Bitmap): GameAction? {
        if (!enabled) return null
        val ctx = AiSettings.appContext ?: return null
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
            if (c == null) "?" else c.name + "(" + c.cost + ")" + (if (st.ready[i]) "✓" else "")
        }
        val opp = if (st.opponentCards.isEmpty()) "" else " | دک شناسایی‌شده حریف: " + st.opponentCards.joinToString(",")
        val own = if (st.ownDeckCards.isEmpty()) "" else " | دک خودیِ دیده‌شده: " + st.ownDeckCards.joinToString(",")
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
        val play = policy?.choose(st)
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
        queuedTap = GameAction.Tap(tile[0], tile[1], "محل استقرار ${play.note}")
        noPlayUntil = now + 1400L
        AdviceLog.info("$head | انتخاب ${st.hand[play.handIndex]?.name} | ${play.note} | در انتظار تأیید لمس کارت")
        return GameAction.Tap(card[0], card[1], "انتخاب کارت ${st.hand[play.handIndex]?.name}", cardSelection = true)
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
            AdviceLog.error("انتخاب کارت تأیید نشد؛ لمس محل استقرار لغو شد")
            noPlayUntil = System.currentTimeMillis() + 900L
            return null
        }
        noPlayUntil = System.currentTimeMillis() + 1400L
        return next
    }
}
