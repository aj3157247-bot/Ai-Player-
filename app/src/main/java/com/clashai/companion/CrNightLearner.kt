package com.aiplayer.companion

import android.content.Context
import android.content.SharedPreferences
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The numbers that steer the tactical brain. The night learning plays the brain against a slightly changed copy of
 * itself in the simulator and keeps the changes that win. Every number is used by the live bot at once.
 */
class BrainTune(
    var reserveSingle: Float = 6f,
    var reserveDouble: Float = 4f,
    var reservePunish: Float = 5f,
    var needSingle: Float = 0.9f,
    var needPunish: Float = 0.6f,
    var needThreat: Float = 0.2f,
    var counterWeight: Float = 0.9f,
    var counterGain: Float = 1.8f,
    var holdWeight: Float = 1f,
    var tankExtra: Float = 1f,
    /** The opponent counts as empty (punish him) at or below this much elixir. */
    var punishAt: Float = 3.5f,
    /** Bonus for a troop put behind our towers. */
    var backBonus: Float = 0f,
    /** Bonus for a troop put at the bridge. */
    var bridgeBonus: Float = 0f,
    /** Bonus for a troop put right behind our own advancing units. */
    var supportBonus: Float = 0f,
    /** Willingness to cast a spell (plus: sooner). */
    var spellBias: Float = 0f,
    /** Willingness to answer an attack (plus: answers sooner and with more). */
    var defenseBonus: Float = 0f,
    /** Extra boldness in double elixir. */
    var dblAggro: Float = 0f,
    /** How much to calm down for each tower we are ahead by. */
    var leadCaution: Float = 0f,
    /** How much to press for each tower we are behind by. */
    var catchUp: Float = 0f
) {
    fun toArray(): FloatArray = floatArrayOf(
        reserveSingle, reserveDouble, reservePunish, needSingle, needPunish, needThreat, counterWeight, counterGain,
        holdWeight, tankExtra, punishAt, backBonus, bridgeBonus, supportBonus, spellBias, defenseBonus, dblAggro,
        leadCaution, catchUp
    )

    /** A copy with some numbers moved a little (a random step of [sigma] of each number's range). */
    fun mutate(rng: java.util.Random, sigma: Float): BrainTune {
        val a = toArray()
        var changed = false
        for (i in a.indices) {
            if (rng.nextFloat() < 0.3f) {
                a[i] = (a[i] + rng.nextGaussian().toFloat() * sigma * (HI[i] - LO[i])).coerceIn(LO[i], HI[i])
                changed = true
            }
        }
        if (!changed) {
            val i = rng.nextInt(a.size)
            a[i] = (a[i] + rng.nextGaussian().toFloat() * sigma * (HI[i] - LO[i])).coerceIn(LO[i], HI[i])
        }
        return fromArray(a)
    }

    /** What the night learning changed, in words (up to five numbers, the biggest changes first). */
    fun describeChanges(): String {
        val a = toArray()
        val d = BrainTune().toArray()
        val rows = ArrayList<Pair<Float, String>>()
        for (i in a.indices) {
            val change = Math.abs(a[i] - d[i]) / (HI[i] - LO[i])
            if (change >= 0.02f) rows.add(Pair(change, LABELS[i] + " " + "%.1f".format(a[i]) + " (قبلاً " + "%.1f".format(d[i]) + ")"))
        }
        rows.sortByDescending { it.first }
        return rows.take(5).joinToString(" | ") { it.second }
    }

    companion object {
        private const val FILE = "brain_tune.json"
        private val KEYS = arrayOf(
            "reserveSingle", "reserveDouble", "reservePunish", "needSingle", "needPunish", "needThreat", "counterWeight",
            "counterGain", "holdWeight", "tankExtra", "punishAt", "backBonus", "bridgeBonus", "supportBonus", "spellBias",
            "defenseBonus", "dblAggro", "leadCaution", "catchUp"
        )
        private val LABELS = arrayOf(
            "اکسیر نگه‌داشته (عادی)", "اکسیر نگه‌داشته (دوبرابر)", "اکسیر نگه‌داشته (حریف خالی)", "سخت‌گیری حمله", "سخت‌گیری حمله (حریف خالی)",
            "سخت‌گیری دفاع", "وزن ترس از جواب حریف", "ارزش برتری در مقابله", "وزن نگه‌داشتن کارت ضدهوا", "اکسیر اضافهٔ تانک",
            "حد خالی‌بودن حریف", "جای پشت تاور", "جای پل", "جای پشت واحدهای خودی", "تمایل به طلسم", "تمایل به دفاع",
            "جسارت در اکسیر دوبرابر", "احتیاط هنگام برتری", "فشار هنگام عقب‌بودن"
        )
        private val LO = floatArrayOf(2f, 1f, 2f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 2f, -2f, -2f, -1.5f, -1.5f, -1.5f, -1f, 0f, 0f)
        private val HI = floatArrayOf(9f, 8f, 9f, 2.5f, 2.5f, 1.5f, 3f, 4f, 3f, 3f, 6f, 2f, 2f, 2.5f, 1.5f, 2.5f, 2f, 2f, 2f)

        fun fromArray(a: FloatArray): BrainTune = BrainTune(
            a[0], a[1], a[2], a[3], a[4], a[5], a[6], a[7], a[8], a[9], a[10], a[11], a[12], a[13], a[14], a[15], a[16], a[17], a[18]
        )

        /** When the saved numbers last changed (0: none saved); the live bot reloads them when this moves. */
        fun stamp(ctx: Context): Long = try {
            File(ctx.applicationContext.filesDir, FILE).lastModified()
        } catch (_: Throwable) {
            0L
        }

        fun load(ctx: Context): BrainTune {
            try {
                val f = File(ctx.applicationContext.filesDir, FILE)
                if (f.exists()) {
                    val o = JSONObject(f.readText())
                    val d = BrainTune().toArray()
                    for (i in KEYS.indices) if (o.has(KEYS[i])) d[i] = o.getDouble(KEYS[i]).toFloat().coerceIn(LO[i], HI[i])
                    return fromArray(d)
                }
            } catch (_: Throwable) {
            }
            return BrainTune()
        }

        fun save(ctx: Context, t: BrainTune) {
            try {
                val o = JSONObject()
                val a = t.toArray()
                for (i in KEYS.indices) o.put(KEYS[i], a[i].toDouble())
                val dir = ctx.applicationContext.filesDir
                val tmp = File(dir, "$FILE.tmp")
                tmp.writeText(o.toString())
                val dst = File(dir, FILE)
                if (dst.exists()) dst.delete()
                tmp.renameTo(dst)
            } catch (_: Throwable) {
            }
        }

        fun delete(ctx: Context) {
            try {
                File(ctx.applicationContext.filesDir, FILE).delete()
            } catch (_: Throwable) {
            }
        }
    }
}

