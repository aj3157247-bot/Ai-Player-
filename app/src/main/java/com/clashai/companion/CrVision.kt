package com.aiplayer.companion

import ai.onnxruntime.OrtEnvironment
import android.content.Context
import android.graphics.Bitmap

class CrDet(val unit: CrUnit, val ally: Boolean, val tx: Int, val ty: Int, val conf: Float)

/** A followed unit as the learner sees it. */
class CrTrackInfo(
    val id: Int,
    val unit: String,
    val ally: Boolean,
    val x: Double,
    val y: Double,
    val startX: Double,
    val startY: Double,
    val born: Double,
    val hits: Int,
    val vx: Double = 0.0,
    val vy: Double = 0.0
)

class CrState(
    val inBattle: Boolean,
    val elixir: Int,
    /** Seconds left, -1 when unknown. */
    val timeLeft: Int,
    val overtime: Boolean,
    /** The four cards in hand, left to right (null: empty or not recognised). */
    val hand: List<CrCard?>,
    val handArt: List<String>,
    val next: CrCard?,
    /** Whether each hand card is drawn in colour (playable). */
    val ready: BooleanArray,
    /** Tower HP by name: -1 unknown (standing), 0 destroyed. */
    val towers: Map<String, Float>,
    val allies: List<CrDet>,
    val enemies: List<CrDet>,
    /** The opponent's cards worked out so far from the units they played. */
    val opponentCards: List<String> = emptyList(),
    /** Own cards observed in this battle; can be partial until the cycle reveals all eight. */
    val ownDeck: List<String> = emptyList(),
    /** Every unit followed now, with where it was first seen (used by the learner). */
    val tracks: List<CrTrackInfo> = emptyList(),
    /** False in a replay that shows no hand or elixir bar. */
    val handVisible: Boolean = true
)

/**
 * Where the parts of a Clash Royale battle are on this phone. The Windows project reads a 368 x 652 picture of a
 * 720 x 1280 screen; this phone is taller, so each part of the picture is mapped to the real screen separately:
 * the bottom block (cards, elixir) is anchored to the bottom centre, the timer to the top right, and the arena
 * (towers, units) is one uniformly scaled grid. Measured on 1080 x 2408 screenshots and verified with the
 * original models (elixir, timer, tower HP and card art were all read correctly).
 */
object CrGeo {
    const val REF_W = 368f
    const val REF_H = 652f

    fun bottom(b: FloatArray, w: Int, h: Int): FloatArray {
        val u = 3.1f * w / 1080f
        return floatArrayOf(w / 2f + u * (b[0] - 184f), h - u * (REF_H - b[1]), w / 2f + u * (b[2] - 184f), h - u * (REF_H - b[3]))
    }

    fun top(b: FloatArray, w: Int, h: Int): FloatArray {
        val k = w / 1080f
        val u = 3.1f * k
        return floatArrayOf(w - u * (REF_W - b[0]), u * b[1] - 20f * k, w - u * (REF_W - b[2]), u * b[3] - 20f * k)
    }

    private fun arenaScale(w: Int) = 3.37f * w / 1080f
    private fun arenaOx(w: Int) = -78f * w / 1080f
    private fun arenaOy(h: Int) = 70f * h / 2408f

    fun arena(b: FloatArray, w: Int, h: Int): FloatArray {
        val s = arenaScale(w)
        val ox = arenaOx(w)
        val oy = arenaOy(h)
        return floatArrayOf(ox + s * b[0], oy + s * b[1], ox + s * b[2], oy + s * b[3])
    }

    /** Centre of an arena tile (tiles count from the bottom left), as fractions of the screen. */
    fun tileCenter(tx: Int, ty: Int, w: Int, h: Int): FloatArray {
        val xd = 65.5f + (tx + 0.5f) * 32.56f
        val yd = 1280f - 284.9f - (ty + 0.5f) * 26.23f
        val xr = xd * REF_W / 720f
        val yr = yd * REF_H / 1280f
        val r = arena(floatArrayOf(xr, yr, xr, yr), w, h)
        return floatArrayOf(r[0] / w, r[1] / h)
    }

    /** Centre of the hand card i (0..3), as fractions of the screen. */
    fun handCenter(i: Int, w: Int, h: Int): FloatArray {
        val x0 = 87f + i * 66f
        val r = bottom(floatArrayOf(x0 + 30.5f, 546f + 38f, x0 + 30.5f, 546f + 38f), w, h)
        return floatArrayOf(r[0] / w, r[1] / h)
    }
}

class CrVision(ctx: Context) {
    val data = CrData(ctx)

