package com.aiplayer.companion

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * counters.json: what the winners of many real replays answered each attack with, and where (built in Colab by counters.py).
 * The attacker is always in the LEFT lane in the table and y is small on our side; a threat on the right is mirrored.
 * The file is imported by the user and kept inside the app; without it the brain behaves as before.
 */
object CrCounters {
    class Answer(val tx: Int, val ty: Int, val weight: Float)

    private const val FILE = "counters.json"
    @Volatile private var table: JSONObject? = null
    @Volatile private var tried = false

    private fun load(ctx: Context) {
        if (tried) return
        tried = true
        table = try {
            val f = File(ctx.filesDir, FILE)
            if (f.exists()) JSONObject(f.readText()).getJSONObject("table") else null
        } catch (e: Throwable) { null }
    }

    fun summary(ctx: Context): String {
        load(ctx)
        val t = table ?: return "هنوز counters.json وارد نشده است."
        return "جدول پاسخ وارد شده: ${t.length()} کارت حمله. مغز هنگام دفاع از آن کمک می‌گیرد."
    }

    fun import(ctx: Context, uri: Uri): String = try {
        val text = ctx.contentResolver.openInputStream(uri)!!.use { it.readBytes().toString(Charsets.UTF_8) }
        val t = JSONObject(text).getJSONObject("table")
        if (t.length() == 0) "فایل خالی است"
        else {
            File(ctx.filesDir, FILE).writeText(text)
            table = t
            tried = true
            "جدول وارد شد"
        }
    } catch (e: Throwable) { "این فایل counters.json نیست" }

    fun remove(ctx: Context) {
        File(ctx.filesDir, FILE).delete()
        table = null
        tried = true
    }

    /** The winners' answer with [card] to [attacker] standing at (x, y), or null if the table has none. */
    fun lookup(ctx: Context, attacker: String, x: Int, y: Int, card: String): Answer? {
        load(ctx)
        val rows: JSONArray = table?.optJSONObject(attacker)?.optJSONArray(if (y <= 12) "deep" else "bridge") ?: return null
        var top = 0.0
        var found: JSONArray? = null
        for (i in 0 until rows.length()) {
            val r = rows.getJSONArray(i)
            top = Math.max(top, r.getDouble(2))
            if (r.getString(0) == card) found = r
        }
        val f = found ?: return null
        if (top <= 0.0) return null
        val tx = if (x > 8) 17 - f.getInt(3) else f.getInt(3)
        return Answer(tx.coerceIn(0, 17), f.getInt(4).coerceIn(0, 31), (f.getDouble(2) / top).toFloat())
    }
}
