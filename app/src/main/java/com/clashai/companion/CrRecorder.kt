package com.aiplayer.companion

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Records the user's own game for calibrating the simulator: a screenshot about every 300 ms plus what the
 * vision read from it. Never touches the screen. Saved as zip parts (small enough to upload) in Downloads/AiPlayer.
 */
object CrRecorder {
    private const val EVERY_MS = 300L
    private const val PART_BYTES = 4L * 1024 * 1024
    /** A part is also saved every 40 s, so a battle is never lost if the app or the service is killed before Stop. */
    private const val PART_MS = 40_000L
    private var partAt = 0L
    private var zip: ZipOutputStream? = null
    /** Each part is zipped in memory (about 4 MB) and written once, so no cache file can vanish or stay empty. */
    private var mem: java.io.ByteArrayOutputStream? = null
    private var partName = ""
    private var ctx: Context? = null
    private val states = StringBuilder()
    private var session = 0L
    private var part = 0
    private var frames = 0
    private var bytes = 0L
    private var lastAt = 0L

    /** When on, the bot's own games (automatic touch) are recorded too. */
    @Volatile var botGames: Boolean = false

    /** Numbers only for the bot's own games: no pictures, so a battle is tens of KB instead of tens of MB. */
    @Volatile var lite: Boolean = true

    /** The same for the games YOU play (the hand, the next card and the units read from the screen are still saved). */
    @Volatile var liteOwn: Boolean = true

    /** One structured line for every card the bot decides to play: who decided, what, and where. */
    @Synchronized
    fun noteDecision(src: String, card: String, tx: Int, ty: Int, elixir: Int, threat: Boolean, why: String) {
        if (!botGames || session == 0L) return
        try {
            states.append(JSONObject().put("ms", SystemClock.elapsedRealtime()).put("decision", true)
                .put("src", src).put("card", card).put("tx", tx).put("ty", ty)
                .put("elixir", elixir).put("threat", threat).put("why", why.take(120)).toString()).append('\n')
        } catch (_: Throwable) { }
    }

    /** win / loss / draw of the battle that just ended (saved with the same file). */
    @Synchronized
    fun noteResult(won: Boolean?) {
        if (!botGames || session == 0L) return
        try {
            states.append(JSONObject().put("ms", SystemClock.elapsedRealtime())
                .put("result", if (won == null) "draw" else if (won) "win" else "loss").toString()).append('\n')
        } catch (_: Throwable) { }
    }

    /** What the bot said or did; saved between the pictures. */
    @Synchronized
    fun note(message: String) {
        if (!botGames || session == 0L) return
        states.append(JSONObject().put("ms", SystemClock.elapsedRealtime()).put("note", message).toString()).append('\n')
    }

    /** What the bot's own read of the screen found (the bot already reads every frame, so this costs nothing extra). */
    @Synchronized
    fun noteState(st: CrState, enemyElixir: Float) {
        if (!botGames || session == 0L) return
        try {
            states.append(JSONObject().put("ms", SystemClock.elapsedRealtime()).put("state", true)
                .put("elixir", st.elixir).put("oppElixir", enemyElixir.toDouble()).put("time", st.timeLeft).put("overtime", st.overtime)
                .put("hand", JSONArray(st.hand.map { it?.name ?: "" })).put("ready", JSONArray(st.ready.toList()))
                .put("towers", JSONObject(st.towers))
                .put("tracks", JSONArray(st.tracks.map { describe(it) })).toString()).append('\n')
        } catch (_: Throwable) { }
    }

    @Synchronized
    fun add(context: Context, frame: Bitmap, bot: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastAt < (if (bot) 500L else EVERY_MS)) return
        lastAt = now
        ctx = context.applicationContext
        if (session == 0L) session = System.currentTimeMillis()
        if (zip == null) open()
        if (bot && lite) {
            // The states and notes are what the analysis needs; the pictures are skipped. Saved at the end of a battle (flush).
            if (now - partAt >= 240_000L) close()
            return
        }

        val name = String.format(java.util.Locale.US, "f%06d.jpg", frames++)
        if (bot || !liteOwn) {
            val w = minOf(540, frame.width)
            val small = Bitmap.createScaledBitmap(frame, w, frame.height * w / frame.width, true)
            val jpg = ByteArrayOutputStream()
            small.compress(Bitmap.CompressFormat.JPEG, 65, jpg)
            if (small !== frame) small.recycle()
            put(name, jpg.toByteArray())
        }

