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

    @Volatile var lastExplain: String = ""
        private set

    init {
        val uo = JSONObject(ctx.assets.open("crbot/sim_units.json").use { String(it.readBytes(), Charsets.UTF_8) })
        val keys = uo.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val o = uo.getJSONObject(k)
            val spo = o.optJSONObject("sp")
            val sp = if (spo == null) null else SimSpawn(spo.getInt("n"), spo.optString("u", ""), spo.getDouble("i").toFloat())
            units[k] = SimStats(
                o.getDouble("hp").toFloat(), o.getDouble("dmg").toFloat(), o.getDouble("hs").toFloat(), o.getDouble("fh").toFloat(),
                o.getDouble("spd").toFloat(), o.getDouble("rng").toFloat(), o.getDouble("sight").toFloat(),
                o.getBoolean("fly"), o.getBoolean("bld"), o.getBoolean("air"), o.getBoolean("gnd"), o.getBoolean("onlyB"),
                o.getDouble("area").toFloat(), o.getDouble("life").toFloat(), o.getDouble("deploy").toFloat(), sp
            )
        }
        val co = JSONObject(ctx.assets.open("crbot/sim_cards.json").use { String(it.readBytes(), Charsets.UTF_8) })
        val ck = co.keys()
        while (ck.hasNext()) {
            val k = ck.next()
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
            if (total > 0) for (s in list) {
                val v = cost.toFloat() / total
                val cur = value[s.first]
                if (s.first.isNotEmpty() && (cur == null || v < cur)) value[s.first] = v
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

    private fun dist(a: E, x: Float, y: Float): Float = Math.hypot((a.x - x).toDouble(), (a.y - y).toDouble()).toFloat()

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
            val len = Math.hypot(dx.toDouble(), dy.toDouble()).toFloat()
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

    private fun spawnCard(w: ArrayList<E>, name: String, tx: Float, ty: Float, m: Float): Boolean {
        val c = cards[name] ?: return false
        if (c.type == "spell") {
            if (c.spellDmg <= 0f) return false
            val dmg = c.spellDmg * m
            for (o in w) {
                if (o.side == 0 || !o.alive) continue
                if (dist(o, tx, ty) > c.spellR + 0.5f) continue
                o.hp -= if (o.tower) dmg * c.towerPct / 100f else dmg
            }
            return true
        }
        var any = false
        for (s in c.summons) {
            if (s.first.isEmpty()) continue
            for (i in 0 until s.second) {
                val ox = (i - (s.second - 1) / 2f) * 0.55f
                val e = makeUnit(0, s.first, tx + ox, ty, m, 1.0f)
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
    fun matchup(cardName: String, group: List<CrDet>, m: Float): Float {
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
        for (d in group) {
            val e = units[d.unit.name] ?: continue
            if (e.spd > 0f) {
                speedSum += e.spd
                speedN++
            }
            eHp += e.hp
            eValue += valueOf(d.unit.name)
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
            for (d in group) {
                val e = units[d.unit.name] ?: continue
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
        var ranged = false
        var splash = false
        for (s in info.summons) {
            val u = units[s.first] ?: continue
            if (u.bld) bld = true
            if (u.rng >= 4f) ranged = true
            if (u.area > 0f) splash = true
        }
        val fast = closest.unit.name in fastNames
        val tx: Int
        val ty: Int
        if (bld) {
            tx = if (left) 8 else 9
            ty = 9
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
            if (mu > bestMu) {
                bestMu = mu
                best = CrPlay(i, t[0], t[1], "دفاع " + card.name)
            }
        }
        if (best != null) lastExplain = "مغز: دفاع اجباری " + st.hand[best.handIndex]?.name + " (%.1f)".format(bestMu)
        return best
    }

    /** The best play by simulation, or null when nothing gains enough (then it is better to wait). */
    fun choose(st: CrState, learned: CrPlay?, enemyElixir: Float = 5f): CrPlay? {
        lastExplain = ""
        val ply = ArrayList<Int>()
        for (i in 0..3) {
            val c = st.hand[i] ?: continue
            if (st.ready[i] && st.elixir >= c.cost && cards.containsKey(c.name)) ply.add(i)
        }
        if (ply.isEmpty()) return null
        val m = levelOf(st)
        val base = buildWorld(st, m)
        val threats = st.enemies.filter { it.ty <= 18 || (it.ty <= 23 && it.unit.name in fastNames) }
        val threat = threats.isNotEmpty()
        val group: List<CrDet> = if (threat) mainGroup(threats) else emptyList()
        val dbl = st.overtime || (st.timeLeft in 0..60)
        // An opponent who has just spent his elixir cannot answer: punish him sooner.
        val punish = enemyElixir <= 3.5f
        val reserve = if (dbl) 4 else if (punish) 5 else 6
        if (!threat && st.elixir < reserve) return null
        val baseRun = copy(base)
        run(baseRun, 8f, m)
        val baseScore = score(baseRun)

        val tiles = CrActions.placeableTiles(st)
        val tileSet = HashSet<Int>()
        for (t in tiles) tileSet.add(t[1] * 18 + t[0])
        var best: CrPlay? = null
        var bestNet = 0f
        var bestNote = ""
        for (i in ply) {
            val card = st.hand[i]!!
            val info = cards[card.name]!!
            val mu = if (info.type != "spell" && group.isNotEmpty()) matchup(card.name, group, m) else 1f
            val hold = if (threat) 0f else holdPenalty(card.name, st)
            val seenPlaces: List<FloatArray> = if (info.type == "spell") emptyList<FloatArray>() else CrPlayMemory.placements(st, card.name)
            val cand = ArrayList<IntArray>()
            if (info.type == "spell") {
                val seen = HashSet<Int>()
                for (e in st.enemies) {
                    val cy = (e.ty - 1).coerceIn(0, 31)
                    if (seen.add(cy * 18 + e.tx)) cand.add(intArrayOf(e.tx, cy))
                    if (cand.size >= 6) break
                }
                if (st.towers["left_enemy_princess"] != 0f) cand.add(intArrayOf(3, 25))
                if (st.towers["right_enemy_princess"] != 0f) cand.add(intArrayOf(14, 25))
            } else {
                val pre = listOf(
                    intArrayOf(5, 8), intArrayOf(5, 10), intArrayOf(5, 12), intArrayOf(12, 8), intArrayOf(12, 10), intArrayOf(12, 12),
                    intArrayOf(8, 9), intArrayOf(9, 9), intArrayOf(8, 6), intArrayOf(9, 6),
                    intArrayOf(3, 14), intArrayOf(14, 14), intArrayOf(3, 12), intArrayOf(14, 12), intArrayOf(7, 13), intArrayOf(10, 13)
                )
                for (p in pre) if ((p[1] * 18 + p[0]) in tileSet) cand.add(p)
                var added = 0
                for (e in st.enemies.sortedBy { it.ty }) {
                    if (e.ty > 16) break
                    val p = intArrayOf(e.tx.coerceIn(1, 16), (e.ty - 2).coerceIn(5, 13))
                    if ((p[1] * 18 + p[0]) in tileSet) {
                        cand.add(p)
                        added++
                    }
                    if (added >= 3) break
                }
                if (threat) defenseTile(card.name, info, group, tileSet)?.let { cand.add(it) }
                if (learned != null && learned.handIndex == i) cand.add(intArrayOf(learned.tx, learned.ty))
                for (pl in seenPlaces) {
                    val sx = pl[0].toInt()
                    val sy = pl[1].toInt()
                    if ((sy * 18 + sx) in tileSet) cand.add(intArrayOf(sx, sy))
                }
            }
            for (p in cand) {
                val w = copy(base)
                if (!spawnCard(w, card.name, p[0] + 0.5f, p[1] + 0.5f, m)) continue
                run(w, 8f, m)
                // A unit that stays alive is worth half its cost by the score; a spell leaves nothing behind.
                var net = score(w) - baseScore - (if (info.type == "spell") 0.8f else 0.5f) * card.cost
                // The counter: a card that beats what is coming gains, one that cannot even hit it loses.
                if (group.isNotEmpty() && info.type != "spell") {
                    net += 1.8f * (Math.min(mu, 3f) - 1f)
                    if (mu < 0.25f) net -= 2f
                }
                net -= hold
                if (learned != null && learned.handIndex == i && Math.abs(learned.tx - p[0]) + Math.abs(learned.ty - p[1]) <= 3) net += 1.5f
                for (pl in seenPlaces) {
                    if (Math.abs(pl[0] - p[0]) + Math.abs(pl[1] - p[1]) <= 2f) {
                        net += 0.6f * Math.min(pl[2], 2f)
                        break
                    }
                }
                // Spending elixir with nothing to answer needs a real gain.
                val need = 0.1f * card.cost + (if (threat) 0.2f else if (punish) 0.6f else 0.9f)
                if (net >= need && net > bestNet) {
                    bestNet = net
                    best = CrPlay(i, p[0], p[1], (if (threat) "دفاع مغز " else "حمله مغز ") + card.name)
                    bestNote = card.name + " (" + p[0] + "," + p[1] + ") +" + "%.1f".format(net)
                }
            }
        }
        if (best != null) {
            lastExplain = "مغز: $bestNote"
            return best
        }
        if (threat) {
            val forced = defend(st, ply, group, m, tileSet)
            if (forced != null) return forced
        }
        lastExplain = "مغز: بازی نکردن بهتر است"
        return null
    }
}
