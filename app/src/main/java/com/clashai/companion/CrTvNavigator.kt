package com.aiplayer.companion

import android.content.Context
import android.graphics.Bitmap
import java.io.File

/**
 * Runs the TV Royale video-learning by itself:
 *  - finds the replays on the list (green "Watch" buttons, each with a blue "Share" button beside it),
 *  - watches each replay exactly once; a replay is remembered by a picture of its row (both decks and both names),
 *    so the same replay is never played twice, not even after scrolling or restarting the app,
 *  - presses "OK" on the result screen when a replay ends and goes on to the next one,
 *  - scrolls the list for new replays and moves to the next league when a list is finished.
 * It never plays a card; it only presses Watch, OK, scrolls and changes league.
 */
object CrTvNavigator {
    private const val SETTLE_MS = 1200L          // pause after each press so the screen can settle
    private const val START_TIMEOUT_MS = 9000L   // how long to wait for a replay to start after Watch
    private const val NO_LIST_BACK_MS = 25000L   // no list and no OK for this long: go back once
    private const val MAX_SCROLLS_WITHOUT_NEW = 3
    private const val MAX_TOTAL_SCROLLS = 40
    private const val MAX_LEAGUE_SWITCHES_WITHOUT_NEW = 2
    private const val SIG_W = 24
    private const val SIG_H = 8
    private const val SAME_DIFF = 10f            // average grey difference below which two rows are the same replay
    private const val FILE = "tv_watched_v2.txt"
    // Right arrow of the league banner (fractions of the screen).
    private const val RIGHT_ARROW_X = 0.912f
    private const val RIGHT_ARROW_Y = 0.249f

    private class Blob(var x0: Int, var y0: Int, var x1: Int, var y1: Int, var n: Int)
    private class Masks(val sw: Int, val sh: Int, val green: BooleanArray, val blue: BooleanArray, val white: BooleanArray)

    /** Replays already watched (kept between runs). */
    private val seen = ArrayList<IntArray>()
    /** How many times a replay did not start, keyed by its picture. */
    private val failCounts = HashMap<Int, Int>()
    private var file: File? = null
    private var loaded = false

    private var pendingSig: IntArray? = null
    private var pendingSince = 0L
    private var lastActionAt = 0L
    private var noListSince = 0L
    private var scrollsWithoutNew = 0
    private var switchesWithoutNew = 0
    private var finished = false
    /** The rows seen just before the last scroll: if they look the same after it, the list did not move. */
    private var lastScrollRows: List<IntArray>? = null
    private var totalScrolls = 0
    private val persisted = HashSet<Int>()

    fun init(ctx: Context) {
        if (loaded) return
        loaded = true
        val f = File(ctx.applicationContext.filesDir, FILE)
        file = f
        try {
            if (f.exists()) f.forEachLine { line -> parse(line)?.let { seen.add(it); persisted.add(it.contentHashCode()) } }
        } catch (_: Exception) {
        }
    }

    private fun parse(line: String): IntArray? {
        val parts = line.trim().split(",")
        if (parts.size != SIG_W * SIG_H) return null
        val out = IntArray(parts.size)
        for (i in parts.indices) out[i] = parts[i].toIntOrNull() ?: return null
        return out
    }

    /** Clears the state of the current run (the list of watched replays is kept). */
    fun reset() {
        pendingSig = null
        pendingSince = 0L
        lastActionAt = 0L
        noListSince = 0L
        scrollsWithoutNew = 0
        switchesWithoutNew = 0
        finished = false
        lastScrollRows = null
        totalScrolls = 0
    }

    fun watchedCount(): Int = seen.size
    fun isFinished(): Boolean = finished

    /** In the list of watched replays at once (so it is never pressed twice) and in the file for the next run. */
    private fun remember(sig: IntArray) {
        if (!isSeen(sig)) seen.add(sig)
        if (!persisted.add(sig.contentHashCode())) return
        try {
            file?.appendText(sig.joinToString(",") + "\n")
        } catch (_: Exception) {
        }
    }