/**
 * Night learning: while the phone charges (even with no internet and with the game closed) the brain plays whole
 * matches against a changed copy of itself in the simulator, with random decks, and keeps the changes that win.
 */
object CrNightLearner {
    private const val PREFS = "cr_night_learning"
    private const val WORK_NIGHT = "cr_night_learning_periodic"
    private const val WORK_NOW = "cr_night_learning_now"
    private const val WORK_IDLE = "cr_night_learning_idle"
    private const val PAIRS = 6
    private val running = AtomicBoolean(false)

    private fun prefs(ctx: Context): SharedPreferences = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun enabled(ctx: Context): Boolean = prefs(ctx).getBoolean("enabled", false)

    @Volatile private var lastDeckKey = ""

    /** The eight cards of the deck the bot plays with (read from real battles); the night learning practises with it. */
    fun rememberDeck(ctx: Context, deck: List<String>) {
        // The cards read in a battle can be partial (a hero card may not be recognised): five or more are enough.
        if (deck.size < 5) return
        val key = deck.take(8).joinToString(",")
        if (key == lastDeckKey) return
        lastDeckKey = key
        prefs(ctx).edit().putString("userDeck", key).apply()
    }

    /**
     * The main deck of the simulator: Graveyard + Poison (Furnace, Ice Wizard, Knight, Poison, Barbarian Barrel, Skeletons,
     * Goblin Hut, Graveyard). It stays the main deck whatever deck was seen in the last battle; a different one can be set with
     * the preference "mainDeck" (card names separated by commas).
     */
    private val MAIN_DECK = listOf("furnace", "ice_wizard", "knight", "poison", "barbarian_barrel", "skeletons", "goblin_hut", "graveyard")

