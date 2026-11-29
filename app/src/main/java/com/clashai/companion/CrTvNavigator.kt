package com.aiplayer.companion

import android.graphics.Bitmap

/**
 * Lets the video-learning mode run by itself on the TV Royale screen: it finds the green "Watch" buttons (each one
 * sits next to a blue "Share" button), presses one, lets the replay play while CrObserver learns from it, goes
 * back when the replay is over, and takes the next one. It only ever presses Watch, scrolls the list, or goes
 * back; it never plays a card, and it is used only in the video-learning mode.
 */
object CrTvNavigator {
    private var idleSince = 0L
    private var lastActionAt = 0L
    private var backs = 0
    private var visits = 0
    private var scrolledAtVisit = -1
    private var sawBattle = false
    private var gaveUp = false

    fun reset() {
        idleSince = 0L
        lastActionAt = 0L
        backs = 0
        visits = 0
        scrolledAtVisit = -1
        sawBattle = false
        gaveUp = false
    }

    /** A replay (or any battle) is on screen. */
    fun onBattle() {
        sawBattle = true
        idleSince = 0L
        backs = 0
        gaveUp = false
    }

    /** No battle on screen: find what to press next. */
    fun onIdle(frame: Bitmap) {
        if (!CrPlayMemory.autoTv) return
        val now = System.currentTimeMillis()
        if (idleSince == 0L) idleSince = now
        // Let the screen settle (loading, end-of-replay animation) before pressing anything.
        if (now - idleSince < 2500L || now - lastActionAt < 2500L) return
        val buttons = findWatchButtons(frame)
        if (buttons.isNotEmpty()) {
            // Every few visits scroll the list first, so different replays are watched.
            if (visits > 0 && visits % 3 == 0 && scrolledAtVisit != visits) {
                scrolledAtVisit = visits
                lastActionAt = now
                AutoTouchService.tvSwipe(0.5f, 0.78f, 0.5f, 0.36f)
                AdviceLog.info("TV Royale: ورق زدن لیست برای ویدئوهای تازه")
                return
            }
            val b = buttons[visits % buttons.size]
            visits++
            lastActionAt = now
            idleSince = 0L
            backs = 0
            sawBattle = false
            gaveUp = false
            AutoTouchService.tvTap(b[0], b[1])
            AdviceLog.info("TV Royale: شروع تماشای ویدئوی شمارهٔ $visits برای یادگیری")
            return
        }
        // No list on screen. After a replay, go back a few times to reach it again.
        if (sawBattle && backs < 4) {
            backs++
            lastActionAt = now
            AutoTouchService.tvBack()
            AdviceLog.info("TV Royale: خروج از ویدئو و برگشت به لیست ($backs)")
        } else if (sawBattle && !gaveUp) {
            gaveUp = true
            AdviceLog.info("از ویدئو خارج نشد؛ خودت به لیست TV Royale برگرد، بقیه را خودش انجام می‌دهد")
        }
    }

    private class Blob(var x0: Int, var y0: Int, var x1: Int, var y1: Int, var n: Int)

    /** Centres (x, y as fractions of the screen) of the Watch buttons that are fully visible, top first. */
    fun findWatchButtons(frame: Bitmap): List<FloatArray> {
        val sw = frame.width / 4
        val sh = frame.height / 4
        if (sw < 60 || sh < 60) return emptyList()
        val small = Bitmap.createScaledBitmap(frame, sw, sh, false)
        val px = IntArray(sw * sh)
        small.getPixels(px, 0, sw, 0, 0, sw, sh)
        if (small !== frame) small.recycle()
        val n = sw * sh
        val green = BooleanArray(n)
        val blue = BooleanArray(n)
        for (i in 0 until n) {
            val c = px[i]
            val r = (c shr 16) and 255
            val g = (c shr 8) and 255
            val b = c and 255
            green[i] = g > 150 && r < 130 && b < 100 && g - r > 50 && g - b > 80
            blue[i] = b > 170 && r < 100 && g in 90..190 && b - r > 100
        }
        val seen = BooleanArray(n)
        val stack = IntArray(n)
        val found = ArrayList<FloatArray>()
        for (start in 0 until n) {
            if (!green[start] || seen[start]) continue
            var sp = 0
            stack[sp++] = start
            seen[start] = true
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
                if (x > 0 && green[p - 1] && !seen[p - 1]) { seen[p - 1] = true; stack[sp++] = p - 1 }
                if (x < sw - 1 && green[p + 1] && !seen[p + 1]) { seen[p + 1] = true; stack[sp++] = p + 1 }
                if (y > 0 && green[p - sw] && !seen[p - sw]) { seen[p - sw] = true; stack[sp++] = p - sw }
                if (y < sh - 1 && green[p + sw] && !seen[p + sw]) { seen[p + sw] = true; stack[sp++] = p + sw }
            }
            val bw = blob.x1 - blob.x0 + 1
            val bh = blob.y1 - blob.y0 + 1
            // The Watch button: about 20% of the screen wide and 3% high, on the right half, solid green.
            if (bw < sw * 0.14f || bw > sw * 0.30f) continue
            if (bh < sh * 0.012f || bh > sh * 0.045f) continue
            if (blob.x0 < sw * 0.5f) continue
            val cy = (blob.y0 + blob.y1) / 2
            if (cy < sh * 0.28f || cy > sh * 0.94f) continue
            if (blob.n.toFloat() / (bw * bh) < 0.40f) continue
            // A blue Share button must sit just to its left, on the same row.
            val bx1 = blob.x0 - 3
            val bx0 = Math.max(0, blob.x0 - bw - 8)
            var blueCount = 0
            var area = 0
            for (yy in blob.y0..blob.y1) for (xx in bx0..bx1) {
                area++
                if (blue[yy * sw + xx]) blueCount++
            }
            if (area == 0 || blueCount.toFloat() / area < 0.20f) continue
            found.add(floatArrayOf((blob.x0 + blob.x1 + 1) / 2f / sw, (blob.y0 + blob.y1 + 1) / 2f / sh))
        }
        found.sortBy { it[1] }
        return found
    }
}