    /**
     * Called for every frame in the video-learning mode. [inBattle] is what the vision engine sees right now
     * (true while a replay plays). While a replay plays it taps nothing.
     */
    fun onFrame(frame: Bitmap, inBattle: Boolean) {
        if (!CrPlayMemory.autoTv || finished) return
        val now = System.currentTimeMillis()

        if (inBattle) {
            // A replay is playing: it counts as watched now.
            noListSince = 0L
            pendingSig?.let { remember(it) }
            pendingSig = null
            return
        }
        if (now - lastActionAt < SETTLE_MS) return

        // 1) The replay has ended and the result screen shows OK: press it.
        val ok = findOkButton(frame)
        if (ok != null) {
            pendingSig?.let { remember(it) }
            pendingSig = null
            press(ok[0], ok[1], now)
            AdviceLog.info("TV Royale: ویدئو تمام شد؛ دکمهٔ OK زده شد")
            return
        }

        // 2) A Watch button was pressed and the replay has not started yet.
        val p = pendingSig
        if (p != null) {
            if (now - pendingSince < START_TIMEOUT_MS) return
            pendingSig = null
            val key = p.contentHashCode()
            val fails = (failCounts[key] ?: 0) + 1
            failCounts[key] = fails
            if (fails >= 2) remember(p) else seen.remove(p)   // one more try, then skip it for good
            AdviceLog.info("TV Royale: ویدئو شروع نشد (تلاش $fails)")
        }

        // 3) The replay list.
        val rows = findRows(frame)
        if (rows.isEmpty()) {
            if (noListSince == 0L) noListSince = now
            if (now - noListSince > NO_LIST_BACK_MS) {
                noListSince = now
                lastActionAt = now
                AutoTouchService.tvBack()
                AdviceLog.info("TV Royale: لیست دیده نشد؛ یک بار برگشت")
            }
            return
        }
        noListSince = 0L

        val fresh = rows.firstOrNull { !isSeen(it.sig) }
        if (fresh != null) {
            scrollsWithoutNew = 0
            switchesWithoutNew = 0
            lastScrollRows = null
            totalScrolls = 0
            pendingSig = fresh.sig
            pendingSince = now
            seen.add(fresh.sig)   // never pressed again, whatever happens next
            press(fresh.x, fresh.y, now)
            AdviceLog.info("TV Royale: تماشای ویدئوی تازه (شمارهٔ ${seen.size + 1})")
            return
        }

        // 4) Everything on screen was watched: scroll for more. Only a scroll that left the list unchanged counts
        // as a failure (the end of the list, or a swipe the game ignored); a list that moved is simply scrolled on.
        val before = lastScrollRows
        if (before != null && sameRows(rows, before)) scrollsWithoutNew++ else scrollsWithoutNew = 0
        if (scrollsWithoutNew < MAX_SCROLLS_WITHOUT_NEW && totalScrolls < MAX_TOTAL_SCROLLS) {
            lastScrollRows = rows.map { it.sig }
            totalScrolls++
            lastActionAt = now
            // A slow drag from the left side (away from the buttons) first, then a longer drag, then a quick fling.
            when (scrollsWithoutNew) {
                0 -> AutoTouchService.tvSwipe(0.25f, 0.72f, 0.25f, 0.42f, 1000L)
                1 -> AutoTouchService.tvSwipe(0.20f, 0.75f, 0.20f, 0.38f, 1500L)
                else -> AutoTouchService.tvSwipe(0.50f, 0.78f, 0.50f, 0.36f, 380L)
            }
            AdviceLog.info("TV Royale: ورق زدن لیست برای ویدئوهای تازه ($totalScrolls)")
            return
        }

        // 5) The list of this league is finished: go to the next league.
        scrollsWithoutNew = 0
        lastScrollRows = null
        totalScrolls = 0
        if (switchesWithoutNew >= MAX_LEAGUE_SWITCHES_WITHOUT_NEW) {
            finished = true
            AdviceLog.info("TV Royale: همهٔ ویدئوهای تازه تمام شد")
            return
        }
        switchesWithoutNew++
        press(RIGHT_ARROW_X, RIGHT_ARROW_Y, now)
        AdviceLog.info("TV Royale: رفتن به لیگ بعدی")
    }

