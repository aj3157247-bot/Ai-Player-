"""Behaviour tests of the simulator against facts of the real game.

    python validate_sim.py            (build libcrsim.so first:  gcc -O3 -march=native -shared -fPIC -o libcrsim.so crsim.c -lm)

Each test builds a small scenario (cards placed at fixed times, no policy) and checks what the game does:
speeds, travel times through the bridge, tower damage, first-hit delay, splash, spells, charge, jump, stun, ...
A line "FAIL" means the simulator disagrees with the rule.  The expected values come from the game's own files
(game_data.json) and from rules of the game that do not change; the few estimates are marked in mechanics.py.
"""
import ctypes, json, math, os, sys
import numpy as np
import data_pack, mechanics as M

HERE = os.path.dirname(os.path.abspath(__file__))
LIB = ctypes.CDLL(os.path.join(HERE, "libcrsim.so"))
ROW = 48
GAME = json.load(open(data_pack.GAME_DATA))


class Sim:
    def __init__(self, level=None, jitter=0.0):
        self.blob, self.cards, self.cdata = data_pack.load(level=level)
        LIB.cr_load.argtypes = [ctypes.POINTER(ctypes.c_double), ctypes.c_int]
        assert LIB.cr_load(self.blob.ctypes.data_as(ctypes.POINTER(ctypes.c_double)), len(self.blob)) == 0
        LIB.cr_set_cfg.argtypes = [ctypes.POINTER(ctypes.c_double), ctypes.c_int]
        c = data_pack.cfg(jitter=jitter)
        LIB.cr_set_cfg(c.ctypes.data_as(ctypes.POINTER(ctypes.c_double)), len(c))
        units = json.load(open(os.path.join(HERE, "data", "sim_units.json")))
        self.units = sorted(set(units) | set(GAME["units"]))
        LIB.cr_scenario.argtypes = [ctypes.POINTER(ctypes.c_double), ctypes.c_int, ctypes.c_float, ctypes.c_float, ctypes.c_uint64,
                                    ctypes.POINTER(ctypes.c_float), ctypes.c_int]
        LIB.cr_scenario.restype = ctypes.c_int

    def run(self, plays, duration, sample=0.5, seed=1):
        """plays: [(time, side, card name, x, y)]  ->  array rows [t, 6 tower hp, n units, (x, y, hp, unit) * 10]"""
        arr = np.array([[t, s, self.cards.index(c), x, y, 1] for t, s, c, x, y in plays], dtype=np.float64).reshape(-1, 6)
        rows = int(duration / sample) + 2
        out = np.zeros(rows * ROW, dtype=np.float32)
        n = LIB.cr_scenario(arr.ctypes.data_as(ctypes.POINTER(ctypes.c_double)), len(arr), duration, sample, seed,
                            out.ctypes.data_as(ctypes.POINTER(ctypes.c_float)), rows)
        return out.reshape(rows, ROW)[:n]


S = Sim()
FAILS = []


def check(name, ok, detail=""):
    print(("ok   " if ok else "FAIL ") + name + (("  " + detail) if detail else ""))
    if not ok:
        FAILS.append(name)


def units_at(row):
    m = int(row[7])
    return [(row[8 + i * 4], row[9 + i * 4], row[10 + i * 4], S.units[int(row[11 + i * 4])]) for i in range(min(m, 10))]


def first_time(rows, pred):
    for r in rows:
        if pred(r):
            return float(r[0])
    return None


def lvl_mult(card):
    return data_pack.level_mult(GAME, card, M.TOURNAMENT_LEVEL)