    /** Popular ladder decks for the other side, so the main deck is not only trained against random piles of cards. */
    private val META_DECKS = listOf(
        listOf("hog_rider", "musketeer", "ice_golem", "ice_spirit", "skeletons", "cannon", "fireball", "the_log"),
        listOf("golem", "night_witch", "baby_dragon", "lumberjack", "zap", "lightning", "mega_minion", "barbarian_barrel"),
        listOf("lava_hound", "balloon", "mega_minion", "minions", "tombstone", "zap", "arrows", "guards"),
        listOf("pekka", "battle_ram", "bandit", "royal_ghost", "electro_wizard", "zap", "poison", "magic_archer"),
        listOf("royal_giant", "fisherman", "hunter", "lightning", "furnace", "the_log", "royal_delivery", "skeletons"),
        listOf("x_bow", "tesla", "archers", "ice_golem", "skeletons", "knight", "fireball", "the_log"),
        listOf("mega_knight", "bandit", "wall_breakers", "ice_spirit", "zap", "inferno_dragon", "goblin_gang", "minions"),
        listOf("miner", "poison", "valkyrie", "knight", "bats", "skeletons", "goblin_gang", "the_log"),
        listOf("goblin_barrel", "princess", "goblin_gang", "knight", "inferno_tower", "rocket", "the_log", "ice_spirit"),
        listOf("ram_rider", "royal_ghost", "flying_machine", "zappies", "bomb_tower", "fireball", "arrows", "dart_goblin"),
        listOf("giant", "dark_prince", "prince", "valkyrie", "musketeer", "zap", "fireball", "wizard"),
        listOf("electro_giant", "zap", "lightning", "electro_wizard", "mother_witch", "night_witch", "guards", "cannon"),
        listOf("graveyard", "poison", "knight", "ice_wizard", "barbarian_barrel", "skeletons", "tombstone", "bats")
    )

    private fun userDeck(ctx: Context, pool: List<String>): List<String>? {
        val raw = prefs(ctx).getString("mainDeck", "") ?: ""
        val names = if (raw.isEmpty()) MAIN_DECK else raw.split(",").filter { it.isNotEmpty() }
        val known = names.filter { it in pool }
        return if (known.size < 5) null else known.take(8)
    }

    fun setEnabled(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean("enabled", on).apply()
        val wm = WorkManager.getInstance(ctx.applicationContext)
        if (on) {
            val c = Constraints.Builder().setRequiresCharging(true).setRequiresBatteryNotLow(true).build()
            val data = Data.Builder().putLong("budget", 9L * 60_000L).build()
            val req = PeriodicWorkRequest.Builder(CrNightWorker::class.java, 15L, TimeUnit.MINUTES)
                .setConstraints(c)
                .setInputData(data)
                .build()
            wm.enqueueUniquePeriodicWork(WORK_NIGHT, ExistingPeriodicWorkPolicy.UPDATE, req)
            // Round the clock: also when the phone is NOT charging, as long as it is idle (screen off, not in use) and the
            // battery is not low. A running battle always pauses the learner (see CrNightWorker).
            val ci = Constraints.Builder().setRequiresDeviceIdle(true).setRequiresBatteryNotLow(true).build()
            val reqIdle = PeriodicWorkRequest.Builder(CrNightWorker::class.java, 15L, TimeUnit.MINUTES)
                .setConstraints(ci)
                .setInputData(data)
                .build()
            wm.enqueueUniquePeriodicWork(WORK_IDLE, ExistingPeriodicWorkPolicy.UPDATE, reqIdle)
        } else {
            wm.cancelUniqueWork(WORK_NIGHT)
            wm.cancelUniqueWork(WORK_IDLE)
        }
    }

