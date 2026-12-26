package com.aiplayer.companion

import android.content.Context
import org.json.JSONObject

class SimSpawn(val n: Int, val unit: String, val interval: Float)

class SimStats(
    val hp: Float, val dmg: Float, val hs: Float, val fh: Float, val spd: Float, val rng: Float, val sight: Float,
    val fly: Boolean, val bld: Boolean, val air: Boolean, val gnd: Boolean, val onlyB: Boolean,
    val area: Float, val life: Float, val deploy: Float, val sp: SimSpawn?
)

class SimCard(val cost: Int, val type: String, val summons: List<Pair<String, Int>>, val spellDmg: Float, val spellR: Float, val towerPct: Float)

/**
 * The tactical brain: before it plays a card, it plays the next 8 seconds in its head. Every enemy unit and every
 * unit of ours on the field, the towers, and the card in question are moved and fought with the real stats of the
 * game (hit points, damage, speed, range, who a unit can hit, splash, spawns). The same 8 seconds are also played
 * without the card. The card and place with the best gain, in elixir, win; if nothing gains enough, it waits.
 */
class CrBrain(ctx: Context) {
    private val units = HashMap<String, SimStats>()
    private val cards = HashMap<String, SimCard>()
    private val value = HashMap<String, Float>()

    /** Which cards bring a unit onto the field (a taught card name such as "hog_rider" or "balloon" is matched with its units). */
    private val unitCards = HashMap<String, ArrayList<String>>()

    @Volatile var lastExplain: String = ""
        private set

    /** The numbers that steer the decisions; the night learning (self-play) improves them. */
    @Volatile var tune: BrainTune = BrainTune.load(ctx)

    // The live bot picks up new numbers from the night learning without a restart (checked every 30 seconds).
    private val appCtx: Context = ctx.applicationContext
    @Volatile var autoReloadTune = true

    /** Offline self-play: a shorter look ahead and fewer places per card, so one match takes a few seconds instead of fifteen. */
    @Volatile var fastMode = false
    private var tuneCheckedAt = 0L
    private var tuneStamp = BrainTune.stamp(ctx)

    private fun maybeReloadTune() {
        if (!autoReloadTune) return
        val now = System.currentTimeMillis()
        if (now - tuneCheckedAt < 30_000L) return
        tuneCheckedAt = now
        val stamp = BrainTune.stamp(appCtx)
        if (stamp != tuneStamp) {
            tuneStamp = stamp
            tune = BrainTune.load(appCtx)
        }
    }