    /** The hand slots that could not be named, with the three closest cards (for the status line). */
    @Volatile var unknownNote: String = ""
        private set
    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val cardModel = load(ctx, "card_embedder")
    private val elixirModel = load(ctx, "elixir_digits")
    private val timerModel = load(ctx, "timer_digits")
    private val hpModel = load(ctx, "tower_hp_digits")
    private val unitModel = load(ctx, "units_tiles")

    private fun load(ctx: Context, name: String): CrModel =
        CrModel(env, ctx.assets.open("crbot/$name.onnx").use { it.readBytes() })

    // Reference boxes (left, top, right, bottom) in the 368 x 652 picture.
    private val nextBox = floatArrayOf(27f, 610f, 55f, 645f)
    private val handBoxes = Array(4) { i -> floatArrayOf(87f + i * 66f, 546f, 87f + i * 66f + 61f, 546f + 76f) }
    private val elixirBar = floatArrayOf(100f, 630f, 360f, 641f)
    private val elixirNumber = floatArrayOf(100f, 618f, 132f, 646f)
    private val timerBox = floatArrayOf(304f, 31f, 368f, 68f)
    private val towerBoxes = linkedMapOf(
        // The enemy princess bar sits ABOVE the tower. On a 1080 x 2408 phone the old boxes (y 104..132) never covered the
        // number (measured: nothing read, while 2535 and 2616 were visible); moved up by 25 they read it with 0.99 to 1.0 confidence.
        "left_enemy_princess" to floatArrayOf(65f, 79f, 130f, 107f),
        "right_enemy_princess" to floatArrayOf(245f, 79f, 310f, 107f),
        "left_ally_princess" to floatArrayOf(65f, 400f, 130f, 430f),
        "right_ally_princess" to floatArrayOf(245f, 400f, 310f, 430f),
        "enemy_king" to floatArrayOf(147f, 37f, 221f, 64f),
        "ally_king" to floatArrayOf(147f, 488f, 221f, 515f)
    )
    private val towerTiles = mapOf(
        "left_enemy_princess" to intArrayOf(2, 24, 4, 26),
        "right_enemy_princess" to intArrayOf(13, 24, 15, 26),
        "left_ally_princess" to intArrayOf(2, 5, 4, 7),
        "right_ally_princess" to intArrayOf(13, 5, 15, 7),
        "enemy_king" to intArrayOf(7, 27, 10, 30),
        "ally_king" to intArrayOf(7, 1, 10, 4)
    )

    private val opponent = CrOpponent(data)
    private val unitTracker = CrUnitTracker(data)

    init {
        CrCardBank.start(ctx, data) { rgb, w, h -> embedCard(rgb, w, h) }
    }

    /** The embedding of one card picture (RGB, w x h), the same way hand cards are embedded. */
    fun embedCard(rgb: ByteArray, w: Int, h: Int): FloatArray? {
        val mh = cardModel.inH
        val mw = cardModel.inW
        val r = CrImg.resize(rgb, w, h, mw, mh)
        val (emb, shape) = cardModel.run(r, 1, mh, mw)
        val dim = shape[1].toInt()
        return if (emb.size >= dim) emb.copyOf(dim) else null
    }

    // Memory of the battle so far.
    private var lastCards: Array<String?> = arrayOfNulls(5)
    private val seen = LinkedHashSet<String>()
    private val hp = HashMap<String, Float>()
    private val hpPending = HashMap<String, Float>()
    private val unseenSince = HashMap<String, Long>()
    private var lastTimer = -1
    private var lastOvertime = false
    /** The bot sets this after it plays a card: until then a slot keeps its old name only if it still looks like it. */
    @Volatile var holdBlockedUntil = 0L
    private val stickyStart = LongArray(5)

    fun reset() {
        stickyStart.fill(0L)
        lastCards = arrayOfNulls(5)
        seen.clear()
        hp.clear()
        hpPending.clear()
        unseenSince.clear()
        hpSeen.clear()
        hpDy.clear()
        hpMiss.clear()
        cardEmb = null
        lastTimer = -1
        lastOvertime = false
        opponent.reset()
        unitTracker.reset()
    }

    /** Cards seen in hand so far this battle: the deck, once all 8 have shown up. */
    fun deckSeen(): Set<String> = seen

    private class Crop(val bytes: ByteArray, val w: Int, val h: Int)

    private fun crop(px: IntArray, w: Int, h: Int, ref: FloatArray, rect: FloatArray): Crop {
        val cw = Math.round(ref[2] - ref[0])
        val ch = Math.round(ref[3] - ref[1])
        return Crop(CrImg.sample(px, w, h, rect[0], rect[1], rect[2], rect[3], cw, ch), cw, ch)
    }