    /** A test run now (8 minutes), without waiting for the charger. */
    fun runNow(ctx: Context) {
        val data = Data.Builder().putLong("budget", 8L * 60_000L).build()
        val req = OneTimeWorkRequest.Builder(CrNightWorker::class.java).setInputData(data).build()
        WorkManager.getInstance(ctx.applicationContext).enqueueUniqueWork(WORK_NOW, ExistingWorkPolicy.KEEP, req)
    }

    /** Back to the original numbers. */
    fun resetTune(ctx: Context) {
        BrainTune.delete(ctx)
        prefs(ctx).edit().putInt("accepted", 0).putInt("candidates", 0).putInt("matches", 0).apply()
    }

    fun summary(ctx: Context): String {
        val p = prefs(ctx)
        val sb = StringBuilder()
        sb.append("بازی‌های شبیه‌سازی‌شده: ").append(p.getInt("matches", 0))
        sb.append(" | نامزدهای آزمایش‌شده: ").append(p.getInt("candidates", 0))
        sb.append(" | تغییرهای پذیرفته‌شده: ").append(p.getInt("accepted", 0))
        sb.append(" | جلسه‌ها: ").append(p.getInt("sessions", 0))
        if (running.get()) sb.append("\n● در حال یادگیری...")
        else if (p.getInt("accepted", 0) > 0) sb.append("\nآخرین بهبود: میانگین ").append("%.2f".format(p.getFloat("lastMean", 0f)))
        val learned = BrainTune.load(ctx).describeChanges()
        if (learned.isNotEmpty()) sb.append("\nیادگرفته و در بازی واقعی به کار می‌رود: ").append(learned)
        return sb.toString()
    }

    private class Eval {
        var sum = 0f
        var n = 0
        var aborted = false
    }

    /** Plays [pairs] pairs of matches: the changed brain and the champion swap decks and sides. */
    private fun evalPairs(
        chall: CrBrain, champ: CrBrain, data: CrData, pool: List<String>, rng: java.util.Random,
        pairs: Int, end: Long, stopped: () -> Boolean, ev: Eval, p: SharedPreferences, mine: List<String>?
    ) {
        for (k in 0 until pairs) {
            if (stopped() || System.currentTimeMillis() > end) {
                ev.aborted = true
                return
            }
            // In 90% of the pairs one side plays the main deck (Graveyard + Poison), so what is learned fits the deck that is
            // really used; the other side plays a real ladder deck (70%) or a random one.
            val random = champ.randomDeck(pool, rng)
            val dA = if (mine != null && rng.nextFloat() < 0.9f) {
                // The known cards of the user's deck, the free places filled with random cards.
                val d = ArrayList<String>(mine)
                for (c in random) if (d.size < 8 && c !in d) d.add(c)
                d
            } else random
            var dB: List<String> = champ.randomDeck(pool, rng)
            if (rng.nextFloat() < 0.7f) {
                val meta = META_DECKS[rng.nextInt(META_DECKS.size)]
                if (meta.all { it in pool }) dB = meta
            }
            val r1 = chall.playSelfMatch(champ, data, dA, dB, rng.nextLong(), end)
            if (r1 == null) {
                ev.aborted = true
                return
            }
            val r2 = champ.playSelfMatch(chall, data, dA, dB, rng.nextLong(), end)
            if (r2 == null) {
                ev.aborted = true
                return
            }
            ev.sum += r1.score - r2.score
            ev.n += 2
            p.edit().putInt("matches", p.getInt("matches", 0) + 2).apply()
            // Clearly worse: stop spending time on it.
            if (ev.n >= 6 && ev.sum / ev.n < -0.3f) return
        }
    }

