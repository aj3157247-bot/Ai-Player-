package com.aiplayer.companion

import android.content.Context
import java.io.File
import org.json.JSONObject

/**
 * Real-match statistics, kept per app version and decision mode (gy / deck / neural / brain) so a new
 * version can be compared with the old one on real battles. Only real results are counted; nothing here
 * comes from the offline simulator.
 */
object CrMatchMetrics {
    private class Bucket {
        var wins = 0; var losses = 0; var draws = 0
        var touchOk = 0; var touchFail = 0
        var readSum = 0L; var readN = 0
        var thinkSum = 0L; var thinkN = 0
        fun toJson() = JSONObject().put("w", wins).put("l", losses).put("d", draws)
            .put("tok", touchOk).put("tf", touchFail)
            .put("rs", readSum).put("rn", readN).put("ts", thinkSum).put("tn", thinkN)
        companion object {
            fun from(o: JSONObject) = Bucket().also {
                it.wins = o.optInt("w"); it.losses = o.optInt("l"); it.draws = o.optInt("d")
                it.touchOk = o.optInt("tok"); it.touchFail = o.optInt("tf")
                it.readSum = o.optLong("rs"); it.readN = o.optInt("rn")
                it.thinkSum = o.optLong("ts"); it.thinkN = o.optInt("tn")
            }
        }
    }

    private val buckets = HashMap<String, Bucket>()
    private var file: File? = null
    private var version = "?"
    private var mode = "brain"
    private var dirty = 0

    @Synchronized
    fun init(ctx: Context) {
        if (file != null) return
        val app = ctx.applicationContext
        file = File(app.filesDir, "match_metrics.json")
        version = try { app.packageManager.getPackageInfo(app.packageName, 0).versionName ?: "?" } catch (_: Throwable) { "?" }
        try {
            val f = file!!
            if (f.exists()) {
                val root = JSONObject(f.readText())
                for (k in root.keys()) buckets[k] = Bucket.from(root.getJSONObject(k))
            }
        } catch (_: Throwable) { buckets.clear() }
    }

    private fun cur(): Bucket = buckets.getOrPut("$version:$mode") { Bucket() }

    @Synchronized fun setMode(m: String) { mode = m }
    @Synchronized fun recordRead(ms: Long) { if (ms in 0..60000) { cur().readSum += ms; cur().readN++; touched() } }
    @Synchronized fun recordThink(ms: Long) { if (ms in 0..60000) { cur().thinkSum += ms; cur().thinkN++; touched() } }
    @Synchronized fun recordTouch(ok: Boolean) { if (ok) cur().touchOk++ else cur().touchFail++; touched() }

    /** won = null means a draw. */
    @Synchronized
    fun recordResult(won: Boolean?) {
        val b = cur()
        when (won) { true -> b.wins++; false -> b.losses++; null -> b.draws++ }
        save()
    }

    private fun touched() { if (++dirty >= 50) save() }

    @Synchronized
    fun save() {
        dirty = 0
        val f = file ?: return
        try {
            val root = JSONObject()
            for ((k, v) in buckets) root.put(k, v.toJson())
            f.writeText(root.toString())
        } catch (_: Throwable) { }
    }

    private fun pct(a: Int, b: Int) = if (b == 0) "-" else "%.0f%%".format(100.0 * a / b)

    /** One line per version/mode: record, win rate, touch success, mean read and decision time. */
    @Synchronized
    fun summary(): String {
        if (buckets.isEmpty()) return "هنوز آماری ثبت نشده"
        return buckets.entries.sortedBy { it.key }.joinToString("\n") { (k, b) ->
            val n = b.wins + b.losses + b.draws
            "$k: ${b.wins}برد ${b.losses}باخت ${b.draws}مساوی (برد ${pct(b.wins, n)}) | لمس موفق ${pct(b.touchOk, b.touchOk + b.touchFail)} | " +
                "خوانش ${if (b.readN == 0) "-" else (b.readSum / b.readN).toString()}ms | تصمیم ${if (b.thinkN == 0) "-" else (b.thinkSum / b.thinkN).toString()}ms"
        }
    }
}