    private fun press(x: Float, y: Float, now: Long) {
        lastActionAt = now
        AutoTouchService.tvTap(x, y)
    }

    private fun isSeen(sig: IntArray): Boolean = seen.any { diff(it, sig) < SAME_DIFF }

    private fun sameRows(now: List<Row>, before: List<IntArray>): Boolean {
        if (now.size != before.size) return false
        for (i in now.indices) if (diff(now[i].sig, before[i]) >= SAME_DIFF) return false
        return true
    }

    private fun diff(a: IntArray, b: IntArray): Float {
        var s = 0L
        for (i in a.indices) s += Math.abs(a[i] - b[i])
        return s.toFloat() / a.size
    }

    private class Row(val x: Float, val y: Float, val sig: IntArray)

    private fun findRows(frame: Bitmap): List<Row> {
        val out = ArrayList<Row>()
        for (hit in findWatchButtons(frame)) {
            val sig = signature(frame, hit[2]) ?: continue
            out.add(Row(hit[0], hit[1], sig))
        }
        return out
    }

    /**
     * A grey picture of one row: the two player names and the two decks above its Watch button. It is taken relative
     * to the button, so it is the same wherever the list is scrolled. Rows too close to the top of the list are skipped.
     */
    private fun signature(frame: Bitmap, watchTop: Float): IntArray? {
        val w = frame.width
        val h = frame.height
        val fy0 = watchTop - 0.175f
        val fy1 = watchTop - 0.01f
        if (fy0 < 0.29f) return null
        val x0 = (w * 0.04f).toInt()
        val x1 = (w * 0.96f).toInt() - 1
        val y0 = (fy0 * h).toInt()
        val y1 = (fy1 * h).toInt() - 1
        if (x1 <= x0 || y1 <= y0) return null
        val out = IntArray(SIG_W * SIG_H)
        for (j in 0 until SIG_H) for (i in 0 until SIG_W) {
            val px = x0 + ((i * 2 + 1) * (x1 - x0)) / (SIG_W * 2)
            val py = y0 + ((j * 2 + 1) * (y1 - y0)) / (SIG_H * 2)
            val c = frame.getPixel(px, py)
            out[j * SIG_W + i] = (((c shr 16) and 255) + ((c shr 8) and 255) + (c and 255)) / 3
        }
        return out
    }

    /** Centres (x, y as fractions) and top (fraction) of the fully visible Watch buttons, top first. */
    private fun findWatchButtons(frame: Bitmap): List<FloatArray> {
        val m = masks(frame) ?: return emptyList()
        val sw = m.sw
        val sh = m.sh
        val found = ArrayList<FloatArray>()
        for (b in blobs(m.green, sw, sh)) {
            val bw = b.x1 - b.x0 + 1
            val bh = b.y1 - b.y0 + 1
            // The Watch button: about 20% of the screen wide, a few percent high, on the right half, solid green.
            if (bw < sw * 0.14f || bw > sw * 0.30f) continue
            if (bh < sh * 0.012f || bh > sh * 0.045f) continue
            if (b.x0 < sw * 0.5f) continue
            val cy = (b.y0 + b.y1 + 1) / 2f / sh
            // Only buttons inside the visible list (not under the title or the bottom bar).
            if (cy < 0.30f || cy > 0.80f) continue
            if (b.n.toFloat() / (bw * bh) < 0.40f) continue
            // A blue Share button must sit just to its left, on the same row.
            val bx1 = b.x0 - 3
            val bx0 = Math.max(0, b.x0 - bw - 8)
            var blueCount = 0
            var area = 0
            for (yy in b.y0..b.y1) for (xx in bx0..bx1) {
                area++
                if (m.blue[yy * sw + xx]) blueCount++
            }
            if (area == 0 || blueCount.toFloat() / area < 0.20f) continue
            val cx = (b.x0 + b.x1 + 1) / 2f / sw
            found.add(floatArrayOf(cx, cy, b.y0.toFloat() / sh))
        }
        found.sortBy { it[1] }
        return found
    }