    fun runSession(ctx: Context, budgetMs: Long, stopped: () -> Boolean) {
        if (!running.compareAndSet(false, true)) return
        try {
            val app = ctx.applicationContext
            val p = prefs(app)
            val data = CrData(app)
            val champ = CrBrain(app)
            val chall = CrBrain(app)
            // These two play in the simulator with the numbers we give them; they must not reload the saved ones.
            champ.autoReloadTune = false
            chall.autoReloadTune = false
            // Fast matches: a few seconds each instead of about fifteen, so each candidate gets enough games to be judged.
            champ.fastMode = true
            chall.fastMode = true
            var best = BrainTune.load(app)
            val pool = champ.selfPlayPool(data)
            if (pool.size < 14) return
            val mine = userDeck(app, pool)
            val rng = java.util.Random(System.nanoTime())
            val end = System.currentTimeMillis() + budgetMs
            p.edit().putInt("sessions", p.getInt("sessions", 0) + 1).apply()

            // Ask the configured cloud model for a bounded candidate, then validate it against
            // the current champion in paired self-play. Cloud output is never applied directly.
            if (!stopped() && System.currentTimeMillis() < end - 90_000L &&
                CrKnowledge.key(app).isNotBlank()) {
                val report = summary(app)
                val cloudCandidate = CrPolicyTeacher.propose(app, best, report)
                if (cloudCandidate != null && !stopped()) {
                    chall.tune = cloudCandidate
                    champ.tune = best
                    val cloudEval = Eval()
                    evalPairs(chall, champ, data, pool, rng, PAIRS, end, stopped, cloudEval, p, mine)
                    if (!cloudEval.aborted && cloudEval.n >= PAIRS * 2 &&
                        cloudEval.sum / cloudEval.n >= 0.12f &&
                        System.currentTimeMillis() < end - 45_000L) {
                        evalPairs(chall, champ, data, pool, rng, PAIRS, end, stopped, cloudEval, p, mine)
                    }
                    val cloudMean = if (cloudEval.n > 0) cloudEval.sum / cloudEval.n else 0f
                    p.edit().putInt("candidates", p.getInt("candidates", 0) + 1).apply()
                    if (!cloudEval.aborted && cloudEval.n >= PAIRS * 4 && cloudMean >= 0.08f) {
                        best = cloudCandidate
                        BrainTune.save(app, best)
                        p.edit().putInt("accepted", p.getInt("accepted", 0) + 1)
                            .putFloat("lastMean", cloudMean).apply()
                        AdviceLog.info("آموزش سیاست ابری: نامزد OpenRouter پس از خودبازی تأیید شد؛ میانگین ${"%.2f".format(cloudMean)}")
                    } else {
                        AdviceLog.info("نامزد OpenRouter در آزمون خودبازی برتری کافی نداشت و رد شد")
                    }
                }
            }

            while (!stopped() && System.currentTimeMillis() < end - 15_000L) {
                val cand = best.mutate(rng, if (rng.nextBoolean()) 0.18f else 0.07f)
                champ.tune = best
                chall.tune = cand
                val ev = Eval()
                // Sequential test: up to four rounds of games (48 matches). A candidate that is not ahead after two rounds
                // is dropped; one that is still ahead after four is believed. (Before, 24 matches and a high first bar
                // made nearly every candidate fail: 93 candidates, none accepted.)
                for (round in 1..4) {
                    evalPairs(chall, champ, data, pool, rng, PAIRS, end, stopped, ev, p, mine)
                    if (ev.aborted) break
                    val mr = if (ev.n > 0) ev.sum / ev.n else 0f
                    if (round >= 2 && mr < 0.04f) break
                    if (round == 1 && mr < -0.05f) break
                }
                if (ev.aborted) break
                val mean = if (ev.n > 0) ev.sum / ev.n else 0f
                p.edit().putInt("candidates", p.getInt("candidates", 0) + 1).apply()
                if (ev.n >= PAIRS * 8 && mean >= 0.08f) {
                    best = cand
                    BrainTune.save(app, best)
                    p.edit().putInt("accepted", p.getInt("accepted", 0) + 1).putFloat("lastMean", mean).apply()
                    AdviceLog.info("یادگیری شبانه: یک بهبود پذیرفته شد (میانگین ${"%.2f".format(mean)})")
                }
            }
        } catch (e: Throwable) {
            AdviceLog.error("یادگیری شبانه متوقف شد: " + (e.message ?: e.javaClass.simpleName))
        } finally {
            running.set(false)
        }
    }
}

class CrNightWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result {
        val budget = inputData.getLong("budget", 9L * 60_000L)
        // Never compete with a live battle: the bot needs the whole CPU of this phone.
        CrNightLearner.runSession(applicationContext, budget) { isStopped || CrBot.inBattleNow() }
        return Result.success()
    }
}