    /** Reads the text of each crop with a digit (CTC) model: (text, confidence). */
    private fun readText(model: CrModel, crops: List<Crop>, chars: String): List<Pair<String, Float>> {
        val n = crops.size
        val ch = model.inH
        val cw = model.inW
        val batch = ByteArray(n * ch * cw * 3)
        for (i in 0 until n) {
            val c = crops[i]
            for (y in 0 until Math.min(c.h, ch)) {
                System.arraycopy(c.bytes, y * c.w * 3, batch, ((i * ch + y) * cw) * 3, Math.min(c.w, cw) * 3)
            }
        }
        val (probs, shape) = model.run(batch, n, ch, cw)
        val steps = shape[1].toInt()
        val classes = shape[2].toInt()
        val out = ArrayList<Pair<String, Float>>()
        for (i in 0 until n) {
            val off = i * steps * classes
            val sb = StringBuilder()
            var prev = 0
            var conf = 1f
            var run = 0f
            for (t in 0 until steps) {
                var best = 0
                var bp = probs[off + t * classes]
                for (c in 1 until classes) {
                    val v = probs[off + t * classes + c]
                    if (v > bp) {
                        bp = v
                        best = c
                    }
                }
                if (best != prev) {
                    if (prev != 0) conf = Math.min(conf, run)
                    run = 0f
                    if (best != 0) sb.append(chars[best - 1])
                }
                if (best != 0) run = Math.max(run, bp)
                prev = best
            }
            if (prev != 0) conf = Math.min(conf, run)
            out.add(Pair(sb.toString(), conf))
        }
        return out
    }

    private fun number(r: Pair<String, Float>): Int? =
        if (r.first.isNotEmpty() && r.second >= 0.8f) r.first.toIntOrNull() else null

    private val timerRegex = Regex("(\\+?)(\\d):([0-5]\\d)")

    private fun isPinkOrPale(r: Int, g: Int, b: Int): Boolean {
        val pink = r > 140 && b > 150 && g < 150 && r - g > 50
        val pale = r > 220 && b > 220 && g > 160 && g < 242
        return pink || pale
    }

    /** For each column of the elixir bar crop: mostly the pink fill? */
    private fun pinkColumns(c: Crop): BooleanArray {
        val cols = BooleanArray(c.w)
        for (x in 0 until c.w) {
            var n = 0
            for (y in 0 until c.h) {
                val o = (y * c.w + x) * 3
                if (isPinkOrPale(c.bytes[o].toInt() and 255, c.bytes[o + 1].toInt() and 255, c.bytes[o + 2].toInt() and 255)) n++
            }
            cols[x] = n.toFloat() / c.h > 0.5f
        }
        return cols
    }

    private fun elixirFromBar(pink: BooleanArray): Int {
        val probe = 25
        if (pink.size <= probe || !pink[probe]) return 0
        var end = probe
        for (x in probe + 1 until pink.size) {
            if (x - end > 4) break
            if (pink[x]) end = x
        }
        val e = (end + 1 - 4) / 24.3f + 0.1f
        return e.toInt().coerceIn(0, 10)
    }

    private fun barShare(c: Crop, enemy: Boolean): Float {
        var n = 0
        for (i in 0 until c.w * c.h) {
            val r = c.bytes[i * 3].toInt() and 255
            val g = c.bytes[i * 3 + 1].toInt() and 255
            val b = c.bytes[i * 3 + 2].toInt() and 255
            val hit = if (enemy) (r > 170 && g < 110 && b > 60 && b < 170 && r - b > 60)
            else (b > 190 && r < 130 && g > 110 && b - r > 90)
            if (hit) n++
        }
        return n.toFloat() / (c.w * c.h)
    }

    private var pixelBuffer = IntArray(0)

    /** Towers whose number was read at least once in this battle (the number is always shown while a tower stands). */
    private val hpSeen = HashSet<String>()
    private val hpDy = HashMap<String, Float>()
    private val hpMiss = HashMap<String, Int>()
    private val HP_OFFSETS = floatArrayOf(0f, -12f, -6f, 6f, 12f)

    // The five card pictures rarely change: the card model runs again only when one of them looks different.
    private var cardSigs: Array<IntArray>? = null
    private var cardEmb: FloatArray? = null
    private var cardDim = 0
    private var cardFrames = 0