    /** Centre of the big blue OK button in the middle of the bottom part (it has white text on it). */
    private fun findOkButton(frame: Bitmap): FloatArray? {
        val m = masks(frame) ?: return null
        val sw = m.sw
        val sh = m.sh
        for (b in blobs(m.blue, sw, sh)) {
            val bw = b.x1 - b.x0 + 1
            val bh = b.y1 - b.y0 + 1
            if (bw < sw * 0.16f || bw > sw * 0.40f) continue
            if (bh < sh * 0.02f || bh > sh * 0.09f) continue
            val cx = (b.x0 + b.x1 + 1) / 2f / sw
            val cy = (b.y0 + b.y1 + 1) / 2f / sh
            if (cx < 0.38f || cx > 0.62f) continue
            if (cy < 0.72f || cy > 0.94f) continue
            var white = 0
            for (yy in b.y0..b.y1) for (xx in b.x0..b.x1) if (m.white[yy * sw + xx]) white++
            if (white.toFloat() / (bw * bh) < 0.02f) continue
            return floatArrayOf(cx, cy)
        }
        return null
    }

    private fun masks(frame: Bitmap): Masks? {
        val sw = frame.width / 4
        val sh = frame.height / 4
        if (sw < 60 || sh < 60) return null
        val small = Bitmap.createScaledBitmap(frame, sw, sh, false)
        val px = IntArray(sw * sh)
        small.getPixels(px, 0, sw, 0, 0, sw, sh)
        small.recycle()
        val n = sw * sh
        val green = BooleanArray(n)
        val blue = BooleanArray(n)
        val white = BooleanArray(n)
        for (i in 0 until n) {
            val c = px[i]
            val r = (c shr 16) and 255
            val g = (c shr 8) and 255
            val b = c and 255
            green[i] = g > 150 && r < 130 && b < 100 && g - r > 50 && g - b > 80
            blue[i] = b > 170 && r < 100 && g in 90..190 && b - r > 100
            white[i] = r > 225 && g > 225 && b > 225
        }
        return Masks(sw, sh, green, blue, white)
    }

    /** Connected regions of one colour mask. */
    private fun blobs(mask: BooleanArray, sw: Int, sh: Int): List<Blob> {
        val n = sw * sh
        val visited = BooleanArray(n)
        val stack = IntArray(n)
        val out = ArrayList<Blob>()
        for (start in 0 until n) {
            if (!mask[start] || visited[start]) continue
            var sp = 0
            stack[sp++] = start
            visited[start] = true
            val blob = Blob(start % sw, start / sw, start % sw, start / sw, 0)
            while (sp > 0) {
                val p = stack[--sp]
                val x = p % sw
                val y = p / sw
                blob.n++
                if (x < blob.x0) blob.x0 = x
                if (x > blob.x1) blob.x1 = x
                if (y < blob.y0) blob.y0 = y
                if (y > blob.y1) blob.y1 = y
                if (x > 0 && mask[p - 1] && !visited[p - 1]) { visited[p - 1] = true; stack[sp++] = p - 1 }
                if (x < sw - 1 && mask[p + 1] && !visited[p + 1]) { visited[p + 1] = true; stack[sp++] = p + 1 }
                if (y > 0 && mask[p - sw] && !visited[p - sw]) { visited[p - sw] = true; stack[sp++] = p - sw }
                if (y < sh - 1 && mask[p + sw] && !visited[p + sw]) { visited[p + sw] = true; stack[sp++] = p + sw }
            }
            out.add(blob)
        }
        return out
    }
}