    init {
        val uo = JSONObject(ctx.assets.open("crbot/sim_units.json").use { String(it.readBytes(), Charsets.UTF_8) })
        val keys = uo.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            // One bad entry must never take the whole brain down (a null spawn interval did exactly that before).
            try {
                val o = uo.getJSONObject(k)
                val spo = o.optJSONObject("sp")
                val spUnit = spo?.optString("u", "") ?: ""
                val spInterval = spo?.optDouble("i", 0.0) ?: 0.0
                val sp = if (spo == null || spUnit.isEmpty() || spInterval.isNaN() || spInterval <= 0.0) null
                else SimSpawn(spo.optInt("n", 1), spUnit, spInterval.toFloat())
                units[k] = SimStats(
                    o.getDouble("hp").toFloat(), o.getDouble("dmg").toFloat(), o.getDouble("hs").toFloat(), o.getDouble("fh").toFloat(),
                    o.getDouble("spd").toFloat(), o.getDouble("rng").toFloat(), o.getDouble("sight").toFloat(),
                    o.getBoolean("fly"), o.getBoolean("bld"), o.getBoolean("air"), o.getBoolean("gnd"), o.getBoolean("onlyB"),
                    o.getDouble("area").toFloat(), o.getDouble("life").toFloat(), o.getDouble("deploy").toFloat(), sp
                )
            } catch (_: Throwable) {
            }
        }
        val co = JSONObject(ctx.assets.open("crbot/sim_cards.json").use { String(it.readBytes(), Charsets.UTF_8) })
        val ck = co.keys()
        while (ck.hasNext()) {
            val k = ck.next()
            try {
            val o = co.getJSONObject(k)
            val sa = o.getJSONArray("summons")
            val list = ArrayList<Pair<String, Int>>()
            var total = 0
            for (i in 0 until sa.length()) {
                val s = sa.getJSONObject(i)
                list.add(Pair(s.optString("u", ""), s.getInt("n")))
                total += s.getInt("n")
            }
            val spo = o.optJSONObject("spell")
            val cost = o.getInt("cost")
            cards[k] = SimCard(
                cost, o.getString("type"), list,
                spo?.optDouble("dmg", 0.0)?.toFloat() ?: 0f, spo?.optDouble("r", 0.0)?.toFloat() ?: 0f, spo?.optDouble("tower", 100.0)?.toFloat() ?: 100f
            )
            for (s in list) if (s.first.isNotEmpty()) unitCards.getOrPut(s.first) { ArrayList() }.add(k)
            if (total > 0) for (s in list) {
                val v = cost.toFloat() / total
                val cur = value[s.first]
                if (s.first.isNotEmpty() && (cur == null || v < cur)) value[s.first] = v
            }
            } catch (_: Throwable) {
            }
        }
    }

    // ---- Read-only access for the deck plan ----

    fun unitStats(name: String): SimStats? = units[name]

    /** Elixir worth of one unit of this kind (card cost / number of units it brings). */
    fun unitValue(name: String): Float = valueOf(name)

    fun cardInfo(name: String): SimCard? = cards[name]

    /** The match level estimated from the tower readings (used to scale unit hit points and spell damage). */
    fun matchLevel(st: CrState): Float = levelOf(st)

    // ---- The simulated world ----

    private class E(
        val side: Int, val name: String, val st: SimStats, var x: Float, var y: Float,
        var hp: Float, val maxHp: Float, val value: Float, val dmg: Float
    ) {
        var cd = 0f
        var deploy = 0f
        var life = 0f
        var spawnT = 0f
        var tower = false
        var princess = false
        val startHp = hp
        val alive: Boolean get() = hp > 0f
    }

    private fun valueOf(name: String): Float = value[name] ?: 0.35f

    private fun makeUnit(side: Int, name: String, x: Float, y: Float, m: Float, deploy: Float): E? {
        val s = units[name] ?: return null
        val hp = Math.max(s.hp * m, 1f)
        val e = E(side, name, s, x, y, hp, hp, valueOf(name), s.dmg * m)
        e.deploy = deploy
        e.life = s.life
        return e
    }

    private fun makeTower(side: Int, x: Float, y: Float, hp: Float, princess: Boolean, m: Float): E {
        val st = SimStats(hp, 50f, if (princess) 0.8f else 1.0f, 0.5f, 0f, if (princess) 7.5f else 7.0f, if (princess) 7.5f else 7.0f,
            false, true, true, true, false, 0f, 0f, 0f, null)
        val e = E(side, if (princess) "princess" else "king", st, x, y, hp, hp, 0f, 50f * m)
        e.tower = true
        e.princess = princess
        return e
    }

    /** The field as it is now: towers, every enemy unit and every unit of ours. */
    private fun buildWorld(st: CrState, m: Float): ArrayList<E> {
        val w = ArrayList<E>()
        val full = 1400f * m
        fun hp(name: String, default: Float): Float {
            val v = st.towers[name] ?: -1f
            return if (v < 0f) default else v
        }
        val lap = hp("left_ally_princess", full)
        val rap = hp("right_ally_princess", full)
        val lep = hp("left_enemy_princess", full)
        val rep = hp("right_enemy_princess", full)
        if (lap > 0f) w.add(makeTower(0, 3.5f, 6.5f, lap, true, m))
        if (rap > 0f) w.add(makeTower(0, 14.5f, 6.5f, rap, true, m))
        w.add(makeTower(0, 9f, 2.5f, hp("ally_king", 2400f * m), false, m))
        if (lep > 0f) w.add(makeTower(1, 3.5f, 25.5f, lep, true, m))
        if (rep > 0f) w.add(makeTower(1, 14.5f, 25.5f, rep, true, m))
        w.add(makeTower(1, 9f, 29.5f, hp("enemy_king", 2400f * m), false, m))
        for (a in st.allies) makeUnit(0, a.unit.name, a.tx + 0.5f, a.ty + 0.5f, m, 0f)?.let { w.add(it) }
        for (e in st.enemies) makeUnit(1, e.unit.name, e.tx + 0.5f, e.ty + 0.5f, m, 0f)?.let { w.add(it) }
        return w
    }

    private fun copy(w: List<E>): ArrayList<E> {
        val out = ArrayList<E>(w.size + 8)
        for (e in w) {
            val c = E(e.side, e.name, e.st, e.x, e.y, e.hp, e.maxHp, e.value, e.dmg)
            c.cd = e.cd
            c.deploy = e.deploy
            c.life = e.life
            c.spawnT = e.spawnT
            c.tower = e.tower
            c.princess = e.princess
            out.add(c)
        }
        return out
    }

    private fun canHit(a: E, t: E): Boolean {
        if (!t.alive) return false
        if (t.st.fly && !a.st.air) return false
        if (!t.st.fly && !a.st.gnd) return false
        if (a.st.onlyB && !t.st.bld) return false
        return true
    }

    private fun dist(a: E, x: Float, y: Float): Float {
        val dx = a.x - x
        val dy = a.y - y
        return Math.sqrt((dx * dx + dy * dy).toDouble()).toFloat()
    }

    private fun deal(a: E, t: E, w: List<E>, m: Float) {
        val d = a.dmg
        if (a.st.area > 0f) {
            for (o in w) if (o.side != a.side && o.alive && canHit(a, o) && dist(o, t.x, t.y) <= a.st.area) o.hp -= d
        } else t.hp -= d
    }

    private fun step(w: ArrayList<E>, dt: Float, m: Float) {
        val spawned = ArrayList<E>()
        for (e in w) {
            if (!e.alive) continue
            if (e.deploy > 0f) {
                e.deploy -= dt
                continue
            }
            if (e.st.life > 0f) {
                e.life -= dt
                if (e.life <= 0f) {
                    e.hp = 0f
                    continue
                }
            }
            val sp = e.st.sp
            if (sp != null) {
                e.spawnT += dt
                if (e.spawnT >= sp.interval) {
                    e.spawnT = 0f
                    for (i in 0 until sp.n) makeUnit(e.side, sp.unit, e.x + (i - sp.n / 2f) * 0.5f, e.y, m, 0.5f)?.let { spawned.add(it) }
                }
            }
            e.cd -= dt
            // Target: the nearest enemy it can hit within sight, else the tower of its lane.
            var target: E? = null
            var best = e.st.sight
            for (o in w) {
                if (o.side == e.side || !canHit(e, o)) continue
                if (o.tower && e.st.sight < 9f && !e.st.onlyB && dist(e, o.x, o.y) > e.st.sight) continue
                val d = dist(e, o.x, o.y)
                if (d <= best) {
                    best = d
                    target = o
                }
            }
            if (e.tower) {
                // Towers only shoot what is in range.
                if (target != null && best <= e.st.rng + 0.6f && e.cd <= 0f) {
                    deal(e, target, w, m)
                    e.cd = e.st.hs
                }
                continue
            }
            if (target == null) {
                // The tower of its lane (the king when both princess towers are down).
                var bt: E? = null
                var bd = Float.MAX_VALUE
                for (o in w) {
                    if (o.side == e.side || !o.alive || !o.tower) continue
                    if (!canHit(e, o)) continue
                    val lane = if (Math.abs(o.x - e.x) < 6f || !o.princess) 0f else 8f
                    val d = dist(e, o.x, o.y) + lane
                    if (d < bd) {
                        bd = d
                        bt = o
                    }
                }
                target = bt
            }
            val t = target ?: continue
            val d = dist(e, t.x, t.y)
            if (d <= e.st.rng + 0.6f) {
                if (e.cd <= 0f) {
                    deal(e, t, w, m)
                    e.cd = e.st.hs
                }
                continue
            }
            if (e.st.bld || e.st.spd <= 0f) continue
            // Move: ground units cross the river by a bridge.
            var tx = t.x
            var ty = t.y
            if (!e.st.fly) {
                val crossed = if (e.side == 0) e.y >= 16f else e.y <= 15f
                val acrossRiver = if (e.side == 0) t.y > 16f else t.y < 15f
                if (!crossed && acrossRiver) {
                    tx = if (e.x < 9f) 3.5f else 14.5f
                    ty = if (e.side == 0) 16.5f else 14.5f
                }
            }
            val dx = tx - e.x
            val dy = ty - e.y
            val len = Math.sqrt((dx * dx + dy * dy).toDouble()).toFloat()
            if (len > 0.01f) {
                val s = Math.min(e.st.spd * dt, len)
                e.x += dx / len * s
                e.y += dy / len * s
            }
        }
        w.addAll(spawned)
    }

    private fun run(w: ArrayList<E>, seconds: Float, m: Float) {
        val dt = 0.25f
        var t = 0f
        while (t < seconds) {
            step(w, dt, m)
            t += dt
        }
    }

    /** How good the field is for us after the run, in elixir, against how it started. */
    private fun score(w: List<E>): Float {
        var s = 0f
        for (e in w) {
            val lost = Math.max(e.startHp - Math.max(e.hp, 0f), 0f)
            val frac = if (e.maxHp > 0f) lost / e.maxHp else 0f
            val alive = Math.max(e.hp, 0f) / e.maxHp
            if (e.tower) {
                // Damage to the enemy's towers counts less (it would answer), ours counts in full.
                if (e.side == 1) s += 6f * frac * 0.6f else s -= 6f * frac
            } else if (e.side == 1) {
                s += e.value * frac
                s -= 0.6f * e.value * alive * (if (e.y <= 16f) 1f else 0.4f)
            } else {
                s -= e.value * frac
                s += 0.5f * e.value * alive
            }
        }
        return s
    }

    // ---- Deciding ----

    private fun spawnCard(w: ArrayList<E>, name: String, tx: Float, ty: Float, m: Float, side: Int = 0): Boolean {
        val c = cards[name] ?: return false
        var any = false
        if (c.type == "spell" && c.spellDmg > 0f) {
            val dmg = c.spellDmg * m
            if (name == "lightning") {
                // Lightning strikes only the three targets with the most hit points in its circle (towers included).
                // Before, it was simulated like Fireball (every unit in the circle), so a crowd of cheap units, for
                // example next to our own king tower, looked like a great target.
                val inCircle = ArrayList<E>()
                for (o in w) {
                    if (o.side == side || !o.alive) continue
                    if (dist(o, tx, ty) > c.spellR + 0.5f) continue
                    inCircle.add(o)
                }
                inCircle.sortByDescending { it.hp }
                for (k in 0 until Math.min(3, inCircle.size)) {
                    val o = inCircle[k]
                    o.hp -= if (o.tower) dmg * c.towerPct / 100f else dmg
                }
            } else {
                for (o in w) {
                    if (o.side == side || !o.alive) continue
                    if (dist(o, tx, ty) > c.spellR + 0.5f) continue
                    o.hp -= if (o.tower) dmg * c.towerPct / 100f else dmg
                }
            }
            any = true
        }
        // Troops, buildings and spell-like cards that leave units behind (Goblin Barrel, Barbarian Barrel, Heal
        // Spirit). Before, a spell without damage returned here at once, so the Goblin Barrel was never simulated.
        val deployTime = if (c.type == "spell") 0.5f else 1.0f
        for (s in c.summons) {
            if (s.first.isEmpty()) continue
            for (i in 0 until s.second) {
                val ox = (i - (s.second - 1) / 2f) * 0.55f
                val e = makeUnit(side, s.first, tx + ox, ty, m, deployTime)
                if (e != null) {
                    w.add(e)
                    any = true
                }
            }
        }
        return any
    }

    // ---- Counter knowledge ----

    private val fastNames = setOf(
        "hog_rider", "hog", "balloon", "ram_rider", "battle_ram", "royal_hog", "miner", "goblin_drill",
        "wall_breaker", "skeleton_barrel", "bandit", "boss_bandit", "dark_prince", "prince", "royal_ghost"
    )
    private val tankNames = setOf(
        "giant", "golem", "royal_giant", "lava_hound", "pekka", "mega_knight", "electro_giant", "goblin_giant",
        "giant_skeleton", "rune_giant", "elixir_golem_large", "goblinstein", "goblin_demolisher"
    )
    private val swarmNames = setOf(
        "skeleton", "bat", "goblin", "spear_goblin", "minion", "ice_spirit", "fire_spirit", "electro_spirit",
        "heal_spirit", "bomber", "barbarian"
    )
    private val winConNames = setOf(
        "giant", "golem", "royal_giant", "lava_hound", "pekka", "mega_knight", "electro_giant", "goblin_giant",
        "giant_skeleton", "rune_giant", "elixir_golem", "hog_rider", "balloon", "ram_rider", "battle_ram",
        "royal_hogs", "prince", "dark_prince", "miner", "wall_breakers", "goblin_drill", "goblin_barrel",
        "graveyard", "mortar", "x_bow", "skeleton_barrel", "boss_bandit", "goblin_machine", "goblinstein"
    )
    private val airCards = setOf(
        "balloon", "lava_hound", "minions", "minion_horde", "mega_minion", "baby_dragon", "inferno_dragon",
        "electro_dragon", "skeleton_dragons", "flying_machine", "phoenix", "bats"
    )

    private fun wOf(name: String): Int = when {
        name in fastNames -> 4
        name in tankNames -> 3
        name in swarmNames -> 1
        else -> 2
    }

    /** The match level, from the strongest tower reading (an undamaged tower shows the full value; level 1 princess: 1400). */
    private fun levelOf(st: CrState): Float {
        var mx = -1f
        for (n in listOf("left_ally_princess", "right_ally_princess", "left_enemy_princess", "right_enemy_princess")) {
            val v = st.towers[n] ?: -1f
            if (v > mx) mx = v
        }
        return if (mx > 0f) Math.min(Math.max(mx / 1400f, 1f), 6f) else 3.2f
    }

    /** The enemy units of the lane that matters most (the lane with the biggest threat). */
    private fun mainGroup(threats: List<CrDet>): List<CrDet> {
        var l = 0
        var r = 0
        for (t in threats) {
            if (t.tx < 9) l += wOf(t.unit.name) else r += wOf(t.unit.name)
        }
        val left = l >= r
        val g = threats.filter { (it.tx < 9) == left }
        return if (g.isEmpty()) threats else g
    }

    /**
     * Elixir worth of what an expensive damage spell would hit at this place (Lightning: only the three units with the
     * most hit points). Near our own towers the spell must hit at least nine tenths of its cost, elsewhere half of it.
     */
    private fun spellWorthIt(name: String, info: SimCard, cost: Int, st: CrState, p: IntArray): Boolean {
        val hit = ArrayList<CrDet>()
        for (e in st.enemies) {
            val dx = e.tx - p[0]
            val dy = e.ty - p[1]
            if (Math.sqrt((dx * dx + dy * dy).toDouble()) <= info.spellR + 0.5f) hit.add(e)
        }
        if (hit.isEmpty()) return false
        var list: List<CrDet> = hit
        if (name == "lightning") list = hit.sortedByDescending { units[it.unit.name]?.hp ?: 300f }.take(3)
        var worth = 0f
        for (e in list) worth += valueOf(e.unit.name)
        val need = if (p[1] <= 8) 0.9f * cost else 0.5f * cost
        return worth >= need
    }

    private fun canHitAir(cardName: String): Boolean {
        val c = cards[cardName] ?: return false
        for (s in c.summons) {
            val u = units[s.first] ?: continue
            if (u.air) return true
        }
        return false
    }

    /** Keep the only answer to something the opponent is known to have, unless it is needed right now. */
    private fun holdPenalty(cardName: String, st: CrState): Float {
        var p = 0f
        if (canHitAir(cardName) && st.opponentCards.any { it in airCards }) {
            var n = 0
            for (i in 0..3) {
                val c = st.hand[i] ?: continue
                if (canHitAir(c.name)) n++
            }
            if (n <= 1) p += 1.5f
        }
        return p
    }

    /**
     * How well a card of ours fights a group of enemy units: above 1 it wins the fight (our tower's help included),
     * below 1 it loses, about 0.1 when it cannot even hit them. The elixir traded is part of the number.
     */
    fun matchup(cardName: String, group: List<CrDet>, m: Float): Float =
        matchupNames(cardName, group.map { it.unit.name }, m)

    /** The same fight for a plain list of unit names (also used to ask how well THEIR card fights OUR units). */
    fun matchupNames(cardName: String, group: List<String>, m: Float): Float {
        val c = cards[cardName] ?: return 0f
        if (c.type == "spell" || group.isEmpty()) return 0f
        var ownHp = 0f
        var airHp = 0f
        var hasBuilding = false
        val own = ArrayList<FloatArray>()
        var bestRange = 0f
        for (s in c.summons) {
            val u = units[s.first] ?: continue
            val n = s.second.toFloat()
            if (u.dmg > 0f && u.rng > bestRange) bestRange = u.rng
            ownHp += u.hp * n
            if (u.fly) airHp += u.hp * n
            if (u.bld) hasBuilding = true
            val dps = u.dmg / Math.max(u.hs, 0.4f) * n
            own.add(floatArrayOf(dps, if (u.air) 1f else 0f, if (u.gnd) 1f else 0f, if (u.onlyB) 1f else 0f, if (u.area > 0f) 1f else 0f))
        }
        if (own.isEmpty() || ownHp <= 0f) return 0f
        val airShare = airHp / ownHp
        var eHp = 0f
        var eValue = 0f
        var eDps = 0f
        var buildingTargeters = false
        var speedSum = 0f
        var speedN = 0
        for (gn in group) {
            val e = units[gn] ?: continue
            if (e.spd > 0f) {
                speedSum += e.spd
                speedN++
            }
            eHp += e.hp
            eValue += valueOf(gn)
            if (e.onlyB) buildingTargeters = true
            // Units that go only for buildings ignore our troops; a building of ours draws them.
            val hitsUs = if (e.onlyB) hasBuilding else true
            if (hitsUs) {
                val vsGround = if (e.gnd) 1f else 0f
                val vsAir = if (e.air) 1f else 0f
                eDps += e.dmg / Math.max(e.hs, 0.4f) * ((1f - airShare) * vsGround + airShare * vsAir)
            }
        }
        if (eHp <= 0f) return 0f
        var ownDps = 0f
        for (o in own) {
            var canHit = 0
            for (gn in group) {
                val e = units[gn] ?: continue
                val ok = (if (e.fly) o[1] > 0f else o[2] > 0f) && (o[3] == 0f || e.bld)
                if (ok) canHit++
            }
            if (canHit == 0) continue
            val frac = canHit.toFloat() / group.size
            val splash = if (o[4] > 0f) Math.min(1f + 0.5f * (canHit - 1), 3f) else 1f
            ownDps += o[0] * frac * splash
        }
        if (ownDps <= 0f) return if (hasBuilding && buildingTargeters) 0.9f else 0.1f
        val towerHelp = 45f
        // Shooters and buildings hit the enemy for free while it walks up to them.
        val eSpeed = if (speedN > 0) speedSum / speedN else 1f
        val approach = Math.min(Math.max(bestRange - 1f, 0f) / Math.max(eSpeed, 0.6f), 4f)
        val eHpLeft = Math.max(eHp - ownDps * approach * 0.8f, eHp * 0.2f)
        val tKill = eHpLeft / (ownDps + towerHelp)
        val tDie = if (eDps <= 0f) 20f else ownHp / eDps
        val win = Math.min(tDie / tKill, 3f)
        val eff = ((eValue + 1.5f) / (c.cost + 1.5f)).coerceIn(0.5f, 1.5f)
        return win * eff
    }

    /** The unit names a card puts on the field (each summoned unit repeated, at most 8 in all). */
    fun unitNamesOf(cardName: String): List<String> {
        val c = cards[cardName] ?: return emptyList()
        val out = ArrayList<String>()
        for (s in c.summons) {
            if (s.first.isEmpty()) continue
            for (i in 0 until s.second) if (out.size < 8) out.add(s.first)
        }
        return out
    }

    /**
     * How well the opponent's probable hand answers [cardName] if we play it now. For every card they may hold:
     * the chance it is in their hand x whether they can pay for it x how well it fights our units. The two best
     * answers are added (an answer and a backup). Around 0 = nothing they hold stops it, 2 or more = a wall.
     */
    fun counterRisk(cardName: String, opp: OppContext, m: Float): Float {
        val names = unitNamesOf(cardName)
        if (names.isEmpty()) return 0f
        val ws = ArrayList<Float>()
        for ((oc, p) in opp.cycle.inHand) {
            if (p < 0.12f) continue
            val oi = cards[oc] ?: continue
            val affordable = ((opp.enemyElixir + 1.5f - oi.cost) / 2f).coerceIn(0.1f, 1f)
            val q: Float
            if (oi.type == "spell") {
                // A damage spell only answers small units: count how many of ours it kills outright.
                var kills = 0
                for (n in names) if ((units[n]?.hp ?: 99999f) <= oi.spellDmg) kills++
                q = if (oi.spellDmg <= 0f) 0f else if (kills >= 2) Math.min(1.5f, 0.4f * kills) else if (kills == 1 && names.size == 1) 0.5f else 0f
            } else {
                q = (matchupNames(oc, names, m) - 0.7f).coerceIn(0f, 2f)
            }
            ws.add(p * affordable * q)
        }
        // Cards we have never seen are taken as mildly useful (often a spell).
        if (opp.cycle.unknownSlots > 0) ws.add(0.35f * opp.cycle.unknownInHand)
        ws.sortDescending()
        var risk = 0f
        if (ws.size > 0) risk += ws[0]
        if (ws.size > 1) risk += 0.6f * ws[1]
        return risk
    }

    /**
     * Keep the only answer to a strong card they probably hold: if playing [cardName] would leave us without any
     * card that beats it, and they will probably have it soon, the play costs extra. (Before, only air was checked.)
     */
    private fun holdPredicted(cardName: String, st: CrState, opp: OppContext, m: Float): Float {
        var pen = 0f
        for ((oc, p) in opp.cycle.inHand) {
            if (p < 0.35f) continue
            val oi = cards[oc] ?: continue
            if (oi.type == "spell" || oi.cost < 3) continue
            val names = unitNamesOf(oc)
            if (names.isEmpty()) continue
            var mine = 0f
            var other = 0f
            for (i in 0..3) {
                val hc = st.hand[i] ?: continue
                val ci = cards[hc.name] ?: continue
                if (ci.type == "spell") continue
                val mu = matchupNames(hc.name, names, m)
                if (hc.name == cardName) mine = mu else if (mu > other) other = mu
            }
            if (mine >= 1.0f && other < 0.9f) pen += p * (if (oc in fastNames || oc in tankNames) 1.6f else 1.0f)
        }
        return Math.min(pen, 2.5f)
    }

    private fun nearestTile(x: Int, y: Int, tiles: Set<Int>): IntArray? {
        var best: IntArray? = null
        var bd = Int.MAX_VALUE
        for (k in tiles) {
            val tx = k % 18
            val ty = k / 18
            if (ty > 14) continue
            val d = (tx - x) * (tx - x) + (ty - y) * (ty - y)
            if (d < bd) {
                bd = d
                best = intArrayOf(tx, ty)
            }
        }
        return best
    }

    /** Where a defender goes: a building in the middle (it pulls hogs and giants), shooters behind the tower, melee in front of it. */
    private fun defenseTile(name: String, info: SimCard, group: List<CrDet>, tiles: Set<Int>): IntArray? {
        val closest = group.minByOrNull { it.ty } ?: return null
        val left = closest.tx < 9
        var bld = false
        var dep = 1f
        var ranged = false
        var splash = false
        for (s in info.summons) {
            val u = units[s.first] ?: continue
            if (u.bld) { bld = true; dep = Math.max(dep, u.deploy) }
            if (u.rng >= 4f) ranged = true
            if (u.area > 0f) splash = true
        }
        val fast = closest.unit.name in fastNames
        val tx: Int
        val ty: Int
        if (bld) {
            // The building pulls the attackers to the middle, away from the princess tower, and must be standing
            // (deploy time) before they arrive: the faster they are and the closer, the further back it goes.
            val spd = units[closest.unit.name]?.spd ?: 1.2f
            val lead = (spd * (dep + 0.6f) + 2f).toInt()
            tx = if (left) 8 else 9
            ty = (closest.ty - lead - 1).coerceIn(7, 10)
        } else if (ranged) {
            tx = if (left) 6 else 11
            ty = (closest.ty - 6).coerceIn(5, 9)
        } else if (fast) {
            tx = closest.tx.coerceIn(3, 14)
            ty = (closest.ty - 3).coerceIn(8, 12)
        } else if (splash) {
            tx = if (left) 5 else 12
            ty = (closest.ty - 4).coerceIn(7, 11)
        } else {
            tx = closest.tx.coerceIn(3, 14)
            ty = (closest.ty - 3).coerceIn(9, 13)
        }
        return nearestTile(tx, ty, tiles)
    }

    /**
     * A must-answer attack (something across the bridge, or a fast unit coming): the card in hand that fights
     * what is coming best, put where it works. Used when the simulation did not find a clear play.
     */
    private fun defend(st: CrState, ply: List<Int>, group: List<CrDet>, m: Float, tiles: Set<Int>): CrPlay? {
        val closest = group.minByOrNull { it.ty } ?: return null
        val fast = group.any { it.unit.name in fastNames }
        val danger = closest.ty <= 13 || (fast && closest.ty <= 19)
        if (!danger) return null
        var best: CrPlay? = null
        var bestMu = 0.45f
        for (i in ply) {
            val card = st.hand[i] ?: continue
            val info = cards[card.name] ?: continue
            if (info.type != "spell" && group.all { it.unit.air } && !canHitAir(card.name)) continue
            var mu: Float
            var tile: IntArray?
            if (info.type == "spell") {
                if (info.spellDmg <= 0f) continue
                var kill = 0f
                for (d in group) {
                    val e = units[d.unit.name] ?: continue
                    val dd = Math.hypot((d.tx - closest.tx).toDouble(), (d.ty - closest.ty).toDouble()).toFloat()
                    if (dd <= info.spellR && e.hp <= info.spellDmg) kill += valueOf(d.unit.name)
                }
                mu = kill * 1.3f / Math.max(card.cost, 1)
                tile = intArrayOf(closest.tx.coerceIn(0, 17), (closest.ty - 1).coerceIn(0, 31))
            } else {
                mu = matchup(card.name, group, m)
                if (card.name in winConNames) mu *= 0.85f
                tile = defenseTile(card.name, info, group, tiles)
            }
            val t = tile ?: continue
            if (CrMistakes.penalty(CrMistakes.keyFor(card.name, st, t[1])) >= 3f) continue
            if (mu > bestMu) {
                bestMu = mu
                best = CrPlay(i, t[0], t[1], "دفاع " + card.name)
            }
        }
        if (best != null) lastExplain = "مغز: دفاع اجباری " + st.hand[best.handIndex]?.name + " (%.1f)".format(bestMu)
        return best
    }

    /** The best place found by [bestTile]: its gain in elixir, and the gain of the first place of the list. */
    class TilePick(val tx: Int, val ty: Int, val net: Float, val firstNet: Float)

    /**
     * Plays the next 8 seconds in its head for [cardName] on every tile of [tiles] and returns the tile with the best
     * gain (units killed and tower damage minus what is lost, minus the card's price). The first tile of the list is
     * the caller's own choice; its gain is returned too so the caller can keep it unless another tile is clearly
     * better. Null when the card cannot be simulated.
     */
    fun bestTile(st: CrState, cardName: String, tiles: List<IntArray>): TilePick? {
        val info = cards[cardName] ?: return null
        if (tiles.isEmpty()) return null
        val m = levelOf(st)
        val base = buildWorld(st, m)
        val baseRun = copy(base)
        run(baseRun, 8f, m)
        val baseScore = score(baseRun)
        val price = (if (info.type == "spell") 0.8f else 0.5f) * info.cost
        var best: IntArray? = null
        var bestNet = -1000f
        var firstNet = -1000f
        val done = HashSet<Int>()
        for ((k, t) in tiles.withIndex()) {
            if (!done.add(t[1] * 18 + t[0]) && k > 0) continue
            val w = copy(base)
            if (!spawnCard(w, cardName, t[0] + 0.5f, t[1] + 0.5f, m)) continue
            run(w, 8f, m)
            val net = score(w) - baseScore - price
            if (k == 0) firstNet = net
            if (net > bestNet) {
                bestNet = net
                best = t
            }
        }
        val b = best ?: return null
        return TilePick(b[0], b[1], bestNet, if (firstNet > -999f) firstNet else bestNet)
    }

    /** The best play by simulation, or null when nothing gains enough (then it is better to wait). */
    /** A limited bonus or penalty (at most [KNOW_CAP]) from the taught knowledge: place, counters, targets, synergy, timing. */
    private fun knowledgeBonus(st: CrState, k: CardKnow, p: IntArray, threat: Boolean, group: List<CrDet>): Float {
        var b = 0f
        val x = p[0]
        val y = p[1]
        val match: Boolean? = when (if (threat) k.defensePlace else k.attackPlace) {
            "back" -> y <= 5
            "behind_tower" -> y in 2..6 && (x <= 6 || x >= 11)
            "bridge" -> y >= 12
            "center" -> x in 7..10 && y in 6..12
            "near_tower" -> y in 5..11 && (x <= 6 || x >= 11)
            else -> null
        }
        if (match == true) b += 1.0f else if (match == false) b -= 0.4f
        var hits = 0
        for (c in k.counters) if (c in st.opponentCards) hits++
        b -= 0.5f * Math.min(hits, 3)
        if (threat) {
            // The taught list names cards; the field shows units. A unit counts when its own name or one of its cards is listed.
            val good = group.any { d ->
                d.unit.name in k.goodAgainst || (unitCards[d.unit.name]?.any { it in k.goodAgainst } == true)
            }
            if (good) b += 0.8f
        } else if (st.allies.any { a -> a.unit.name in k.bestWith || (unitCards[a.unit.name]?.any { it in k.bestWith } == true) }) {
            b += 0.6f
        }
        // The taught table of how this card fares against each opposing card (the cards behind the units on the field).
        if (threat && k.vs.isNotEmpty() && group.isNotEmpty()) {
            val cardsOnField = HashSet<String>()
            for (d in group) {
                val cs = unitCards[d.unit.name]
                if (cs != null) cardsOnField.addAll(cs) else cardsOnField.add(d.unit.name)
            }
            var sum = 0
            var n = 0
            for (c in cardsOnField) {
                val v = k.vs[c] ?: continue
                sum += v
                n++
            }
            if (n > 0) b += 0.6f * sum / n
        }
        // When to play it: only with enough elixir, only to defend, only to push.
        if (!threat && k.minElixir > st.elixir) b -= 0.35f * (k.minElixir - st.elixir)
        when (k.playWhen) {
            "defense_first" -> if (!threat) b -= 0.8f
            "push_only" -> if (threat) b -= 0.8f else b += 0.3f
        }
        // Spells: on the enemy tower (for example Graveyard) or on a crowd of troops.
        if (k.spellTarget == "tower" && y >= 22) b += 0.8f
        else if (k.spellTarget == "troops" && st.enemies.count { e -> Math.abs(e.tx - x) <= 3 && Math.abs(e.ty - y) <= 4 } >= 2) b += 0.8f
        return Math.max(-KNOW_CAP, Math.min(KNOW_CAP, b))
    }

    private val siegeNames = setOf("x_bow", "mortar")
    private val KNOW_CAP = 3f
    /** Time the tactical search may use for one decision; the best play found so far is used when it runs out. */
    private val SOFT_BUDGET_NS = 300_000_000L
    private val HARD_BUDGET_NS = 750_000_000L
    private var lastDecoyLeft = -1
    private val notDecoys = setOf("mortar", "x_bow", "goblin_drill", "elixir_collector")

    private fun isBuildingCard(name: String): Boolean {
        val c = cards[name] ?: return false
        if (c.type == "spell") return false
        return c.summons.any { units[it.first]?.bld == true }
    }

    /**
     * A unit that attacks only buildings (Balloon, Lava Hound, Giant, Golem, Hog...) goes for the nearest building.
     * A building put in the middle pulls it to where BOTH princess towers shoot it. Against a flying attacker a
     * troop that hits the air is then put right behind the building, so the answer is sure.
     */
    private fun pullPlan(st: CrState, ply: List<Int>, tiles: Set<Int>, m: Float): CrPlay? {
        // Still coming (not yet at our towers, where a building would be too late).
        val pu = st.enemies.filter { units[it.unit.name]?.onlyB == true && it.ty in 11..26 }
        if (pu.isEmpty()) return null
        val air = pu.any { units[it.unit.name]?.fly == true }
        var decoy = false
        for (a in st.allies) if (a.unit.building && a.tx in 6..11 && a.ty in 6..13) decoy = true
        val justPlaced = lastDecoyLeft >= 0 && lastDecoyLeft - st.timeLeft in 0..4
        if (!decoy && !justPlaced) {
            var pick = -1
            var pickScore = Float.MAX_VALUE
            for (i in ply) {
                val c = st.hand[i] ?: continue
                if (c.name in notDecoys || !isBuildingCard(c.name)) continue
                if (CrMistakes.penalty(CrMistakes.keyFor(c.name, st, 9)) >= 3f) continue
                // Against a flying attacker a decoy that also hits the air is worth more.
                val score = c.cost - (if (air && canHitAir(c.name)) 1.5f else 0f)
                if (score < pickScore) {
                    pickScore = score
                    pick = i
                }
            }
            if (pick >= 0) {
                val t = nearestTile(9, 9, tiles)
                if (t != null) {
                    lastDecoyLeft = st.timeLeft
                    return CrPlay(pick, t[0], t[1], "دفاع مغز " + st.hand[pick]!!.name + " (طعمهٔ وسط؛ هر دو تاور می‌زنند)")
                }
            }
        }
        if (air && (decoy || justPlaced)) {
            // Enough already: a troop of ours that hits the air stands near the middle.
            for (a in st.allies) if (!a.unit.building && a.tx in 5..12 && a.ty in 3..12 && units[a.unit.name]?.air == true) return null
            var best = -1
            var bestMu = 0.4f
            for (i in ply) {
                val c = st.hand[i] ?: continue
                val info = cards[c.name] ?: continue
                if (info.type == "spell" || isBuildingCard(c.name) || c.name in slowTankNames || !canHitAir(c.name)) continue
                if (CrMistakes.penalty(CrMistakes.keyFor(c.name, st, 8)) >= 3f) continue
                val mu = matchup(c.name, pu, m)
                if (mu > bestMu) {
                    bestMu = mu
                    best = i
                }
            }
            if (best >= 0) {
                val t = nearestTile(9, 7, tiles)
                if (t != null) return CrPlay(best, t[0], t[1], "دفاع مغز " + st.hand[best]!!.name + " (ضدهوا پشت طعمه)")
            }
        }
        return null
    }

    /** Slow tanks: they must start behind our towers and walk up with support, never at the bridge. */
    private val slowTankNames = setOf("golem", "lava_hound", "giant", "goblin_giant", "giant_skeleton", "electro_giant", "pekka", "rune_giant")

    /** True when a slow tank should go down the left lane: the lane where they have no heavy unit and the weaker tower. */
    private fun tankLaneLeft(st: CrState, opp: OppContext?): Boolean {
        val heavyL = st.enemies.any { it.tx < 9 && (it.unit.name in slowTankNames || it.unit.name == "mega_knight") }
        val heavyR = st.enemies.any { it.tx >= 9 && (it.unit.name in slowTankNames || it.unit.name == "mega_knight") }
        if (heavyL != heavyR) return heavyR
        val lh = st.towers["left_enemy_princess"] ?: -1f
        val rh = st.towers["right_enemy_princess"] ?: -1f
        if (lh == 0f && rh != 0f) return false
        if (rh == 0f && lh != 0f) return true
        if (opp != null && Math.abs(opp.busy(true) - opp.busy(false)) >= 2f) return opp.busy(true) < opp.busy(false)
        if (lh >= 0f && rh >= 0f && lh != rh) return lh < rh
        return true
    }

    /**
     * The tank plan: a Golem / Lava Hound / Giant is played behind the princess tower, at the full elixir it needs
     * plus one (or at once in double elixir or when they are empty), and only after we have seen what they play.
     */
    private fun tankPlan(st: CrState, ply: List<Int>, punish: Boolean, dbl: Boolean, opp: OppContext?, tiles: Set<Int>): CrPlay? {
        var pick = -1
        for (i in ply) {
            val c = st.hand[i] ?: continue
            if (c.name !in slowTankNames) continue
            if (pick < 0 || c.cost > st.hand[pick]!!.cost) pick = i
        }
        if (pick < 0) return null
        val c = st.hand[pick]!!
        if (st.elixir < c.cost + (if (dbl || punish) 0f else tune.tankExtra)) return null
        val scouted = (opp?.cycle?.knownCount ?: 0) >= 1 || punish || dbl || st.timeLeft in 0..150
        if (!scouted) return null
        val left = tankLaneLeft(st, opp)
        val t = nearestTile(if (left) 3 else 14, 3, tiles) ?: return null
        return CrPlay(pick, t[0], t[1], "حمله مغز " + c.name + " (پشت تاور)")
    }

    fun choose(st: CrState, learned: CrPlay?, enemyElixir: Float = 5f, opp: OppContext? = null): CrPlay? {
        lastExplain = ""
        maybeReloadTune()
        CrKnowledge.refresh(appCtx)
        val ply = ArrayList<Int>()
        for (i in 0..3) {
            val c = st.hand[i] ?: continue
            if (st.ready[i] && st.elixir >= c.cost && cards.containsKey(c.name)) ply.add(i)
        }
        if (ply.isEmpty()) return null
        val m = levelOf(st)
        val base = buildWorld(st, m)
        // An X-Bow or Mortar they put down at their bridge is a threat too: it out-ranges our princess tower and wears it down.
        // Forecast enemy positions a short distance ahead using the vision tracker's filtered velocity.
        // This lets the tactical brain place interceptors where a moving threat will be, not where it was.
        val forecastEnemies = st.enemies.map { enemy ->
            val track = st.tracks.asSequence()
                .filter { !it.ally && it.unit == enemy.unit.name && it.hits >= 2 }
                .minByOrNull { kotlin.math.hypot(it.x - enemy.tx.toDouble(), it.y - enemy.ty.toDouble()) }
            if (track == null) enemy else {
                val dx = kotlin.math.abs(track.x - enemy.tx.toDouble())
                val dy = kotlin.math.abs(track.y - enemy.ty.toDouble())
                if (dx > 2.5 || dy > 2.5) enemy else {
                    val horizon = 0.65
                    val fx = (enemy.tx + track.vx * horizon).toInt().coerceIn(0, 17)
                    val fy = (enemy.ty + track.vy * horizon).toInt().coerceIn(0, 31)
                    CrDet(enemy.unit, false, fx, fy, enemy.conf)
                }
            }
        }
        val threats = forecastEnemies.filter { it.ty <= 18 || (it.ty <= 23 && it.unit.name in fastNames) || (it.unit.name in siegeNames && it.ty <= 26) }
        val threat = threats.isNotEmpty()
        val group: List<CrDet> = if (threat) mainGroup(threats) else emptyList()
        val dbl = st.overtime || (st.timeLeft in 0..60)
        // An opponent who has just spent his elixir cannot answer: punish him sooner.
        val punish = enemyElixir <= tune.punishAt
        // A cycle or air deck can answer fast: keep one more elixir back unless they are empty or it is double elixir.
        val reserve = (if (dbl) tune.reserveDouble else if (punish) tune.reservePunish else tune.reserveSingle) +
            (if (dbl || punish) 0f else (opp?.profile?.reserveBonus ?: 0).toFloat())
        // They have just spent a lot and are nearly empty: the lane they did NOT use is open for a counter-push.
        val prof = opp?.profile
        val spendWindow = prof != null && !threat && prof.recentSpend >= 5f && enemyElixir <= 5f
        val pushLeft = !(prof?.recentLeft ?: false)
        // A light hand (a cycle deck) needs less in reserve: with an average cost of 3, six elixir held back meant never attacking.
        var costSum = 0
        var costN = 0
        for (i in 0..3) { val c = st.hand[i] ?: continue; costSum += c.cost; costN++ }
        val handAvg = if (costN == 0) 4f else costSum.toFloat() / costN
        val reserveEff = Math.min(reserve, Math.max(2.5f, handAvg * 1.6f))
        if (!threat && st.elixir < reserveEff) return null
        val baseRun = copy(base)
        run(baseRun, if (fastMode) 5f else 8f, m)
        val baseScore = score(baseRun)

        val tiles = CrActions.placeableTiles(st)
        val tileSet = HashSet<Int>()
        for (t in tiles) tileSet.add(t[1] * 18 + t[0])
        val pulled = pullPlan(st, ply, tileSet, m)
        if (pulled != null) {
            lastExplain = "مغز: " + pulled.note
            return pulled
        }
        if (!threat) {
            val tank = tankPlan(st, ply, punish, dbl, opp, tileSet)
            if (tank != null) {
                lastExplain = "مغز: تانک از پشت تاور"
                return tank
            }
        }
        // Towers up or down: positive when we are ahead.
        var lead = 0
        for (n in listOf("left_enemy_princess", "right_enemy_princess")) if (st.towers[n] == 0f) lead++
        for (n in listOf("left_ally_princess", "right_ally_princess")) if (st.towers[n] == 0f) lead--
        var best: CrPlay? = null
        var bestNet = 0f
        var bestNote = ""
        val searchStart = System.nanoTime()
        var outOfTime = false
        cardLoop@ for (i in ply) {
            val card = st.hand[i]!!
            val info = cards[card.name]!!
            // Flying attackers and a card that cannot hit the air: never.
            if (group.isNotEmpty() && info.type != "spell" && group.all { it.unit.air } && !canHitAir(card.name)) continue
            val slowTank = card.name in slowTankNames
            val mu = if (info.type != "spell" && group.isNotEmpty()) matchup(card.name, group, m) else 1f
            val hold = if (threat) 0f else holdPenalty(card.name, st)
            val judged = opp != null && !threat && info.type != "spell"
            val risk = if (judged) counterRisk(card.name, opp!!, m) else 0f
            val holdP = if (judged) holdPredicted(card.name, st, opp!!, m) else 0f
            val seenKeys = HashSet<Int>()
            // What the win/loss memory says about this card in this kind of moment (0.8 to 1.2), asked once per card.
            val prefLearned = try { CrLearning.preference(card.name, if (threat) "defense" else "attack", st.ownDeck) } catch (e: Throwable) { 1f }
            val seenPlaces: List<FloatArray> = if (info.type == "spell") emptyList<FloatArray>() else CrPlayMemory.placements(st, card.name)
            val cand = ArrayList<IntArray>()
            if (info.type == "spell") {
                val seen = HashSet<Int>()
                val pts = ArrayList<FloatArray>()
                for (e in st.enemies) {
                    pts.add(floatArrayOf(e.tx.toFloat(), (e.ty - 1).toFloat()))
                    if (pts.size >= 10) break
                }
                fun addCentre(x: Float, y: Float) {
                    val cx = Math.round(x).coerceIn(0, 17)
                    val cy = Math.round(y).coerceIn(0, 31)
                    if (seen.add(cy * 18 + cx)) cand.add(intArrayOf(cx, cy))
                }
                for (q in pts) addCentre(q[0], q[1])
                if (info.spellDmg > 0f) {
                    // The best Poison / Fireball / Arrows spot covers as many of their cards as possible: try the middle of
                    // every pair and the middle of the group around each unit, not only the position of single units.
                    for (a in pts.indices) {
                        var sx = 0f
                        var sy = 0f
                        var n = 0
                        for (b in pts.indices) {
                            val dx = pts[a][0] - pts[b][0]
                            val dy = pts[a][1] - pts[b][1]
                            if (Math.sqrt((dx * dx + dy * dy).toDouble()) <= info.spellR) {
                                sx += pts[b][0]
                                sy += pts[b][1]
                                n++
                            }
                            if (b > a && Math.sqrt((dx * dx + dy * dy).toDouble()) <= 2f * info.spellR - 1f) addCentre((pts[a][0] + pts[b][0]) / 2f, (pts[a][1] + pts[b][1]) / 2f)
                        }
                        if (n >= 2) addCentre(sx / n, sy / n)
                    }
                }
                if (st.towers["left_enemy_princess"] != 0f) cand.add(intArrayOf(3, 25))
                if (st.towers["right_enemy_princess"] != 0f) cand.add(intArrayOf(14, 25))
                // A spell that leaves troops behind (Graveyard, Goblin Barrel) is best next to a tower, not only on a unit.
                if (info.spellDmg <= 0f && info.summons.isNotEmpty()) {
                    if (st.towers["left_enemy_princess"] != 0f) cand.add(intArrayOf(3, 23))
                    if (st.towers["right_enemy_princess"] != 0f) cand.add(intArrayOf(14, 23))
                }
            } else {
                val pre = listOf(
                    intArrayOf(5, 8), intArrayOf(5, 10), intArrayOf(5, 12), intArrayOf(12, 8), intArrayOf(12, 10), intArrayOf(12, 12),
                    intArrayOf(8, 9), intArrayOf(9, 9), intArrayOf(8, 6), intArrayOf(9, 6),
                    intArrayOf(3, 14), intArrayOf(14, 14), intArrayOf(3, 12), intArrayOf(14, 12), intArrayOf(7, 13), intArrayOf(10, 13)
                )
                for (p in pre) if ((p[1] * 18 + p[0]) in tileSet) cand.add(p)
                var added = 0
                for (e in forecastEnemies.sortedBy { it.ty }) {
                    if (e.ty > 16) break
                    val p = intArrayOf(e.tx.coerceIn(1, 16), (e.ty - 2).coerceIn(5, 13))
                    if ((p[1] * 18 + p[0]) in tileSet) {
                        cand.add(p)
                        added++
                    }
                    if (added >= 3) break
                }
                if (threat) defenseTile(card.name, info, group, tileSet)?.let { cand.add(it) }
                // A search over the threatened lane (only for cards that can even hit what is coming).
                if (threat && group.isNotEmpty() && mu >= 0.3f) {
                    val gl = (group.minByOrNull { it.ty } ?: group[0]).tx < 9
                    val xs = if (gl) intArrayOf(3, 5, 7, 8) else intArrayOf(14, 12, 10, 9)
                    for (x in xs) for (y in intArrayOf(6, 8, 10, 12)) if ((y * 18 + x) in tileSet) cand.add(intArrayOf(x, y))
                }
                // Support right behind our own advancing units.
                if (!threat) {
                    var sup = 0
                    for (a in st.allies) {
                        if (a.unit.building || a.ty !in 3..17) continue
                        val bp = intArrayOf(a.tx.coerceIn(1, 16), (a.ty - 3).coerceIn(2, 13))
                        if ((bp[1] * 18 + bp[0]) in tileSet) {
                            cand.add(bp)
                            sup++
                        }
                        if (sup >= 2) break
                    }
                }
                // They just spent their elixir in one lane: the bridge of the other lane.
                if (spendWindow) {
                    val bx = if (pushLeft) 3 else 14
                    for (bridgeY in intArrayOf(14, 13)) if ((bridgeY * 18 + bx) in tileSet) cand.add(intArrayOf(bx, bridgeY))
                }
                if (learned != null && learned.handIndex == i) cand.add(intArrayOf(learned.tx, learned.ty))
                for (pl in seenPlaces) {
                    val sx = pl[0].toInt()
                    val sy = pl[1].toInt()
                    if ((sy * 18 + sx) in tileSet) cand.add(intArrayOf(sx, sy))
                }
            }
            // What the winners of real replays answered this attack with (counters.json), if the user imported it.
            var pro: CrCounters.Answer? = null
            if (threat && group.isNotEmpty()) {
                val front = group.minByOrNull { it.ty } ?: group[0]
                val unit = front.unit.name
                val attacker = if (cards.containsKey(unit)) unit else cards.entries.firstOrNull { e -> e.value.type != "spell" && e.value.summons.any { it.first == unit } }?.key ?: unit
                val appCtx = AiSettings.appContext
                if (appCtx != null) pro = CrCounters.lookup(appCtx, attacker, front.tx, front.ty, card.name)
                val a = pro
                if (a != null && (info.type == "spell" || (a.ty * 18 + a.tx) in tileSet)) cand.add(0, intArrayOf(a.tx, a.ty))
            }
            if (fastMode && cand.size > 8) {
                val keep = ArrayList<IntArray>()
                var q = 0
                while (q < cand.size && keep.size < 8) {
                    keep.add(cand[q])
                    q += if (cand.size > 16) 2 else 1
                }
                cand.clear()
                cand.addAll(keep)
            }
            for (p in cand) {
                val spent = System.nanoTime() - searchStart
                if (spent > HARD_BUDGET_NS || (spent > SOFT_BUDGET_NS && best != null)) {
                    outOfTime = true
                    break@cardLoop
                }
                if (!seenKeys.add(p[1] * 18 + p[0])) continue   // each place is simulated once
                if (slowTank && !threat && p[1] > 5) continue     // a slow tank never starts at the bridge
                // An expensive damage spell must have something worth its elixir under it (never an empty spot or a few
                // cheap units, for example around our own king tower). Spots on the enemy towers stay allowed.
                if (info.type == "spell" && info.spellDmg > 0f && card.cost >= 4 && p[1] < 22 && !spellWorthIt(card.name, info, card.cost, st, p)) continue
                val w = copy(base)
                if (!spawnCard(w, card.name, p[0] + 0.5f, p[1] + 0.5f, m)) continue
                run(w, if (fastMode) 5f else 8f, m)
                // A unit that stays alive is worth half its cost by the score; a spell leaves nothing behind.
                var net = score(w) - baseScore - (if (info.type == "spell") 0.8f else 0.5f) * card.cost
                // The counter: a card that beats what is coming gains, one that cannot even hit it loses.
                if (group.isNotEmpty() && info.type != "spell") {
                    net += tune.counterGain * (Math.min(mu, 3f) - 1f)
                    if (mu < 0.25f) net -= 2f
                }
                net -= hold * tune.holdWeight
                // A card winners use against this attack gains, more when it is put where they put it.
                val answer = pro
                if (answer != null) net += if (Math.abs(p[0] - answer.tx) <= 1 && Math.abs(p[1] - answer.ty) <= 1) 1.2f * answer.weight else 0.4f * answer.weight
                // The learned win/loss preference of this card (bounded to about half an elixir).
                net += (prefLearned - 1f) * 2.5f
                // A play of this kind failed in this situation before: it costs what the lesson says.
                net -= CrMistakes.penalty(CrMistakes.keyFor(card.name, st, p[1]))
                // What the AI teacher wrote about this card (where to put it, what counters it, what it goes with).
                val know = CrKnowledge.get(card.name)
                if (know != null) net += knowledgeBonus(st, know, p, threat, group)
                // The learned tendencies: where to put things, when to cast, how bold to be.
                if (threat) {
                    net += tune.defenseBonus
                } else {
                    if (info.type == "spell") {
                        net += tune.spellBias
                    } else {
                        if (p[1] <= 6) net += tune.backBonus
                        if (p[1] >= 12) net += tune.bridgeBonus
                        for (a in st.allies) {
                            if (a.unit.building || a.ty !in 3..17) continue
                            if (Math.abs(a.tx - p[0]) <= 1 && p[1] >= a.ty - 4 && p[1] <= a.ty - 2) {
                                net += tune.supportBonus
                                break
                            }
                        }
                    }
                    // Sitting near 10 elixir throws elixir away: the fuller the bar, the less a play has to prove.
                    if (info.type != "spell" && st.elixir > 8f) net += 0.6f * (st.elixir - 8f)
                    if (dbl) net += tune.dblAggro
                    if (lead > 0) net -= tune.leadCaution * lead else if (lead < 0) net += tune.catchUp * (-lead)
                }
                if (judged) {
                    // Their probable answers and the answer we would be left without are part of the price.
                    net -= tune.counterWeight * (opp?.profile?.counterWeight ?: 1f) * risk * Math.min(card.cost, 6) / 5f
                    net -= holdP
                    if (spendWindow && card.name in winConNames && p[1] >= 12 && (p[0] < 9) == pushLeft) {
                        net += 1.5f + (if (enemyElixir <= 3f) 0.7f else 0f)
                    }
                }
                if (learned != null && learned.handIndex == i && Math.abs(learned.tx - p[0]) + Math.abs(learned.ty - p[1]) <= 3) net += 1.5f
                for (pl in seenPlaces) {
                    if (Math.abs(pl[0] - p[0]) + Math.abs(pl[1] - p[1]) <= 2f) {
                        net += 0.6f * Math.min(pl[2], 2f)
                        break
                    }
                }
                // Spending elixir with nothing to answer needs a real gain.
                val needBase = if (threat) tune.needThreat else if (punish) tune.needPunish else tune.needSingle
                // A 1-elixir card can hardly win a full margin in the simulator; the bar grows with the cost.
                val needScale = if (threat) 1f else Math.min(1f, 0.35f + card.cost / 5f)
                val need = 0.1f * card.cost + needBase * needScale
                // Graveyard is only for their side; the 8 second simulation sometimes liked it as a "defence".
                if (net >= need && net > bestNet && !(card.name == "graveyard" && p[1] < 17)) {
                    bestNet = net
                    best = CrPlay(i, p[0], p[1], (if (threat) "دفاع مغز " else "حمله مغز ") + card.name)
                    bestNote = card.name + " (" + p[0] + "," + p[1] + ") +" + "%.1f".format(net) + (if (judged) " خطر پاسخ %.1f".format(risk) else "")
                }
            }
        }
        if (best != null) {
            lastExplain = "مغز: $bestNote" + (if (outOfTime) " (زمان جستجو تمام شد)" else "")
            return best
        }
        if (threat) {
            val forced = defend(st, ply, group, m, tileSet)
            if (forced != null) return forced
        }
        // Elixir must not overflow: at (nearly) full elixir something useful is played even when no single play beat the
        // simulator's bar. A cycle deck used to stand at 10 elixir for minutes while its hand was full.
        if (st.elixir >= (if (dbl) 7.5f else 8.5f)) {
            val idle = idlePlay(st, ply, tileSet, enemyElixir, pushLeft)
            if (idle != null) {
                lastExplain = "مغز: جلوگیری از هدررفت اکسیر (" + idle.note + ")"
                return idle
            }
        }
        lastExplain = "مغز: بازی نکردن بهتر است"
        return null
    }

    /**
     * What to play at full elixir when nothing else was worth it: a finishing spell on the weaker tower (Graveyard),
     * else the heavier troop behind that tower (a push), else a cheap card to cycle, else a building.
     */
    private fun idlePlay(st: CrState, ply: List<Int>, tiles: Set<Int>, enemyElixir: Float, pushLeft: Boolean): CrPlay? {
        val lh = st.towers["left_enemy_princess"] ?: -1f
        val rh = st.towers["right_enemy_princess"] ?: -1f
        val leftAlive = lh != 0f
        val rightAlive = rh != 0f
        val goLeft = if (leftAlive && rightAlive) (if (lh >= 0f && rh >= 0f && lh != rh) lh < rh else pushLeft) else leftAlive
        val laneX = if (goLeft) 3 else 14
        for (i in ply) {
            val c = st.hand[i] ?: continue
            val info = cards[c.name] ?: continue
            if (info.type == "spell" && info.spellDmg <= 0f && info.summons.isNotEmpty() && (leftAlive || rightAlive) &&
                (enemyElixir <= 7f || st.elixir >= 10f)) {
                return CrPlay(i, laneX, 25, "حمله مغز " + c.name + " (روی تاور ضعیف‌تر)")
            }
        }
        var heavy = -1
        var cheap = -1
        var building = -1
        for (i in ply) {
            val c = st.hand[i] ?: continue
            val info = cards[c.name] ?: continue
            if (info.type == "troop") {
                if (c.cost in 3..5 && (heavy < 0 || c.cost > st.hand[heavy]!!.cost)) heavy = i
                if (c.cost <= 2 && (cheap < 0 || c.cost < st.hand[cheap]!!.cost)) cheap = i
            } else if (info.type == "building" && c.cost <= 5 && building < 0) building = i
        }
        if (heavy >= 0) {
            val t = nearestTile(laneX, 4, tiles)
            if (t != null) return CrPlay(heavy, t[0], t[1], "حمله مغز " + st.hand[heavy]!!.name + " (پشت تاور)")
        }
        if (cheap >= 0) {
            val t = nearestTile(laneX, 11, tiles)
            if (t != null) return CrPlay(cheap, t[0], t[1], "حمله مغز " + st.hand[cheap]!!.name + " (چرخش)")
        }
        if (building >= 0) {
            val t = nearestTile(9, 8, tiles)
            if (t != null) return CrPlay(building, t[0], t[1], "حمله مغز " + st.hand[building]!!.name + " (ساختمان)")
        }
        return null
    }

    // ---- Self-play (offline training: two brains play whole matches in the simulator) ----

    class SelfPlayResult(val score: Float, val crownsA: Int, val crownsB: Int)

    /** Cards the simulator knows fully: troops whose units are known, and spells with damage. */
    fun selfPlayPool(data: CrData): List<String> {
        val out = ArrayList<String>()
        for ((name, c) in cards) {
            if (!data.cards.containsKey(name)) continue
            val ok = if (c.type == "spell") (c.spellDmg > 0f || c.summons.any { it.first.isNotEmpty() && units.containsKey(it.first) }) else c.summons.any { it.first.isNotEmpty() && units.containsKey(it.first) }
            if (ok) out.add(name)
        }
        out.sort()
        return out
    }

    /** A random deck of eight: a win condition (sometimes two), up to two spells, troops for the rest. */
    fun randomDeck(pool: List<String>, rng: java.util.Random): List<String> {
        val deck = ArrayList<String>()
        val wins = pool.filter { it in winConNames }.shuffled(rng)
        val spells = pool.filter { cards[it]?.type == "spell" }.shuffled(rng)
        val troops = pool.filter { it !in winConNames && cards[it]?.type != "spell" }.shuffled(rng)
        if (wins.isNotEmpty()) deck.add(wins[0])
        if (wins.size > 1 && rng.nextFloat() < 0.3f) deck.add(wins[1])
        for (i in 0 until Math.min(2, spells.size)) if (spells[i] !in deck && deck.size < 8) deck.add(spells[i])
        for (c in troops) if (deck.size < 8 && c !in deck) deck.add(c)
        for (c in pool.shuffled(rng)) if (deck.size < 8 && c !in deck) deck.add(c)
        return deck
    }

    private fun crownsOf(w: List<E>, side: Int): Int {
        var c = 0
        for (e in w) if (e.tower && e.side != side && !e.alive) c += if (e.princess) 1 else 3
        return c
    }

    /** The field as the side [s] sees it (side 1 sees the arena turned around), in the form the real bot reads. */
    private fun selfView(w: List<E>, s: Int, hand: List<String>, next: String?, elixir: Float, timeLeft: Int, overtime: Boolean, data: CrData, unitMap: Map<String, CrUnit>): CrState {
        val towers = HashMap<String, Float>()
        val allies = ArrayList<CrDet>()
        val enemies = ArrayList<CrDet>()
        for (e in w) {
            val vx = if (s == 0) e.x else 18f - e.x
            val vy = if (s == 0) e.y else 32f - e.y
            if (e.tower) {
                val prefix = if (e.side == s) "ally" else "enemy"
                val key = if (!e.princess) prefix + "_king" else (if (vx < 9f) "left_" else "right_") + prefix + "_princess"
                towers[key] = Math.max(e.hp, 0f)
                continue
            }
            if (!e.alive) continue
            val u = unitMap[e.name] ?: continue
            val tx = Math.floor(vx.toDouble()).toInt().coerceIn(0, 17)
            val ty = Math.floor(vy.toDouble()).toInt().coerceIn(0, 31)
            val det = CrDet(u, e.side == s, tx, ty, 1f)
            if (e.side == s) allies.add(det) else enemies.add(det)
        }
        val inHand = ArrayList<CrCard?>()
        val arts = ArrayList<String>()
        val ready = BooleanArray(4)
        for (i in 0..3) {
            val n = hand.getOrNull(i)
            val c = if (n == null) null else data.cards[n]
            inHand.add(c)
            arts.add(n ?: "")
            ready[i] = c != null && c.cost <= elixir
        }
        val nextCard = if (next == null) null else data.cards[next]
        return CrState(true, elixir.toInt(), timeLeft, overtime, inHand, arts, nextCard, ready, towers, allies, enemies)
    }

    /**
     * One whole match in the simulator: this brain (the bottom side) against [other] (the top side). Both read the field
     * exactly like the live bot and choose with [choose]. Returns the result for this brain (-1 lost .. +1 won), or null
     * when the deadline came first.
     */
    fun playSelfMatch(other: CrBrain, data: CrData, deckA: List<String>, deckB: List<String>, seed: Long, deadlineMs: Long): SelfPlayResult? {
        val rng = java.util.Random(seed)
        val m = 2.2f
        val pMax = 1400f * m
        val kMax = 2400f * m
        val w = ArrayList<E>()
        w.add(makeTower(0, 3.5f, 6.5f, pMax, true, m))
        w.add(makeTower(0, 14.5f, 6.5f, pMax, true, m))
        w.add(makeTower(0, 9f, 2.5f, kMax, false, m))
        w.add(makeTower(1, 3.5f, 25.5f, pMax, true, m))
        w.add(makeTower(1, 14.5f, 25.5f, pMax, true, m))
        w.add(makeTower(1, 9f, 29.5f, kMax, false, m))
        val brains = arrayOf(this, other)
        val unitMap = HashMap<String, CrUnit>()
        for (u in data.units) unitMap[u.name] = u
        val hands = Array(2) { ArrayList<String>() }
        val queues = Array(2) { java.util.ArrayDeque<String>() }
        for (s in 0..1) {
            val d = ArrayList<String>(if (s == 0) deckA else deckB)
            d.shuffle(rng)
            for (i in d.indices) if (i < 4) hands[s].add(d[i]) else queues[s].addLast(d[i])
            if (hands[s].size < 4 || queues[s].isEmpty()) return null
        }
        val elixir = floatArrayOf(5f, 5f)
        val nextDecide = floatArrayOf(1f, 1.4f)
        val dt = 0.25f
        var t = 0f
        var steps = 0
        var done = false
        while (t < 300f && !done) {
            if (System.currentTimeMillis() > deadlineMs) return null
            // Elixir: single for two minutes, then double (the whole of overtime is double or better).
            val rate = if (t >= 120f) 1f / 1.4f else 1f / 2.8f
            for (s in 0..1) elixir[s] = Math.min(10f, elixir[s] + rate * dt)
            val timeLeft = if (t < 180f) (180f - t).toInt() else 0
            for (s in 0..1) {
                if (t < nextDecide[s]) continue
                nextDecide[s] = t + 0.8f + rng.nextFloat() * 0.5f
                val st = selfView(w, s, hands[s], queues[s].peekFirst(), elixir[s], timeLeft, t >= 180f, data, unitMap)
                val guess = (elixir[1 - s] + (rng.nextFloat() - 0.5f) * 2f).coerceIn(0f, 10f)
                val play = (try { brains[s].choose(st, null, guess, null) } catch (e: Throwable) { null }) ?: continue
                if (play.handIndex !in 0..3 || play.tx !in 0..17 || play.ty !in 0..31) continue
                val name = hands[s][play.handIndex]
                val info = cards[name] ?: continue
                if (info.cost > elixir[s]) continue
                val wx = if (s == 0) play.tx + 0.5f else 17.5f - play.tx
                val wy = if (s == 0) play.ty + 0.5f else 31.5f - play.ty
                if (!spawnCard(w, name, wx, wy, m, s)) continue
                elixir[s] -= info.cost.toFloat()
                hands[s][play.handIndex] = queues[s].removeFirst()
                queues[s].addLast(name)
            }
            step(w, dt, m)
            steps++
            if (steps % 8 == 0) w.removeAll { !it.alive && !it.tower }
            t += dt
            val cA = crownsOf(w, 0)
            val cB = crownsOf(w, 1)
            if (cA >= 3 || cB >= 3) done = true
            if (t >= 180f && cA != cB) done = true
        }
        fun frac(side: Int): Float {
            var hp = 0f
            var mx = 0f
            for (e in w) if (e.tower && e.side == side) {
                hp += Math.max(e.hp, 0f)
                mx += e.maxHp
            }
            return if (mx > 0f) hp / mx else 0f
        }
        val cA = crownsOf(w, 0)
        val cB = crownsOf(w, 1)
        val score = ((cA - cB) / 3f + 0.35f * (frac(0) - frac(1))).coerceIn(-1f, 1f)
        return SelfPlayResult(score, cA, cB)
    }
}