    private fun cardSig(c: Crop): IntArray {
        val g = 6
        val out = IntArray(g * g)
        for (gy in 0 until g) for (gx in 0 until g) {
            val x0 = gx * c.w / g
            val x1 = Math.max(x0 + 1, (gx + 1) * c.w / g)
            val y0 = gy * c.h / g
            val y1 = Math.max(y0 + 1, (gy + 1) * c.h / g)
            var s = 0
            var n = 0
            var y = y0
            while (y < y1) {
                var x = x0
                while (x < x1) {
                    val o = (y * c.w + x) * 3
                    s += (c.bytes[o].toInt() and 255) + (c.bytes[o + 1].toInt() and 255) + (c.bytes[o + 2].toInt() and 255)
                    n++
                    x += 2
                }
                y += 2
            }
            out[gy * g + gx] = if (n == 0) 0 else s / (3 * n)
        }
        return out
    }

    private fun sigClose(a: IntArray, b: IntArray): Boolean {
        var d = 0
        for (i in a.indices) d += Math.abs(a[i] - b[i])
        return d.toFloat() / a.size < 3f
    }

    private var lastTimerOkAt = 0L
    /** Last raw timer reading and its confidence, saved by the recorder for diagnosis. */
    @Volatile var timerDebug = ""

    @Synchronized
    fun read(frame: Bitmap, replay: Boolean = false): CrState {
        val w = frame.width
        val h = frame.height
        // One big buffer reused for every frame (about 10 MB per read otherwise), so the bot reads faster and the GC stays quiet.
        if (pixelBuffer.size != w * h) pixelBuffer = IntArray(w * h)
        val px = pixelBuffer
        frame.getPixels(px, 0, w, 0, 0, w, h)
        val now = System.currentTimeMillis()

        // --- Is it a battle? The timer shows a time for sure and the elixir bar is there.
        val timerRead = readText(timerModel, listOf(crop(px, w, h, timerBox, CrGeo.top(timerBox, w, h))), "0123456789:+")[0]
        val m = timerRegex.matchEntire(timerRead.first)
        val numCrop = crop(px, w, h, elixirNumber, CrGeo.bottom(elixirNumber, w, h))
        val elixirNum = number(readText(elixirModel, listOf(numCrop), "0123456789")[0])
        val barCrop = crop(px, w, h, elixirBar, CrGeo.bottom(elixirBar, w, h))
        val pink = pinkColumns(barCrop)
        val barShows = pink.any { it }
        val handVisible = elixirNum != null || barShows
        timerDebug = "${timerRead.first} ${timerRead.second}"
        val timerOk = m != null && timerRead.second >= 0.95f
        if (timerOk && (handVisible || replay)) lastTimerOkAt = now
        // One doubtful timer reading must not end the battle: stay in it while the elixir bar and number are shown.
        val inBattle = (timerOk && (handVisible || replay)) ||
            (barShows && elixirNum != null && now - lastTimerOkAt < 15_000L)
        if (!inBattle) {
            return CrState(false, 0, lastTimer, lastOvertime, listOf(null, null, null, null), listOf("", "", "", ""), null, BooleanArray(4), HashMap(hp), emptyList(), emptyList())
        }
        if (m != null && timerOk) {
            val newOvertime = m.groupValues[1].isNotEmpty()
            val newTimer = m.groupValues[2].toInt() * 60 + m.groupValues[3].toInt()
            // A fresh battle can start without a visible non-battle frame between matches.
            // Do not let the previous deck's eight-card restriction poison the next deck.
            if (!newOvertime && lastTimer >= 0 && newTimer >= 120 && newTimer > lastTimer + 15) reset()
            lastOvertime = newOvertime
            lastTimer = newTimer
        }
        val elixir = if (!handVisible) -1 else if (elixirNum != null && elixirNum <= 10) elixirNum else elixirFromBar(pink)

        // --- Cards: the next card, then the four in hand.
        val cardRefs = ArrayList<FloatArray>()
        cardRefs.add(nextBox)
        for (b in handBoxes) cardRefs.add(b)
        val cardCrops = cardRefs.map { crop(px, w, h, it, CrGeo.bottom(it, w, h)) }
        val mh = cardModel.inH
        val mw = cardModel.inW
        val sigs = Array(5) { cardSig(cardCrops[it]) }
        val oldSigs = cardSigs
        var emb: FloatArray? = cardEmb
        var dim = cardDim
        val same = oldSigs != null && emb != null && cardFrames < 10 && (0 until 5).all { sigClose(sigs[it], oldSigs[it]) }
        if (same) {
            cardFrames++
        } else {
            val batch = ByteArray(5 * mh * mw * 3)
            for (i in 0 until 5) {
                val c = cardCrops[i]
                val r = CrImg.resize(c.bytes, c.w, c.h, mw, mh)
                System.arraycopy(r, 0, batch, i * mh * mw * 3, r.size)
            }
            val res = cardModel.run(batch, 5, mh, mw)
            dim = res.second[1].toInt()
            var out = res.first
            if (out.size < 5 * dim) {
                // The batch came back short: embed the five cards one by one instead of failing every frame.
                val all = FloatArray(5 * dim)
                for (i in 0 until 5) {
                    val one = ByteArray(mh * mw * 3)
                    System.arraycopy(batch, i * mh * mw * 3, one, 0, one.size)
                    val r1 = cardModel.run(one, 1, mh, mw)
                    System.arraycopy(r1.first, 0, all, i * dim, Math.min(dim, r1.first.size))
                }
                out = all
            }
            emb = out
            cardEmb = emb
            cardDim = dim
            cardSigs = sigs
            cardFrames = 0
        }
        val names = assignCards(emb!!, dim)
        val hand = ArrayList<CrCard?>()
        val handArt = ArrayList<String>()
        val ready = BooleanArray(4)
        for (i in 1..4) {
            val art = names[i]
            handArt.add(art ?: "")
            hand.add(if (art == null) null else data.cardOfArt(art))
            ready[i - 1] = art != null && isColoured(cardCrops[i])
        }
        val next = if (names[0] == null) null else data.cardOfArt(names[0]!!)

        // --- Tower HP.
        val tNames = towerBoxes.keys.toList()
        val tCrops = tNames.map { crop(px, w, h, towerBoxes[it]!!, CrGeo.arena(towerBoxes[it]!!, w, h)) }
        // Where the number sits above/inside a tower depends on the tower skin and the arena: measured on this phone it is
        // 12 to 16 reference pixels higher with some skins. So each tower is read at several heights until one gives a
        // clear number; that height is remembered per tower (and searched again after a long time without a clear number).
        val candCrops = ArrayList<Crop>()
        val candOwner = ArrayList<Int>()
        val candDy = ArrayList<Float>()
        for (i in tNames.indices) {
            val nm = tNames[i]
            val b = towerBoxes[nm]!!
            val known = hpDy[nm]
            val dys = if (known != null) floatArrayOf(known) else HP_OFFSETS
            for (dy in dys) {
                val bb = floatArrayOf(b[0], b[1] + dy, b[2], b[3] + dy)
                candCrops.add(crop(px, w, h, bb, CrGeo.arena(bb, w, h)))
                candOwner.add(i)
                candDy.add(dy)
            }
        }
        val candReads = readText(hpModel, candCrops, "0123456789")
        val hpReads = ArrayList<Pair<String, Float>>()
        for (i in tNames.indices) {
            val nm = tNames[i]
            var best: Pair<String, Float>? = null
            var bestDy = 0f
            var bestValid = false
            for (k in candReads.indices) {
                if (candOwner[k] != i) continue
                val r = candReads[k]
                val valid = r.first.length in 3..4 && r.second >= 0.8f
                val better = when {
                    best == null -> true
                    valid && !bestValid -> true
                    valid == bestValid && r.first.isNotEmpty() && (best.first.isEmpty() || r.second > best.second) -> true
                    else -> false
                }
                if (better) {
                    best = r
                    bestDy = candDy[k]
                    bestValid = valid
                }
            }
            if (bestValid) {
                hpDy[nm] = bestDy
                hpMiss[nm] = 0
            } else {
                val m = (hpMiss[nm] ?: 0) + 1
                hpMiss[nm] = m
                if (m >= 25) { hpDy.remove(nm); hpMiss[nm] = 0 }
            }
            hpReads.add(best ?: Pair("", 1f))
        }
        for (i in tNames.indices) {
            val name = tNames[i]
            val princess = name.endsWith("princess")
            val enemy = name.startsWith("enemy") || name.contains("enemy")
            val last = hp[name] ?: -1f
            if (princess && last == 0f) continue
            val reading = number(hpReads[i])
            val share = barShare(tCrops[i], enemy)
            val bar = share >= 0.03f
            // Measured on a 1080 x 2408 phone: a standing own princess tower shows only 0.007 to 0.08 of blue here (its
            // number is hidden while it is undamaged), a destroyed one 0.0. The old 0.03 limit could declare a living
            // tower destroyed, which made the bot think it was losing; for own princess towers a trace is enough.
            val padSeen = share >= (if (princess && !enemy) 0.004f else 0.03f)
            if (reading != null && (princess || bar)) {
                val v = reading.toFloat()
                unseenSince.remove(name)
                if (princess) hpSeen.add(name)
                // A number that falls from 4 digits to 3 far below the last reading is almost always a misread digit
                // (measured: 2892 read as 282), not a real hit; real losses reach three digits only close to 1000.
                val suspicious = last >= 1000f && v < 1000f && last - v > 600f
                if (last < 0f) {
                    hp[name] = v
                } else if (v < last && !suspicious) {
                    if (hpPending[name] == v) {
                        hp[name] = v
                        hpPending.remove(name)
                    } else hpPending[name] = v
                }
            } else if (princess) {
                // The number is always shown while a tower stands (even at full hit points). A tower whose number was read
                // before and whose number area is now completely empty has fallen: the old colour test could not see that
                // for the enemy towers (the red lane stays), so the bot never noticed a destroyed enemy tower. A number
                // that is only unsure (low confidence) still counts as a standing tower.
                val textPresent = hpReads[i].first.isNotEmpty()
                val known = name in hpSeen
                val gone = if (known) !textPresent else !padSeen
                if (!gone) unseenSince.remove(name)
                else {
                    val since = unseenSince.getOrPut(name) { now }
                    if (now - since >= (if (known) 3000L else 2000L)) hp[name] = 0f
                }
            }
        }

        // --- Units: the arena as the model's 368 x 489 picture.
        val view = floatArrayOf(0f, 33f, 368f, 522f)
        val vr = CrGeo.arena(view, w, h)
        val vb = CrImg.sample(px, w, h, vr[0], vr[1], vr[2], vr[3], 368, 489)
        val (probs, ushape) = unitModel.run(vb, 1, 489, 368)
        val channels = ushape[1].toInt()
        val scored = decodeUnits(probs, channels)
        val allyUnits = HashSet<Int>()
        for (u in data.units.indices) {
            for (cn in seen) {
                val card = data.cards[cn] ?: continue
                if (data.units[u].name in card.units) {
                    allyUnits.add(u)
                    break
                }
            }
        }
        val tracked = unitTracker.update(scored.first, scored.second, System.nanoTime() / 1e9, opponent, allyUnits)
        // What this frame shows of their deck names their units from the next frame on.
        opponent.update(unitTracker.tracks)
        val allies = tracked.first
        val enemies = tracked.second
        val towers = HashMap<String, Float>()
        for (n in tNames) towers[n] = hp[n] ?: -1f
        val fav = opponent.favour()
        val favIdx = HashSet<Int>()
        for (u in data.units.indices) if (data.units[u].name in fav.first) favIdx.add(u)
        val infos = ArrayList<CrTrackInfo>()
        for (t in unitTracker.tracks) {
            val u = if (t.ally) t.bestUnit(0, allyUnits, 0.0) else t.bestUnit(1, favIdx, fav.second.toDouble())
            infos.add(CrTrackInfo(t.id, data.units[u].name, t.ally, t.x, t.y, t.startX, t.startY, t.born, t.hits, t.vx, t.vy))
        }
        return CrState(true, elixir, lastTimer, lastOvertime, hand, handArt, next, ready, towers, allies, enemies, opponent.cards, seen.toList(), infos, handVisible)
    }

