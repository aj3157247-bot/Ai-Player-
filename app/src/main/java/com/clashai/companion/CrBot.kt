package com.aiplayer.companion

import android.content.Context
import android.graphics.Bitmap

object CrBot {
    @Volatile var enabled = true
    private var vision: CrVision? = null
    private var policy: CrPolicy? = null
    private var brain: CrBrain? = null
    // The tactical brain's data (unit stats, matchups) is also read by the deck plan; loaded once.
    private var deckBrain: CrBrain? = null
    private var deckBrainTried = false
    // Our own cards in the order they were played in this battle (for our own cycle).
    private val ownPlays = ArrayList<String>()
    private var failures = 0
    /** After repeated read errors the bot pauses a few seconds and tries again (it used to switch itself off until a restart). */
    private var pausedUntil = 0L
    private var verifyAt = 0L
    private var failStreak = 0
    private var okPlays = 0
    private var failPlays = 0
    private var lastSt: CrState? = null
    private var resultDone = false
    @Volatile private var lastReadMs = 0L
    @Volatile private var lastThinkMs = 0L
    private var lastReadAt = 0L
    private var lastInBattle = false
    /** While a card-play gesture is on its way (about 0.2 s) nothing else is decided. */
    @Volatile private var inFlightUntil = 0L
    private data class PendingLearning(val card: String, val role: String, val ownDeck: List<String>, val opponentDeck: List<String>, val elixir: Int, val threats: Int)
    @Volatile private var pendingLearning: PendingLearning? = null

    /** A play waiting to be judged a few seconds after it was made (see [CrMistakes]). */
    private class Judge(val card: CrCard, val key: String, val t0: Long, val threatBefore: Map<String, Int>, val ourBefore: Float, val theirBefore: Float)
    private val judging = ArrayList<Judge>()
    @Volatile private var lessonCandidate: Judge? = null

    private fun threatMap(st: CrState): Map<String, Int> {
        val m = HashMap<String, Int>()
        for (e in st.enemies) if (e.ty <= 18) m[e.unit.name] = (m[e.unit.name] ?: 0) + 1
        return m
    }

    private fun towerSum(st: CrState, ally: Boolean): Float {
        var s = 0f
        val names = if (ally) listOf("left_ally_princess", "right_ally_princess", "ally_king") else listOf("left_enemy_princess", "right_enemy_princess", "enemy_king")
        for (n in names) s += Math.max(st.towers[n] ?: 0f, 0f)
        return s
    }

    /** Judge the plays made 7.5 seconds ago: a play that did nothing becomes a lesson. */
    private fun judgeOutcomes(st: CrState, now: Long) {
        val due = ArrayList<Judge>()
        synchronized(judging) {
            val it = judging.iterator()
            while (it.hasNext()) {
                val j = it.next()
                if (now - j.t0 >= 7500L) {
                    due.add(j)
                    it.remove()
                }
            }
        }
        for (j in due) {
            val nowThreat = threatMap(st)
            var killed = 0
            for ((n, c) in j.threatBefore) killed += Math.max(0, c - (nowThreat[n] ?: 0))
            var alive = 0
            for (a in st.allies) if (a.unit.name in j.card.units) alive++
            val ourLoss = Math.max(0f, j.ourBefore - towerSum(st, true))
            val theirLoss = Math.max(0f, j.theirBefore - towerSum(st, false))
            val defense = j.threatBefore.isNotEmpty()
            val failed = if (defense) (killed == 0 && (ourLoss >= 150f || alive == 0)) else (alive == 0 && theirLoss < 100f)
            CrMistakes.record(j.key, failed)
            if (failed) AdviceLog.info("درس: ${j.card.name} در این وضعیت جواب نداد؛ تکرار نمی‌شود")
        }
    }
    private var noPlayUntil = 0L
    /** When the last card was sent to the screen. */
    private var lastSentAt = 0L
    private var lastHandSig = ""
    private var lastElixir = 0
    private var wasInBattle = false
    private var prevTimeLeft = -1
    private val oppElixir = CrElixirModel()
    // Read the screen again as soon as the last read is done; the read itself takes the time.
    private const val MIN_READ_MS = 90L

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

