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
 * itself in the simulator and keeps the changes that win.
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
    var tankExtra: Float = 1f
) {
    fun toArray(): FloatArray = floatArrayOf(
        reserveSingle, reserveDouble, reservePunish, needSingle, needPunish,
        needThreat, counterWeight, counterGain, holdWeight, tankExtra
    )

    /** A copy with some numbers moved a little (a random step of [sigma] of each number's range). */
    fun mutate(rng: java.util.Random, sigma: Float): BrainTune {
        val a = toArray()
        var changed = false
        for (i in a.indices) {
            if (rng.nextFloat() < 0.4f) {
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

    companion object {
        private const val FILE = "brain_tune.json"
        private val KEYS = arrayOf(
            "reserveSingle", "reserveDouble", "reservePunish", "needSingle", "needPunish",
            "needThreat", "counterWeight", "counterGain", "holdWeight", "tankExtra"
        )
        private val LO = floatArrayOf(2f, 1f, 2f, 0f, 0f, 0f, 0f, 0f, 0f, 0f)
        private val HI = floatArrayOf(9f, 8f, 9f, 2.5f, 2.5f, 1.5f, 3f, 4f, 3f, 3f)

        fun fromArray(a: FloatArray): BrainTune =
            BrainTune(a[0], a[1], a[2], a[3], a[4], a[5], a[6], a[7], a[8], a[9])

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
                tmp.renameTo(File(dir, FILE))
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
    private const val PAIRS = 6
    private val running = AtomicBoolean(false)

    private fun prefs(ctx: Context): SharedPreferences = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun enabled(ctx: Context): Boolean = prefs(ctx).getBoolean("enabled", false)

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
        } else {
            wm.cancelUniqueWork(WORK_NIGHT)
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
        pairs: Int, end: Long, stopped: () -> Boolean, ev: Eval, p: SharedPreferences
    ) {
        for (k in 0 until pairs) {
            if (stopped() || System.currentTimeMillis() > end) {
                ev.aborted = true
                return
            }
            val dA = champ.randomDeck(pool, rng)
            val dB = champ.randomDeck(pool, rng)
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
            var best = BrainTune.load(app)
            val pool = champ.selfPlayPool(data)
            if (pool.size < 14) return
            val rng = java.util.Random(System.nanoTime())
            val end = System.currentTimeMillis() + budgetMs
            p.edit().putInt("sessions", p.getInt("sessions", 0) + 1).apply()
            while (!stopped() && System.currentTimeMillis() < end - 15_000L) {
                val cand = best.mutate(rng, if (rng.nextBoolean()) 0.12f else 0.05f)
                champ.tune = best
                chall.tune = cand
                val ev = Eval()
                evalPairs(chall, champ, data, pool, rng, PAIRS, end, stopped, ev, p)
                // Promising: confirm it with another round before believing it.
                if (!ev.aborted && ev.n >= PAIRS * 2 && ev.sum / ev.n >= 0.12f) {
                    evalPairs(chall, champ, data, pool, rng, PAIRS, end, stopped, ev, p)
                }
                if (ev.aborted) break
                val mean = if (ev.n > 0) ev.sum / ev.n else 0f
                p.edit().putInt("candidates", p.getInt("candidates", 0) + 1).apply()
                if (ev.n >= PAIRS * 4 && mean >= 0.08f) {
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
        CrNightLearner.runSession(applicationContext, budget) { isStopped }
        return Result.success()
    }
}