    /** The bot just played [card] at tile (tx, ty): units of ours that appear there are named from the card, not guessed. */
    fun notePlay(card: CrCard, tx: Int, ty: Int) {
        val idx = ArrayList<Int>()
        for (n in card.units) { val i = data.units.indexOfFirst { it.name == n }; if (i >= 0) idx.add(i) }
        unitTracker.notePlay(idx, tx, ty, System.nanoTime() / 1e9)
    }

    private fun isColoured(c: Crop): Boolean {
        val x0 = (0.2f * c.w).toInt()
        val x1 = (0.8f * c.w).toInt()
        val y0 = (0.1f * c.h).toInt()
        val y1 = (0.7f * c.h).toInt()
        var sum = 0.0
        var n = 0
        for (y in y0 until y1) for (x in x0 until x1) {
            val o = (y * c.w + x) * 3
            val r = (c.bytes[o].toInt() and 255).toDouble()
            val g = (c.bytes[o + 1].toInt() and 255).toDouble()
            val b = (c.bytes[o + 2].toInt() and 255).toDouble()
            val mean = (r + g + b) / 3.0
            val v = ((r - mean) * (r - mean) + (g - mean) * (g - mean) + (b - mean) * (b - mean)) / 3.0
            sum += Math.sqrt(v)
            n++
        }
        return n > 0 && sum / n > 5.0
    }

