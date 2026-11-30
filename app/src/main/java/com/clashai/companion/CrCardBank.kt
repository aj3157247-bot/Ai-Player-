package com.aiplayer.companion

import android.content.Context
import android.graphics.BitmapFactory
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Builds the card-art bank on the phone itself. The catalogue (assets/crbot/cr_card_catalog.json) lists every
 * card, evolution, hero, champion and tower troop with its image; each image is turned into the same embedding
 * the hand-card reader uses and stored in cr_card_bank.txt, so the download happens only once.
 * It runs in a background thread and never blocks the game loop.
 */
object CrCardBank {
    private const val FILE = "cr_card_bank.txt"
    private const val CATALOG = "crbot/cr_card_catalog.json"
    private const val REF_W = 61   // size of a hand card in the reference picture (see CrVision.handBoxes)
    private const val REF_H = 76
    private const val MAX_FAILS = 12

    @Volatile private var started = false

    fun start(ctx: Context, data: CrData, embed: (ByteArray, Int, Int) -> FloatArray?) {
        if (started) return
        started = true
        val app = ctx.applicationContext
        Thread({
            try {
                run(app, data, embed)
            } catch (e: Exception) {
                AdviceLog.info("بانک کارت: خطا ${e.message}")
            }
        }, "cr-card-bank").apply { isDaemon = true; start() }
    }

    private fun normalize(s: String): String = s.lowercase().filter { (it in 'a'..'z') || (it in '0'..'9') }

    private fun run(ctx: Context, data: CrData, embed: (ByteArray, Int, Int) -> FloatArray?) {
        val file = File(ctx.filesDir, FILE)
        val done = HashSet<String>()
        if (file.exists()) file.forEachLine { line -> line.split("\t").firstOrNull()?.let { done.add(it) } }

        val keyOf = HashMap<String, String>()
        for (k in data.cards.keys) keyOf[normalize(k)] = k

        val text = ctx.assets.open(CATALOG).use { String(it.readBytes(), Charsets.UTF_8) }
        val cards = JSONObject(text).getJSONArray("cards")

        var added = 0
        var skipped = 0
        var failed = 0
        for (i in 0 until cards.length()) {
            if (failed >= MAX_FAILS) break   // no network or site down: try again on the next start
            val o = cards.getJSONObject(i)
            val name = o.getString("name")
            if (name in done) continue
            val key = keyOf[normalize(name)]
            if (key == null) {               // not in cards.json yet: the vision cannot name it
                skipped++
                continue
            }
            val art = key   // the catalogue picture is always the base card, never the evolved art
            val bytes = download(o.getString("image_url"))
            if (bytes == null) {
                failed++
                continue
            }
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            if (bmp == null) {
                failed++
                continue
            }
            val w = bmp.width
            val h = bmp.height
            val px = IntArray(w * h)
            bmp.getPixels(px, 0, w, 0, 0, w, h)
            bmp.recycle()
            for (j in px.indices) px[j] = flatten(px[j])
            val rgb = CrImg.sample(px, w, h, 0f, 0f, w.toFloat(), h.toFloat(), REF_W, REF_H)
            val vec = embed(rgb, REF_W, REF_H)
            if (vec == null) {
                failed++
                continue
            }
            data.addArt(art, vec)
            file.appendText("$name\t$art\t${vec.joinToString(",")}\n")
            added++
        }
        AdviceLog.info("بانک کارت: $added افزوده شد، $skipped بدون نام در cards.json، $failed ناموفق")
    }

    /** Puts a transparent pixel on a light background, so the card frame and art keep their colours. */
    private fun flatten(p: Int): Int {
        val a = (p ushr 24) and 255
        if (a == 255) return p or (0xFF shl 24)
        val inv = 255 - a
        val r = (((p shr 16) and 255) * a + 255 * inv) / 255
        val g = (((p shr 8) and 255) * a + 255 * inv) / 255
        val b = ((p and 255) * a + 255 * inv) / 255
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    private fun download(url: String): ByteArray? = try {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 10000
        c.readTimeout = 15000
        c.setRequestProperty("User-Agent", "Mozilla/5.0")
        if (c.responseCode != 200) {
            c.disconnect()
            null
        } else {
            c.inputStream.use { it.readBytes() }
        }
    } catch (e: Exception) {
        null
    }
}