    /** True while a battle is being played (the background learners then wait, so the bot has the whole CPU). */
    fun inBattleNow(): Boolean = lastInBattle && System.currentTimeMillis() - lastReadAt < 6000L

    fun decide(frame: Bitmap): GameAction? {
        if (CrMode.learning) return null   // learning only watches
        if (!enabled) return null
        val ctx = AiSettings.appContext ?: return null
        CrLearning.init(ctx)
        CrPlayMemory.init(ctx)
        CrMistakes.init(ctx)
        CrMatchMetrics.init(ctx)
        val now = System.currentTimeMillis()
        // The play gesture (card + tile) is released by the Accessibility callback.
        if (now < inFlightUntil) return GameAction.Wait
        if (now < pausedUntil) return GameAction.Wait
        if (now - lastReadAt < CrDeviceGuard.readIntervalMs(ctx, MIN_READ_MS)) return if (lastInBattle) GameAction.Wait else null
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
        val st0 = try { vv.read(frame) } catch (e: Throwable) {
            failures++
            if (failures >= 3) {
                failures = 0
                pausedUntil = now + 4000L
                AdviceLog.error("خوانش تصویر چند بار خطا داد؛ ۴ ثانیه مکث و تلاش دوباره: ${e.message}")
            }
            return null
        }
        failures = 0
        lastReadMs = System.currentTimeMillis() - now
        CrMatchMetrics.recordRead(lastReadMs)
        val st = CrDeckPlan.fillMissingBowler(st0, vv.data)
        lastInBattle = st.inBattle
        if (!st.inBattle) {
            if (wasInBattle) {
                autoResult(lastSt)
                CrRecorder.flush()
                vv.reset(); oppElixir.reset(); CrGyPlan.reset(); FirstLightClient.reset(); ownPlays.clear(); prevTimeLeft = -1; wasInBattle = false
            }
            synchronized(judging) { judging.clear() }
            return null
        }
        if (!wasInBattle) resultDone = false
        wasInBattle = true
        lastSt = st
        // A new battle starts without a non-battle frame in between: the timer jumps up.
        if (prevTimeLeft >= 0 && !st.overtime && st.timeLeft > prevTimeLeft + 20) { oppElixir.reset(); CrGyPlan.reset(); ownPlays.clear() }
        prevTimeLeft = st.timeLeft
        judgeOutcomes(st, now)
        val enemyElixir = oppElixir.update(st, vv.data, now)
        CrRecorder.noteState(st, enemyElixir)
        // Who the opponent is: deck style, favourite lane, cycle (which cards are in their hand) and the card they
        // are most likely to play next. A failure here only costs the prediction, never the play.
        val oppCtx: OppContext? = try {
            CrOppProfile.build(st, vv.data, oppElixir.plays.toList(), enemyElixir, now)
        } catch (e: Throwable) { null }

        val handText = (0..3).joinToString(" ") { i ->
            val c = st.hand[i]
            if (c == null) "?" else c.name + "(" + c.cost + ")" + (if (st.handArt.getOrNull(i)?.endsWith("_ev1") == true) " EVO" else "") + (if (st.ready[i]) "✓" else "")
        }
        val own = if (st.ownDeck.isEmpty()) "" else " | دک خودی: " + st.ownDeck.take(8).joinToString(",")
        CrNightLearner.rememberDeck(ctx, st.ownDeck)
        val opp = if (st.opponentCards.isEmpty()) "" else " | حریف: " + st.opponentCards.joinToString(",")
        val unk = if (vv.unknownNote.isEmpty()) "" else " | ناشناس: " + vv.unknownNote
        val deckMode = CrDeckPlan.matches(st)
        if (deckMode && !deckBrainTried) {
            deckBrainTried = true
            deckBrain = try { CrBrain(ctx) } catch (e: Throwable) {
                AdviceLog.error("بارگذاری داده‌های مغز برای برنامهٔ دک ناموفق بود: ${e.message ?: e.javaClass.simpleName}")
                null
            }
        }
        val head = "کلش رویال محلی | ⏱ ${lastReadMs}+${lastThinkMs}ms | لمس ✓$okPlays ✗$failPlays ${if (AutoTouchService.dragMode) "کشیدن" else "ضربه"} | الکسیر ${st.elixir} | الکسیر حریف≈${"%.1f".format(enemyElixir)} | دشمن ${st.enemies.size} | $handText$own$opp$unk" + (if (deckMode) " | برنامهٔ دک | " + CrDeckPlan.opponentSummary(st, oppElixir.plays.toList()) else if (oppCtx != null && st.opponentCards.isNotEmpty()) " | " + CrOppProfile.describe(oppCtx) else "") + (if (FirstLightClient.enabled(ctx)) " | FL: " + FirstLightClient.status() else "")
        val sig = st.handArt.joinToString(",")
        // Did the last play really go down? If taps keep failing the bot changes its gesture (tap-tap <-> drag).
        if (verifyAt != 0L && now - verifyAt >= 1500L) {
            if (sig == lastHandSig && st.elixir >= lastElixir) {
                failStreak++
                failPlays++
                CrMatchMetrics.recordTouch(false)
                if (failStreak >= 2) {
                    AutoTouchService.dragMode = !AutoTouchService.dragMode
                    failStreak = 0
                    AdviceLog.info("کارت نشست نکرد؛ روش لمس عوض شد: " + (if (AutoTouchService.dragMode) "کشیدن کارت" else "ضربه روی کارت و زمین"))
                }
            } else {
                failStreak = 0
                okPlays++
                CrMatchMetrics.recordTouch(true)
            }
            verifyAt = 0L
        }
        // After a play, wait only until the hand or the elixir shows that the card really went down.
        if (now < noPlayUntil && sig == lastHandSig && st.elixir >= lastElixir) {
            AdviceLog.info("$head | منتظر اثر حرکت")
            return GameAction.Wait
        }
        // Only recognised cards are ever chosen, so unknown slots never cause a guessed play. The bot waits only
        // when fewer than two hand cards are recognised (a screen that is still changing or not read at all).
        if (st.hand.size < 4 || st.hand.count { it != null } < 2) {
            AdviceLog.info("$head | تشخیص کارت نامطمئن؛ حرکت انجام نشد")
            return GameAction.Wait
        }
        // What was learned from watching helps the brain (extra places to try and a bonus for them).
        val learned = if (CrPlayMemory.useLearned) CrPlayMemory.suggest(st) else null
        if (brain == null && CrPlayMemory.useBrain) brain = try { CrBrain(ctx) } catch (e: Throwable) { null }
        val b = if (CrPlayMemory.useBrain) brain else null
        // The specialised deck plan has priority. The general brain (the expensive simulation) is evaluated only when the
        // deck plan has no play, so the same live state still gets a second opinion without paying for both every time.
        val thinkStart = System.currentTimeMillis()
        // Detect the Graveyard/Poison deck before asking any other policy to choose a card.
        // Those two cards are reserved for CrGyPlan; otherwise the deck policy can bypass
        // its safety checks and play Poison even when CrGyPlan explicitly says to wait.
        val gyOn = CrGyPlan.matches(st)
        val deckCandidate = if (deckMode) { try { CrDeckPlan.choose(st, enemyElixir, deckBrain, oppElixir.plays.toList(), ownPlays.toList()) } catch (e: Throwable) {
            AdviceLog.error("تحلیل برنامهٔ دک ناموفق بود: ${e.message ?: e.javaClass.simpleName}")
            null
        } } else null
        val deckPlay = deckCandidate?.takeUnless { candidate ->
            gyOn && st.hand.getOrNull(candidate.handIndex)?.name in CrGyPlan.reserved
        }
        if (deckCandidate != null && deckPlay == null) {
            AdviceLog.info("قاعدهٔ ایمنی دک: ${st.hand.getOrNull(deckCandidate.handIndex)?.name ?: "کارت"} تا تأیید برنامهٔ تخصصی اجرا نمی‌شود")
        }
        // The offline-trained neural policy (trainer folder), when installed and switched on, decides instead of the brain.
        // FirstLight policy served from Colab/PC (optional; falls back silently to the rest when unreachable).
        val flPlay = if (deckPlay == null && FirstLightClient.enabled(ctx)) FirstLightClient.choose(ctx, st)?.takeUnless { c ->
            (gyOn && st.hand.getOrNull(c.handIndex)?.name in CrGyPlan.reserved) || !(st.ready.getOrNull(c.handIndex) ?: false)
        } else null
        // The memory network (41 numbers, knows the opponent's recent plays) goes first; the standard network only when it is off.
        val memOn = CrMemoryNet.isOn(ctx)
        val memCandidate = if (memOn && deckPlay == null && flPlay == null) try {
            val mb = brain ?: CrBrain(ctx).also { brain = it }
            CrMemoryNet.choose(st, enemyElixir, mb, oppElixir.plays.toList(), now)
        } catch (e: Throwable) {
            AdviceLog.error("مدل حافظه‌دار ناموفق بود: ${e.message ?: e.javaClass.simpleName}")
            null
        } else null
        val memPlay = memCandidate?.takeUnless { candidate ->
            gyOn && st.hand.getOrNull(candidate.handIndex)?.name in CrGyPlan.reserved
        }
        val neuralOn = CrNeural.isOn(ctx) && !memOn
        val neuralCandidate = if (neuralOn && deckPlay == null && flPlay == null) try {
            val nb = brain ?: CrBrain(ctx).also { brain = it }
            CrNeural.choose(st, enemyElixir, nb)
        } catch (e: Throwable) {
            AdviceLog.error("شبکهٔ آموزش‌دیده ناموفق بود: ${e.message ?: e.javaClass.simpleName}")
            null
        } else null
        val neuralPlay = neuralCandidate?.takeUnless { candidate ->
            gyOn && st.hand.getOrNull(candidate.handIndex)?.name in CrGyPlan.reserved
        }
        // The Graveyard / Poison rules decide those two cards; the general brain must not also play them.
        val gyPlay = if (gyOn) try { CrGyPlan.choose(st, enemyElixir) } catch (e: Throwable) { null } else null
        val readySaved = st.ready.copyOf()
        if (gyOn) for (i in 0..3) if (st.hand[i]?.name in CrGyPlan.reserved) st.ready[i] = false
        // If the neural policy is enabled but cannot produce a safe action, do not deadlock
        // the whole decision pipeline: allow the tactical brain and safe policy to act as fallbacks.
        // Defence guard: a network trained in a rough simulator is weak at defending (it once put Musketeer and Wizard in the far
        // lane while a P.E.K.K.A walked up the other one). While an enemy is on our side of the river the tactical brain decides
        // and the network keeps quiet; the network is still used for openings, counter-pushes and spending spare elixir.
        val defendNow = st.enemies.any { it.ty <= 16 }
        val netPlay = memPlay ?: neuralPlay
        val netYields = netPlay != null && defendNow && b != null
        val brainPlay = if (deckPlay != null || (netPlay != null && !netYields) || gyPlay != null || flPlay != null) null else try { b?.choose(st, learned, enemyElixir, oppCtx) } catch (e: Throwable) {
            AdviceLog.error("تحلیل مغز عمومی ناموفق بود: ${e.message ?: e.javaClass.simpleName}")
            null
        }
        readySaved.copyInto(st.ready)
        // When the network yields it still plays if the bar is full and the brain has nothing to do (no wasted elixir).
        val netUse = if (netYields) { if (brainPlay == null && st.elixir >= 9.5f) netPlay else null } else netPlay
        lastThinkMs = System.currentTimeMillis() - thinkStart
        CrMatchMetrics.recordThink(lastThinkMs)
        CrMatchMetrics.setMode(if (gyPlay != null) "gy" else if (flPlay != null) "firstlight" else if (netUse != null) "neural" else if (deckPlay != null) "deck" else "brain")
        // The learned play alone (without the brain's agreement) is used only when it is a good moment to act.
        val threatNow = st.enemies.any { it.ty <= 16 }
        val learnedOk = learned != null && (threatNow || st.elixir >= 8 || enemyElixir <= 3.5f)
        // With a brain and a real threat on our side the old scripted policy must not spend the elixir the defence needs.
        val policyAllowed = !(b != null && threatNow && st.elixir < 9)
        // Priority: specialised deck plan -> general tactical simulation -> validated learned placement -> safe policy.
        // This keeps the deck-specific behaviour while preventing it from suppressing every other decision source.
        // Arbitration is null-safe: an enabled model that abstains is not the same as a chosen action.
        // Specialised Graveyard/Poison rules remain authoritative for their reserved cards.
        val play = gyPlay ?: flPlay ?: netUse ?: deckPlay ?: brainPlay ?: (if (learnedOk) learned else null) ?:
            (if (policyAllowed) policy?.choose(st, enemyElixir, b == null, oppCtx) else null)
        if (play == null) {
            AdviceLog.info("$head | صبر" + (if (memOn) " | " + CrMemoryNet.lastNote else if (neuralOn) " | " + CrNeural.lastNote else "") + (if (deckMode && CrDeckPlan.lastWhy.isNotEmpty()) " | " + CrDeckPlan.lastWhy else ""))
            return GameAction.Wait
        }
        if (play.handIndex !in 0..3 || play.tx !in 0..17 || play.ty !in 0..31) {
            AdviceLog.error("حرکت نامعتبر تشخیص داده شد؛ لمس لغو شد")
            return GameAction.Wait
        }
        val chosenCard = st.hand[play.handIndex]
        if (chosenCard == null || !st.ready[play.handIndex] || chosenCard.cost > st.elixir) {
            AdviceLog.info("$head | کارت انتخابی هنوز آماده نیست")
            return GameAction.Wait
        }
        // Lessons: never answer flying units with a card that cannot hit the air, and never repeat a play that failed
        // before in the same situation.
        val lessonKey = CrMistakes.keyFor(chosenCard.name, st, play.ty)
        if (!chosenCard.anywhere && CrMistakes.airOnlyThreat(st) && !CrMistakes.canHitAir(vv.data, chosenCard)) {
            AdviceLog.info("$head | ${chosenCard.name} به هوایی‌ها نمی‌زند؛ حرکت رد شد")
            return GameAction.Wait
        }
        if (CrMistakes.penalty(lessonKey) >= 6f) {
            AdviceLog.info("$head | ${chosenCard.name} در این وضعیت قبلاً شکست خورده؛ حرکت رد شد")
            return GameAction.Wait
        }
        // The screen is read about a second late: without a pause the bot throws several cards at one threat
        // and is left with no elixir.
        // While defending, once the previous card has visibly left the hand the next one may follow after about a second
        // (a fixed 2.2 s let a fast push reach the tower before the second defender was down).
        val minGap = if (threatNow && sig != lastHandSig) 1100L else 2200L
        if (now - lastSentAt < minGap) {
            AdviceLog.info("$head | مکث کوتاه بعد از کارت قبلی")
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
        val role = if (play.note.contains("دفاع")) "defense" else if (play.note.contains("حمله") || play.note.contains("پشتیبان")) "attack" else "cycle"
        lessonCandidate = if (chosenCard.anywhere) null else Judge(chosenCard, lessonKey, now, threatMap(st), towerSum(st, true), towerSum(st, false))
        pendingLearning = PendingLearning(chosenCard.name, role, st.ownDeck.toList(), st.opponentCards.toList(), st.elixir, st.enemies.size)
        noPlayUntil = now + 900L
        lastSentAt = now
        verifyAt = now
        inFlightUntil = now + 600L
        vv.holdBlockedUntil = now + 1800L
        AdviceLog.info("$head | انتخاب ${chosenCard.name} | ${play.note} | ${b?.lastExplain ?: ""} | ارسال یک‌جای لمس کارت و زمین")
        vv.notePlay(chosenCard, play.tx, play.ty)
        val decidedBy = when {
            play === gyPlay -> "gy"
            play === flPlay -> "firstlight"
            play === netUse -> if (memOn) "memory" else "neural"
            play === deckPlay -> "deck"
            play === brainPlay -> if (netYields) "brain_guard" else "brain"
            play === learned -> "learned"
            else -> "policy"
        }
        CrRecorder.noteDecision(decidedBy, chosenCard.name, play.tx, play.ty, st.elixir, defendNow, play.note)
        return GameAction.Play(card[0], card[1], tile[0], tile[1], "${chosenCard.name} ← ${play.note}")
    }


    /**
     * The result of a battle, worked out from the last frame (crowns, then tower hit points), goes to the win/loss
     * memory by itself. Only when the battle really ended (little time left, overtime, or a three-crown win).
     */
    private fun autoResult(last: CrState?) {
        if (last == null || resultDone) return
        resultDone = true
        fun crowns(prefix: String): Int {
            var c = 0
            for (side in listOf("left_", "right_")) if (last.towers[side + prefix + "_princess"] == 0f) c++
            if (last.towers[prefix + "_king"] == 0f) c += 3
            return c
        }
        val mine = crowns("enemy")      // enemy towers that fell are our crowns
        val theirs = crowns("ally")
        val ended = last.timeLeft in 0..15 || last.overtime || mine >= 3 || theirs >= 3
        if (!ended) return
        val won: Boolean
        if (mine != theirs) {
            won = mine > theirs
        } else {
            fun sum(prefix: String): Float {
                var s = 0f
                for (n in listOf("left_" + prefix + "_princess", "right_" + prefix + "_princess", prefix + "_king")) {
                    val v = last.towers[n] ?: -1f
                    s += if (v < 0f) 3052f else v
                }
                return s
            }
            val a = sum("ally")
            val e = sum("enemy")
            if (Math.abs(a - e) < 50f) { CrRecorder.noteResult(null); CrMatchMetrics.recordResult(null); AdviceLog.info("آمار: " + CrMatchMetrics.summary()); return }
            won = a > e
        }
        try { CrLearning.finishMatch(won) } catch (_: Throwable) { }
        CrRecorder.noteResult(won)
        CrMatchMetrics.recordResult(won)
        AdviceLog.info("آمار: " + CrMatchMetrics.summary())
    }

    /** Reset all per-session/per-battle memory so a newly selected deck is never constrained by the previous one. */
    @Synchronized
    fun resetSession() {
        vision?.reset()
        FirstLightClient.reset()
        oppElixir.reset()
        ownPlays.clear()
        prevTimeLeft = -1
        inFlightUntil = 0L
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
        inFlightUntil = 0L
        noPlayUntil = System.currentTimeMillis() + 900L
    }

    /** Kept for compatibility with the old two-gesture flow; the card and the tile are now one gesture. */
    @Synchronized
    fun onCardSelectionCompleted(success: Boolean): GameAction? {
        if (!success) {
            pendingLearning = null
            inFlightUntil = 0L
            noPlayUntil = System.currentTimeMillis() + 300L
        }
        return null
    }

    /** Count a move only after Android confirms the whole play gesture (card tap + tile tap). */
    @Synchronized
    fun onPlacementCompleted(success: Boolean) {
        val pending = pendingLearning
        pendingLearning = null
        inFlightUntil = 0L
        val lesson = lessonCandidate
        lessonCandidate = null
        if (success && lesson != null) synchronized(judging) { judging.add(Judge(lesson.card, lesson.key, System.currentTimeMillis(), lesson.threatBefore, lesson.ourBefore, lesson.theirBefore)) }
        if (success && pending != null) {
            ownPlays.add(pending.card)
            CrLearning.recordMove(pending.card, pending.role, pending.ownDeck, pending.opponentDeck, pending.elixir, pending.threats)
        } else if (!success) {
            // A failed gesture is retried quickly instead of freezing the bot for a second and a half.
            noPlayUntil = System.currentTimeMillis() + 250L
            AdviceLog.error("قرار دادن کارت تأیید نشد؛ دوباره تلاش می‌شود")
        }
    }
}