    /** The art name of each of the 5 card positions (null: blank or unsure), every card at most once. */
    private fun assignCards(emb: FloatArray, dim: Int): Array<String?> {
        val (names, vecs) = data.snapshot()
        val restrict = seen.size >= 8
        val keys = ArrayList<String>()      // card key per art
        val artIdx = ArrayList<Int>()
        for (a in names.indices) {
            val key = names[a].removeSuffix("_ev1")
            if (restrict && key != "blank" && key !in seen) continue
            keys.add(key)
            artIdx.add(a)
        }
        class Cand(val pos: Int, val key: String, val art: String, val sim: Float)
        val cands = ArrayList<Cand>()
        for (pos in 0 until 5) {
            val best = HashMap<String, Cand>()
            for (j in artIdx.indices) {
                val v = vecs[artIdx[j]]
                var sim = 0f
                for (d in 0 until dim) sim += emb[pos * dim + d] * v[d]
                val key = keys[j]
                var bonus = 0f
                val l0 = lastCards[0]
                if (pos == 0) {
                    if (lastCards[0] == key) bonus = 0.025f
                } else if (lastCards[pos] == key || l0 == key) bonus = 0.025f
                val cur = best[key]
                if (cur == null || sim + bonus > cur.sim) best[key] = Cand(pos, key, names[artIdx[j]], sim + bonus)
            }
            // If the remembered deck gives no convincing match in this slot, reopen the
            // full catalogue instead of permanently forcing a stale/misread eight-card deck.
            if (restrict && (best.values.maxOfOrNull { it.sim } ?: 0f) < 0.66f) {
                for (a in names.indices) {
                    val key = names[a].removeSuffix("_ev1")
                    if (key == "blank" || key in seen) continue
                    val v = vecs[a]
                    var sim = 0f
                    for (d in 0 until dim) sim += emb[pos * dim + d] * v[d]
                    val cur = best[key]
                    if (cur == null || sim > cur.sim) best[key] = Cand(pos, key, names[a], sim)
                }
            }
            cands.addAll(best.values)
        }
        cands.sortByDescending { it.sim }
        val out = arrayOfNulls<String>(5)
        val done = BooleanArray(5)
        val used = HashSet<String>()
        for (c in cands) {
            if (done[c.pos]) continue
            if (c.key != "blank" && c.key in used) continue
            done[c.pos] = true
            // Prefer an unknown slot over confidently inventing a card from a weak match.
            if (c.key == "blank" || c.sim < 0.60f) {
                out[c.pos] = null
            } else {
                out[c.pos] = c.art
                used.add(c.key)
                if (c.sim >= 0.7f) seen.add(c.key)
            }
        }
        // A card that was read confidently a moment ago and is still the closest match (even a weak one, e.g. in a
        // blurred or sliding frame) keeps its name for up to 2.5 s, unless we have just played from the hand.
        val nowMs = System.currentTimeMillis()
        for (pos in 1 until 5) {
            if (out[pos] != null) {
                stickyStart[pos] = 0L
                continue
            }
            if (nowMs < holdBlockedUntil || CrMode.learning) continue
            val lastKey = lastCards[pos] ?: continue
            if (lastKey in used) continue
            val mine = cands.firstOrNull { it.pos == pos && it.key == lastKey } ?: continue
            val top = cands.firstOrNull { it.pos == pos } ?: continue
            if (mine.sim < 0.36f || mine.sim < top.sim - 0.05f) continue
            if (stickyStart[pos] == 0L) stickyStart[pos] = nowMs
            if (nowMs - stickyStart[pos] > 2500L) continue
            out[pos] = mine.art
            used.add(lastKey)
        }
        val unk = StringBuilder()
        for (pos in 1 until 5) {
            if (out[pos] != null) continue
            val top = cands.filter { it.pos == pos }.take(3)
            if (top.isEmpty() || top[0].key == "blank") continue
            if (unk.isNotEmpty()) unk.append(" / ")
            unk.append("خانه ").append(pos).append(": ")
            unk.append(top.joinToString(",") { it.key + " " + "%.2f".format(it.sim) })
        }
        unknownNote = unk.toString()
        val nl = arrayOfNulls<String>(5)
        for (i in 0 until 5) nl[i] = out[i]?.removeSuffix("_ev1")
        lastCards = nl
        return out
    }

