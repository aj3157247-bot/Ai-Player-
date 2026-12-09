package com.aiplayer.companion

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager

/**
 * Slows the screen-read loop when the phone is hot or short of memory, so long battles stay stable.
 * The check itself runs at most every 5 seconds and never throws.
 */
object CrDeviceGuard {
    @Volatile private var factor = 1.0
    @Volatile var lastNote: String = ""
        private set
    private var checkedAt = 0L

    /** The minimum time between two screen reads, [base] normally, longer under heat or memory pressure. */
    fun readIntervalMs(ctx: Context, base: Long): Long {
        val now = System.currentTimeMillis()
        if (now - checkedAt >= 5000L) {
            checkedAt = now
            factor = try { evaluate(ctx.applicationContext) } catch (_: Throwable) { 1.0 }
        }
        return (base * factor).toLong()
    }

    private fun evaluate(ctx: Context): Double {
        var f = 1.0
        val why = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 29) {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
            when (pm?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE) {
                PowerManager.THERMAL_STATUS_LIGHT -> { f = Math.max(f, 1.4); why.add("حرارت سبک") }
                PowerManager.THERMAL_STATUS_MODERATE -> { f = Math.max(f, 2.0); why.add("حرارت متوسط") }
                PowerManager.THERMAL_STATUS_SEVERE, PowerManager.THERMAL_STATUS_CRITICAL,
                PowerManager.THERMAL_STATUS_EMERGENCY, PowerManager.THERMAL_STATUS_SHUTDOWN -> { f = Math.max(f, 3.0); why.add("حرارت شدید") }
            }
        }
        val bat = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val tenths = bat?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
        val c = tenths / 10.0
        if (c >= 45.0) { f = Math.max(f, 3.0); why.add("باتری ${c}°") }
        else if (c >= 42.0) { f = Math.max(f, 2.0); why.add("باتری ${c}°") }
        val rt = Runtime.getRuntime()
        val usedFrac = (rt.totalMemory() - rt.freeMemory()).toDouble() / rt.maxMemory()
        if (usedFrac > 0.85) { f = Math.max(f, 1.5); why.add("حافظه ${(usedFrac * 100).toInt()}%") }
        val note = if (f > 1.0) "کاهش نرخ خوانش ×$f (${why.joinToString("، ")})" else ""
        if (note != lastNote) {
            lastNote = note
            if (note.isNotEmpty()) AdviceLog.info(note)
        }
        return f
    }
}