        // The vision may be wrong; the pictures are the truth and this shows where it fails.
        val o = JSONObject().put("f", name).put("ms", now).put("w", frame.width).put("h", frame.height)
        // Reading the picture is slow, so only every fourth one is read; the others keep the frame rate up.
        if (!bot && frames % 4 == 1) try {
            val vision = CrBot.visionFor(ctx!!)
            vision?.read(frame, false)?.let { s ->
                o.put("timer", vision.timerDebug)
                o.put("battle", s.inBattle).put("elixir", s.elixir).put("time", s.timeLeft).put("overtime", s.overtime)
                    .put("hand", JSONArray(s.hand.map { it?.name ?: "" })).put("next", s.next?.name ?: "")
                    .put("towers", JSONObject(s.towers))
                    .put("tracks", JSONArray(s.tracks.map { describe(it) }))
            }
        } catch (e: Throwable) {
            o.put("error", e.message ?: e.javaClass.simpleName)
        }
        states.append(o.toString()).append('\n')
        if (!bot) AutoTouchService.setLearningBadge(true, "ضبط: $frames")
        if (bytes >= PART_BYTES || now - partAt >= (if (!bot && liteOwn) 240_000L else PART_MS)) close()
    }

    /** Save what has been recorded so far (called at the end of a battle); recording continues in a new part. */
    @Synchronized
    fun flush() { close() }

    /** A play seen while watching (TV Royale or your own game): saved in record_*.zip like the other recordings. */
    @Synchronized
    fun notePlaySeen(context: Context, line: String) {
        try {
            ctx = context.applicationContext
            if (session == 0L) session = System.currentTimeMillis()
            if (zip == null) open()
            states.append(line).append('\n')
            if (SystemClock.elapsedRealtime() - partAt >= 180_000L) close()
        } catch (_: Throwable) { }
    }

    private fun describe(t: CrTrackInfo) = JSONObject()
        .put("id", t.id).put("unit", t.unit).put("ally", t.ally)
        .put("x", t.x).put("y", t.y).put("born", t.born)

    private fun open() {
        part++
        bytes = 0L
        partAt = SystemClock.elapsedRealtime()
        partName = "record_${session}_part$part.zip"
        val m = java.io.ByteArrayOutputStream(5 * 1024 * 1024)
        mem = m
        zip = ZipOutputStream(m)
    }

    private fun put(name: String, data: ByteArray) {
        zip!!.putNextEntry(ZipEntry(name))
        zip!!.write(data)
        zip!!.closeEntry()
        bytes += data.size
    }

    /** What happened to each part (saved into the next part as recorder_log.txt, so a lost part can be explained). */
    private val recLog = StringBuilder()
    private fun rlog(m: String) {
        recLog.append(SystemClock.elapsedRealtime()).append(' ').append(m).append('\n')
        if (recLog.length > 6000) recLog.delete(0, recLog.length - 4000)
    }

    private fun close() {
        val z = zip ?: return
        val m = mem ?: return
        val name = partName
        val c = ctx ?: return
        rlog("close part=$part frames=$frames bytes=$bytes")
        var data: ByteArray? = null
        try {
            put("states.jsonl", states.toString().toByteArray())
            if (recLog.isNotEmpty()) put("recorder_log.txt", recLog.toString().toByteArray())
            z.close()
            data = m.toByteArray()
            rlog("zip built size=${data.size}")
            val where = export(c, name, data)
            rlog("saved $where")
            AdviceLog.info("فایل ضبط ذخیره شد: $where")
        } catch (e: Throwable) {
            rlog("FAILED ${e.javaClass.simpleName}: ${e.message}")
            AdviceLog.error("ذخیرهٔ ضبط ناموفق بود: ${e.message}")
            // Keep the part inside the app so it can be saved again later instead of being lost.
            try { if (data != null && data.isNotEmpty()) File(c.filesDir, "pending_$name").writeBytes(data) } catch (_: Throwable) { }
        }
        states.setLength(0)
        zip = null
        mem = null
        retryPending(c)
    }

    /** Parts that could not be saved before are tried again. */
    private fun retryPending(c: Context) {
        try {
            val list = c.filesDir.listFiles { x -> x.name.startsWith("pending_record_") } ?: return
            for (p in list) {
                try {
                    val where = export(c, p.name.removePrefix("pending_"), p.readBytes())
                    p.delete()
                    rlog("retry saved $where")
                    AdviceLog.info("بخش ذخیره‌نشدهٔ قبلی ذخیره شد: $where")
                } catch (e: Throwable) {
                    rlog("retry failed ${p.name}: ${e.javaClass.simpleName}: ${e.message}")
                }
            }
        } catch (_: Throwable) { }
    }

    private fun export(c: Context, name: String, data: ByteArray): String {
        val size = data.size
        if (size <= 0) error("فایل ضبط خالی است")
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name)
                    put(MediaStore.Downloads.MIME_TYPE, "application/zip")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/AiPlayer")
                    put(MediaStore.Downloads.IS_PENDING, 1)   // hidden from other apps until fully written
                }
                val uri = c.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: error("MediaStore")
                try {
                    c.contentResolver.openOutputStream(uri)!!.use { out -> out.write(data); out.flush() }
                } catch (e: Throwable) {
                    c.contentResolver.delete(uri, null, null)
                    throw e
                }
                val done = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
                c.contentResolver.update(uri, done, null, null)
                return "Download/AiPlayer/$name (${size / 1024} KB)"
            } catch (e: Exception) {
                // Fall through to the app's own folder so the recording is not lost.
                AdviceLog.error("ذخیره در Download ناموفق بود (${e.message}); در پوشهٔ برنامه ذخیره می‌شود")
            }
        }
        val target = File(c.getExternalFilesDir(null) ?: c.filesDir, name)
        target.writeBytes(data)
        return target.absolutePath + " (${size / 1024} KB)"
    }

    @Synchronized
    fun stop() {
        close()
        session = 0L
        part = 0
        frames = 0
        lastAt = 0L
    }
}