    private val jumps = setOf("dark_prince", "hog", "hog_rider", "prince", "ram_rider", "royal_hog")
    private val bridgeCols = setOf(2, 3, 4, 13, 14, 15)

    private fun blockedByTowers(u: CrUnit): Boolean {
        if (u.name == "bomb" || u.name == "phoenix_egg") return false
        return u.ground || u.building
    }

    /** One side's probabilities renamed in favour of some units (see UnitDetector._name_from). */
    private fun nameSide(probs: FloatArray, nUnits: Int, plane: Int, side: Int, fav: IntArray, others: Float) {
        val src = FloatArray(nUnits * plane)
        for (u in 0 until nUnits) for (cell in 0 until plane) src[u * plane + cell] = probs[(2 * u + side) * plane + cell]
        val isFav = BooleanArray(nUnits)
        for (f in fav) isFav[f] = true
        val named = FloatArray(nUnits * plane)
        for (f in fav) for (cell in 0 until plane) named[f * plane + cell] = src[f * plane + cell]
        for (cell in 0 until plane) {
            var maxAll = 0f
            for (u in 0 until nUnits) if (src[u * plane + cell] > maxAll) maxAll = src[u * plane + cell]
            var best = -1
            var bw = -1f
            if (others > 0f) {
                for (u in 0 until nUnits) {
                    val v = src[u * plane + cell] * (if (isFav[u]) 1f else others)
                    if (v > bw) {
                        bw = v
                        best = u
                    }
                }
            } else {
                for (f in fav) {
                    val v = src[f * plane + cell]
                    if (v > bw) {
                        bw = v
                        best = f
                    }
                }
            }
            if (best >= 0) named[best * plane + cell] = Math.max(src[best * plane + cell], maxAll)
        }
        for (u in 0 until nUnits) for (cell in 0 until plane) probs[(2 * u + side) * plane + cell] = named[u * plane + cell]
    }

