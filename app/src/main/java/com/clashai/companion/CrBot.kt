package com.aiplayer.companion

import android.graphics.Bitmap

/**
 * The local Clash Royale player: it reads the battle with the ONNX models of the Windows project (elixir, timer,
 * hand, tower HP, every unit on the field), decides with CrPolicy and taps like the Windows bot does (tap the card,
 * then tap the tile). It needs no internet. Outside a battle it returns null and the normal module handles the menus.
 */
object CrBot {
    @Volatile var enabled = true
    private var vision: CrVision? = null
    private var policy: CrPolicy? = null
    private var failures = 0
    private var lastReadAt = 0L
    private var lastInBattle = false
    private var queuedTap: GameAction? = null
    private var queuedAt = 0L
    private var noPlayUntil = 0L
    private var lastHandSig = ""
    private var lastElixir = 0
    private var wasInBattle = false

    private const val MIN_READ_MS = 330L

    fun decide(frame: Bitmap): GameAction? {
        if (!enabled) return null
        val ctx = AiSettings.appContext ?: return null
        val now = System.currentTimeMillis()

        val q = queuedTap
        if (q != null) {
            if (now >= queuedAt) {
                queuedTap = null
                noPlayUntil = now + 1000L
                return q
            }
            return GameAction.Wait
        }
        if (now - lastReadAt < MIN_READ_MS) return if (lastInBattle) GameAction.Wait else null

        var v = vision
        if (v == null) {
            try {
                v = CrVision(ctx)
                vision = v
                policy = CrPolicy(v.data)
            } catch (e: Throwable) {
                enabled = false
                AdviceLog.error("بینایی محلی کلش رویال بارگذاری نشد؛ از هوش مصنوعی ابری استفاده می‌شود: " + (e.message ?: e.javaClass.simpleName))
                return null
            }
        }
        val vv = v ?: return null
        lastReadAt = now
        val st = try {
            vv.read(frame)
        } catch (e: Throwable) {
            failures++
            if (failures >= 3) {
                enabled = false
                AdviceLog.error("خوانش محلی کلش رویال خطا داد (" + (e.message ?: e.javaClass.simpleName) + "); هوش مصنوعی ابری جایگزین شد")
            }
            return null
        }
        failures = 0
        lastInBattle = st.inBattle
        if (!st.inBattle) {
            if (wasInBattle) {
                vv.reset()
                wasInBattle = false
            }
            return null
        }
        wasInBattle = true

        val handText = (0..3).joinToString(" ") { i ->
            val c = st.hand[i]
            if (c == null) "?" else c.name + "(" + c.cost + ")" + (if (st.ready[i]) "✓" else "")
        }
        val opp = if (st.opponentCards.isEmpty()) "" else " | حریف: " + st.opponentCards.joinToString(",")
        val head = "کلش رویال محلی | الکسیر " + st.elixir + " | دشمن " + st.enemies.size + " | " + handText + opp

        // After a play, wait until the screen shows it (hand changed or elixir dropped) or a short time passes.
        val sig = st.handArt.joinToString(",")
        if (now < noPlayUntil && sig == lastHandSig && st.elixir >= lastElixir) {
            AdviceLog.info("$head | منتظر اثر حرکت")
            return GameAction.Wait
        }
        val play = policy!!.choose(st)
        if (play == null) {
            AdviceLog.info("$head | صبر")
            return GameAction.Wait
        }
        val w = frame.width
        val h = frame.height
        val card = CrGeo.handCenter(play.handIndex, w, h)
        val tile = CrGeo.tileCenter(play.tx, play.ty, w, h)
        lastHandSig = sig
        lastElixir = st.elixir
        queuedTap = GameAction.Tap(tile[0], tile[1])
        queuedAt = now + 120L
        noPlayUntil = now + 1400L
        AdviceLog.info("$head | " + play.note)
        return GameAction.Tap(card[0], card[1])
    }
}