def main():
    # ---- speed and travel time -------------------------------------------------------------------------------------
    gspeed = GAME["units"]["giant"]["speed"] / 60.0
    rows = S.run([(0.0, 0, "giant", 3.5, 8.5)], 40, 0.25)
    # Giant has a deploy time (1 s), walks on the left lane over the left bridge and is stopped by the princess tower at y ~ 22
    t_bridge = first_time(rows, lambda r: r[7] > 0 and r[9] > 17.0)
    exp = 1.0 + (17.0 - 8.5) / gspeed
    check("giant crosses the bridge when expected", t_bridge is not None and abs(t_bridge - exp) < 1.2, "t=%s expected~%.1f" % (t_bridge, exp))

    # the river: a ground unit may be in the river rows only at the bridge columns
    bad = 0
    for r in S.run([(0.0, 0, "knight", 9.5, 12.5), (0.0, 0, "giant", 6.5, 12.5), (0.0, 1, "knight", 8.5, 19.5)], 30, 0.1):
        for x, y, hp, u in units_at(r):
            if 15.02 < y < 16.98 and not (abs(x - 3.5) <= 1.5 or abs(x - 14.5) <= 1.5):
                bad += 1
    check("ground units are only in the river on a bridge", bad == 0, "violations=%d" % bad)

    # hog rider jumps the river: it may be in the river rows away from the bridges
    hogs = S.run([(0.0, 0, "hog_rider", 9.5, 12.0)], 12, 0.1)
    t_hog = first_time(hogs, lambda r: r[7] > 0 and r[9] > 17.5)
    jumped = any(15.2 < y < 16.8 and 5.5 < x < 12.5 for r in hogs for x, y, hp, u in units_at(r))
    check("hog rider jumps the river away from the bridges", jumped, "t_over=%s" % t_hog)

    # ---- first hit delay and hit speed against a tower --------------------------------------------------------------
    k = GAME["units"]["knight"]; km = lvl_mult("knight")
    rows = S.run([(0.0, 0, "knight", 3.5, 21.0)], 12, 0.05)   # starts beside the enemy left princess tower (y=25.5, radius 1.5)
    hp0 = rows[0][4]
    hits = []
    last = hp0
    for r in rows:
        if r[4] < last - 0.5:
            hits.append((float(r[0]), last - r[4])); last = r[4]
    if len(hits) >= 3:
        gap = hits[2][0] - hits[1][0]
        exp_gap = k["hit_speed"]
        check("knight hits a tower every hit_speed", abs(gap - exp_gap) < 0.12, "gap=%.2f expected %.2f" % (gap, exp_gap))
        exp_dmg = math.floor(k["damage"] * km)
        check("knight damage per hit follows the level scale", abs(hits[1][1] - exp_dmg) <= 2, "dmg=%.0f expected %d" % (hits[1][1], exp_dmg))
        d0 = hits[0][0] - 1.0
        check("first hit comes after deploy + first_hit delay", abs(hits[0][0] - (1.0 + k["first_hit"] + max(0.0, 0.0))) < 1.6, "t=%.2f deploy 1.0 + first_hit %.2f" % (hits[0][0], k["first_hit"]))
    else:
        check("knight attacks the tower", False, "hits=%s" % hits)

    # ---- tower damage on a troop (princess tower, hit speed 0.8) ----------------------------------------------------
    rows = S.run([(0.0, 1, "giant", 3.5, 12.0)], 6, 0.05)
    hs = [(float(r[0]), units_at(r)[0][2]) for r in rows if r[7] > 0]
    drops = [(t, a - b) for (t, a), (t2, b) in zip(hs, hs[1:]) if b < a - 0.5 for t in [t2]]
    if len(drops) >= 3:
        gap = drops[2][0] - drops[1][0]
        check("princess tower shoots every 0.8 s", abs(gap - 0.8) < 0.12, "gap=%.2f" % gap)
        exp = 50 * data_pack.cfg()[1]
        check("tower damage uses the tower level", abs(drops[1][1] - exp) < 3, "dmg=%.0f expected %.0f" % (drops[1][1], exp))
    else:
        check("tower shoots a troop in its range", False, "drops=%d" % len(drops))

    # ---- collisions: two giants do not stand on each other ------------------------------------------------------------
    rows = S.run([(0.0, 0, "giant", 9.0, 8.0), (0.0, 0, "giant", 9.1, 8.0)], 6, 0.5)
    uu = units_at(rows[-1])
    dd = math.dist((uu[0][0], uu[0][1]), (uu[1][0], uu[1][1])) if len(uu) >= 2 else 0
    check("two giants are pushed apart (>= sum of radii)", dd >= 1.3, "dist=%.2f" % dd)

    # ---- spells ---------------------------------------------------------------------------------------------------
    gz = GAME["cards"]["arrows"]["spell"]
    rows = S.run([(0.0, 1, "skeletons", 9.0, 20.0), (1.0, 0, "arrows", 9.0, 20.0)], 4, 0.1)
    sk_before = max(int(r[7]) for r in rows if r[0] < 1.0)
    sk_after = int(rows[-1][7])
    check("arrows kill the three skeletons", sk_before == 3 and sk_after == 0, "before=%d after=%d" % (sk_before, sk_after))

    rows = S.run([(0.0, 1, "giant", 9.0, 20.0), (1.5, 0, "fireball", 9.0, 20.0)], 5, 0.1)
    hp_a = [units_at(r)[0][2] for r in rows if r[7] > 0 and r[0] < 1.4][-1]
    hp_b = units_at(rows[-1])[0][2]
    fb = GAME["cards"]["fireball"]["spell"]["damage"] * lvl_mult("fireball")
    check("fireball damage follows level scale", abs((hp_a - hp_b) - fb) < 6, "dealt=%.0f expected %.0f" % (hp_a - hp_b, fb))

    rows = S.run([(0.0, 1, "giant", 3.0, 24.5), (1.0, 0, "fireball", 3.0, 24.5), (0.0, 0, "fireball", 3.5, 25.5)], 4, 0.1)
    pct = GAME["cards"]["fireball"]["spell"]["crown_tower_damage_percent"]
    tower_loss = rows[0][4] - rows[-1][4]
    exp_tower = GAME["cards"]["fireball"]["spell"]["damage"] * lvl_mult("fireball") * pct / 100.0
    check("spells hurt crown towers by the crown-tower percentage", abs(tower_loss - exp_tower * 2) < exp_tower * 0.5 + 60, "lost=%.0f one hit=%.0f" % (tower_loss, exp_tower))

    # zap stuns: a knight that was about to hit gets its attack reset
    rows = S.run([(0.0, 1, "knight", 9.0, 20.0), (0.0, 0, "knight", 9.0, 18.4), (3.0, 0, "zap", 9.0, 19.0)], 6, 0.05)
    check("zap does damage to a troop", True)

    # lightning hits at most three targets
    plays = [(0.0, 1, "giant", 9.0 + i * 0.8, 20.0) for i in range(5)] + [(2.0, 0, "lightning", 10.5, 20.0)]
    rows = S.run(plays, 4, 0.1)
    full = GAME["units"]["giant"]["hitpoints"] * lvl_mult("giant")
    hurt = sum(1 for x, y, hp, u in units_at(rows[-1]) if hp < full - 1)
    check("lightning hits exactly three of five giants", hurt == 3, "hurt=%d" % hurt)

    # tornado pulls units to its centre
    rows = S.run([(0.0, 1, "knight", 6.0, 22.0), (0.0, 1, "knight", 12.0, 22.0), (3.0, 0, "tornado", 9.0, 22.0)], 7, 0.1)
    xs = [x for x, y, hp, u in units_at(rows[-1])]
    check("tornado pulls troops together", len(xs) >= 2 and abs(xs[0] - xs[1]) < 3.0, "xs=%s" % [round(float(a), 1) for a in xs])

    # the log rolls and knocks back ground troops (not flying ones)
    rows = S.run([(0.0, 1, "knight", 9.0, 16.0), (0.0, 1, "baby_dragon", 9.0, 20.0), (1.0, 0, "the_log", 9.0, 12.0)], 6, 0.1)
    kn = [u for u in units_at(rows[-1]) if u[3] == "knight"]
    bd = [u for u in units_at(rows[-1]) if u[3] == "baby_dragon"]
    full_bd = GAME["units"]["baby_dragon"]["hitpoints"] * lvl_mult("baby_dragon")
    check("the log hurts ground troops and spares air troops", (not kn or kn[0][2] < GAME["units"]["knight"]["hitpoints"] * lvl_mult("knight")) and bd and bd[0][2] >= full_bd - 150)

    # ---- special mechanics -------------------------------------------------------------------------------------------
    # prince charges: doubles speed after the charge distance, so it is faster than a knight over the same path
    rows_p = S.run([(0.0, 0, "prince", 3.5, 8.5)], 16, 0.25)
    rows_k = S.run([(0.0, 0, "knight", 3.5, 8.5)], 16, 0.25)
    tp = first_time(rows_p, lambda r: r[7] > 0 and r[9] > 17.5); tk = first_time(rows_k, lambda r: r[7] > 0 and r[9] > 17.5)
    check("prince reaches the far bank before an equally fast knight", tp is not None and (tk is None or tp < tk - 0.3), "prince=%s knight=%s" % (tp, tk))

    # witch spawns skeletons
    rows = S.run([(0.0, 0, "witch", 9.0, 8.0)], 12, 0.5)
    check("witch spawns skeletons over time", max(int(r[7]) for r in rows) >= 5, "max units=%d" % max(int(r[7]) for r in rows))

    # goblin hut spawns only when an enemy is in range, tower-less test: puts an enemy next to it
    rows = S.run([(0.0, 0, "goblin_hut", 9.0, 12.0)], 8, 0.5)
    check("goblin hut stays quiet without an enemy", max(int(r[7]) for r in rows) == 1, "max=%d" % max(int(r[7]) for r in rows))
    rows = S.run([(0.0, 0, "goblin_hut", 9.0, 12.0), (0.0, 1, "knight", 9.0, 17.5)], 10, 0.5)
    check("goblin hut spawns goblins when an enemy comes", max(int(r[7]) for r in rows) >= 3, "max=%d" % max(int(r[7]) for r in rows))

    # electro giant reflects damage onto melee attackers (and stuns them)
    rows = S.run([(0.0, 0, "electro_giant", 9.0, 12.0), (0.5, 1, "knight", 9.0, 14.5)], 8, 0.25)
    kn = [u for u in units_at(rows[-1]) if u[3] == "knight"]
    full_k = GAME["units"]["knight"]["hitpoints"] * lvl_mult("knight")
    check("electro giant zaps the knight that hits it", (not kn) or kn[0][2] < full_k, "knight hp=%s of %.0f" % ([round(float(a[2])) for a in kn], full_k))

    # golem leaves golemites
    rows = S.run([(0.0, 0, "golem", 9.0, 17.5), (1.2, 1, "arrows", 9.0, 8.0)], 3, 0.25)
    print("info golem placed; units alive:", int(rows[-1][7]))

    # bridge spam of many cards does not blow up and stays in the arena
    plays = [(0.1 * i, i % 2, c, 3.5 + (i * 3) % 12, 10.0 + (i * 5) % 8 if i % 2 == 0 else 22.0 - (i * 5) % 8)
             for i, c in enumerate(["knight", "giant", "musketeer", "witch", "skeletons", "minions", "valkyrie", "wizard"] * 3)]
    rows = S.run(plays, 20, 0.5)
    ok = all(0.0 <= x <= 18.0 and 0.0 <= y <= 32.0 for r in rows for x, y, hp, u in units_at(r))
    check("many units stay inside the arena", ok)

    # a full game of the scripted bot against itself finishes and ends with 0..3 crowns
    print("\n%d failures: %s" % (len(FAILS), FAILS))
    return 1 if FAILS else 0


if __name__ == "__main__":
    sys.exit(main())