    /** The detections of this frame: (allies, enemies), each with the raw scores of every unit on its tile. */
    private fun decodeUnits(probs: FloatArray, channels: Int): Pair<List<CrScoredDet>, List<CrScoredDet>> {
        val rows = 32
        val cols = 18
        val plane = rows * cols
        val units = data.units
        val nUnits = Math.min(channels / 2, units.size)
        // Cleared where the unit cannot be: on a standing tower's tiles, in the river off the bridges.
        for (name in towerTiles.keys) {
            if ((hp[name] ?: -1f) == 0f) continue
            val t = towerTiles[name]!!
            for (u in 0 until nUnits) {
                if (!blockedByTowers(units[u])) continue
                for (side in 0..1) {
                    val base = (2 * u + side) * plane
                    for (y in t[1]..t[3]) {
                        val r = rows - 1 - y
                        for (x in t[0]..t[2]) probs[base + r * cols + x] = 0f
                    }
                }
            }
        }
        for (u in 0 until nUnits) {
            if (!blockedByTowers(units[u]) || units[u].name in jumps) continue
            for (side in 0..1) {
                val base = (2 * u + side) * plane
                for (y in 15..16) {
                    val r = rows - 1 - y
                    for (x in 0 until cols) if (x !in bridgeCols) probs[base + r * cols + x] = 0f
                }
            }
        }
        val raw = probs.copyOf()
        // Our own units can only be from our deck: name them from it, once enough of the deck has been seen.
        if (seen.size >= 3) {
            val deckUnits = ArrayList<Int>()
            for (u in 0 until nUnits) {
                for (cn in seen) {
                    val card = data.cards[cn] ?: continue
                    if (units[u].name in card.units) {
                        deckUnits.add(u)
                        break
                    }
                }
            }
            if (deckUnits.isNotEmpty()) nameSide(probs, nUnits, plane, 0, deckUnits.toIntArray(), 0f)
        }
        // The opponent's units are named in favour of the cards of theirs seen so far.
        val fav = opponent.favour()
        val known = ArrayList<Int>()
        for (u in 0 until nUnits) if (units[u].name in fav.first) known.add(u)
        if (known.isNotEmpty()) nameSide(probs, nUnits, plane, 1, known.toIntArray(), fav.second)

        val allies = ArrayList<CrScoredDet>()
        val enemies = ArrayList<CrScoredDet>()
        for (c in 0 until nUnits * 2) {
            val base = c * plane
            for (r in 0 until rows) for (col in 0 until cols) {
                val p = probs[base + r * cols + col]
                // Enemy units are read less surely than ours (the opponent's cards are unknown), so they pass at a lower bar.
                if (p < (if (c % 2 == 1) 0.28f else 0.4f)) continue
                var peak = true
                if (p < 0.7f) {
                    var dr = -1
                    while (dr <= 1 && peak) {
                        var dc = -1
                        while (dc <= 1) {
                            val rr = r + dr
                            val cc = col + dc
                            if ((dr != 0 || dc != 0) && rr in 0 until rows && cc in 0 until cols && probs[base + rr * cols + cc] > p) {
                                peak = false
                                break
                            }
                            dc++
                        }
                        dr++
                    }
                }
                if (!peak) continue
                // The gift boxes at both ends of the river (holiday arena) are read as units; nothing real stays there.
                if ((col == 0 || col == cols - 1) && rows - 1 - r in 15..17) continue
                val cell = r * cols + col
                val scores = Array(2) { s -> FloatArray(nUnits) { u -> raw[(2 * u + s) * plane + cell] } }
                val det = CrScoredDet(c / 2, col, rows - 1 - r, p, scores)
                if (c % 2 == 0) allies.add(det) else enemies.add(det)
            }
        }
        return Pair(allies, enemies)
    }
}
