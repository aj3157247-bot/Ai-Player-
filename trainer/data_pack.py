"""Packs the app's sim_units.json / sim_cards.json into the flat array the C simulator reads.

The same numbers (and the same card feature formulas) are used by the app (CrNeural.kt), so a policy trained here
sees a card in the phone exactly as it saw it in training."""
import json, os
import numpy as np
import mechanics as M

HERE = os.path.dirname(os.path.abspath(__file__))
LV = 2.2
WIN_CON = {"giant", "golem", "royal_giant", "lava_hound", "pekka", "mega_knight", "electro_giant", "goblin_giant",
           "giant_skeleton", "rune_giant", "elixir_golem", "hog_rider", "balloon", "ram_rider", "battle_ram",
           "royal_hogs", "prince", "dark_prince", "miner", "wall_breakers", "goblin_drill", "goblin_barrel",
           "graveyard", "mortar", "x_bow", "skeleton_barrel", "boss_bandit", "goblin_machine", "goblinstein"}


def card_features(card, units):
    """[hp, dps, range, speed, air, splash, buildings-only, spawner] of a card (same formula as the Kotlin side)."""
    hpsum = dps = maxr = 0.0
    spd = []
    air = splash = onlyb = spawner = 0
    for s in card["summons"]:
        u = units.get(s["u"])
        if not u:
            continue
        n = s["n"]
        hpsum += n * u["hp"]
        dps += n * u["dmg"] / max(u["hs"], 0.1)
        maxr = max(maxr, u["rng"])
        spd.append(u["spd"])
        air |= 1 if u["air"] else 0
        splash |= 1 if u["area"] > 0 else 0
        onlyb |= 1 if u["onlyB"] else 0
        spawner |= 1 if (u.get("sp") and u["sp"].get("u") and u["sp"].get("i")) else 0
    sp = card.get("spell")
    if card["type"] == "spell" and sp and sp.get("dmg"):
        dps += sp["dmg"]
        maxr = max(maxr, sp.get("r") or 0.0)
    return [min(3.0, hpsum * LV / 3000.0), min(3.0, dps * LV / 400.0), maxr / 10.0,
            (sum(spd) / len(spd) if spd else 0.0) / 3.0, float(air), float(splash), float(onlyb), float(spawner)]


UNIT_FIELDS = ["hp", "dmg", "hs", "fh", "spd", "rng", "sight", "rad", "mass", "area", "life", "deploy", "shield",
               "fly", "bld", "air", "gnd", "onlyB", "spN", "spU", "spInt", "spFirst", "dsN", "dsU", "ddmg", "ddrad",
               "proj", "stun", "kb", "jump", "kami", "chd", "chspd", "chdmg", "refl", "value", "spNeed", "pierce", "s1", "s2"]
CARD_FIELDS = ["cost", "type", "spDmg", "spR", "tpct", "maxT", "nsum", "su0", "su1", "su2", "su3", "sn0", "sn1", "sn2", "sn3",
               "f0", "f1", "f2", "f3", "f4", "f5", "f6", "f7", "lm", "waves", "wgap", "delay", "stun", "kb", "pull", "dur",
               "dot", "line", "spawnOver", "gndOnly", "linespd", "freeze", "s1", "s2", "s3"]
US, CS = len(UNIT_FIELDS), len(CARD_FIELDS)
assert US == 40 and CS == 40


def level_mult(game, card_name, display_level):
    """Stat multiplier of a card shown at `display_level`: the game stores level-1 numbers and a table by rarity."""
    c = game["cards"].get(card_name)
    mult = game["multipliers"]
    minl = game["rarities"].get(c["rarity"] if c else "common", {"min_level": 1})["min_level"]
    internal = max(1, min(len(mult), display_level - minl + 1))
    return mult[internal - 1] / 100.0


def cfg(game=None, tower_hp=None, tower_dmg=None, start=None, jitter=0.0, speed_jit=0.0, tiebreak=1.0):
    """Settings for cr_set_cfg: [tower hp mult, tower dmg mult, start elixir, strength jitter, speed jitter, tower shot speed, tiebreak]."""
    game = game or json.load(open(GAME_DATA))
    st = start if start is not None else (M.START_ELIXIR if M.START_ELIXIR is not None else game["elixir"]["starting"])
    return np.array([tower_hp or M.TOWER_HP_MULT, tower_dmg or M.TOWER_DMG_MULT, st, jitter, speed_jit,
                     M.TOWER_PROJECTILE_SPEED, tiebreak], dtype=np.float64)


def _calib():
    p = os.path.join(HERE, "data", "calibration.json")
    return json.load(open(p)) if os.path.exists(p) else {}


CALIB = _calib()
GAME_DATA = os.path.join(os.path.dirname(HERE), "clashroyalebuildabot", "data", "game_data.json")


def _unit_row(name, gu, game, units_idx, value, sim_sp=None):
    mech = M.UNIT.get(name, {})
    r = dict.fromkeys(UNIT_FIELDS, 0.0)
    g = lambda k, d=0.0: (gu.get(k) if gu.get(k) is not None else d)
    rng = g("range")
    r["hp"] = g("hitpoints", 1.0); r["dmg"] = g("damage"); r["hs"] = g("hit_speed", 1.0); r["fh"] = g("first_hit")
    r["spd"] = g("speed") / 60.0 * CALIB.get("speed_scale", {}).get(name, 1.0); r["rng"] = rng; r["sight"] = g("sight_range", rng); r["rad"] = g("collision_radius", 0.5)
    r["mass"] = g("mass"); r["area"] = g("area_damage_radius"); r["life"] = g("lifetime"); r["deploy"] = g("deploy_time", 1.0)
    r["shield"] = g("shield_hitpoints")
    r["fly"] = 1.0 if gu.get("flying") else 0.0; r["bld"] = 1.0 if gu.get("building") else 0.0
    r["air"] = 1.0 if gu.get("attacks_air") else 0.0; r["gnd"] = 1.0 if gu.get("attacks_ground") else 0.0
    r["onlyB"] = 1.0 if gu.get("targets_only_buildings") else 0.0
    sp = gu.get("spawns") or {}
    if not sp.get("unit") and sim_sp and sim_sp.get("u"):   # spawners the game files do not list (Goblin Hut, Furnace): the app's table
        sp = {"unit": sim_sp["u"], "count": sim_sp["n"], "interval": sim_sp["i"]}
    if sp.get("unit") in units_idx and sp.get("interval"):
        r["spN"] = float(sp["count"]); r["spU"] = float(units_idx[sp["unit"]]); r["spInt"] = float(sp["interval"])
        r["spFirst"] = float(mech.get("spfirst", min(r["spInt"], 1.5)))
    else:
        r["spU"] = -1.0
    ds = gu.get("death_spawns") or {}
    if ds.get("unit") in units_idx:
        r["dsN"] = float(ds["count"]); r["dsU"] = float(units_idx[ds["unit"]])
    else:
        r["dsU"] = -1.0
    ranged = rng > M.MELEE_MAX
    r["proj"] = float(M.PROJECTILE.get(name, M.DEFAULT_RANGED_PROJECTILE if ranged else 0.0))
    r["stun"] = float(mech.get("stun", 0.0)); r["kb"] = float(mech.get("kb", 0.0))
    r["jump"] = float(mech.get("jump", 0)); r["kami"] = float(mech.get("kami", 0))
    ch = mech.get("charge")
    if ch:
        r["chd"], r["chspd"], r["chdmg"] = ch
    r["refl"] = float(mech.get("reflect", 0.0)); r["spNeed"] = float(mech.get("spneed", 0))
    r["ddmg"] = float(mech.get("ddmg", 0.0)); r["ddrad"] = float(mech.get("ddrad", 0.0))
    r["value"] = float(value.get(name, 0.35))
    if r["bld"]:
        r["gnd"] = r["gnd"] or 1.0 if r["dmg"] > 0 else 0.0
    return [float(r[k]) for k in UNIT_FIELDS]


def load(data_dir=None, level=None, levels=None):
    """Packs the simulator's data. `level`: display level of every card (default tournament standard 11);
    `levels`: optional {card: level} overrides (your real card levels)."""
    d = data_dir or os.path.join(HERE, "data")
    game = json.load(open(GAME_DATA))
    units = json.load(open(os.path.join(d, "sim_units.json")))      # kept for the network's card features (app compatible)
    cards = json.load(open(os.path.join(d, "sim_cards.json")))
    known = {c["name"] for c in json.load(open(os.path.join(d, "cards.json")))}
    level = level or M.TOURNAMENT_LEVEL
    levels = levels or {}
    if os.path.exists(os.path.join(d, "levels.json")):
        levels = {**json.load(open(os.path.join(d, "levels.json"))), **levels}
    unit_names = sorted(set(units) | set(game["units"]))
    uidx = {n: i for i, n in enumerate(unit_names)}
    card_names = []
    for n in sorted(cards):
        c = cards[n]
        if n not in known:
            continue
        sp = c.get("spell") or {}
        gcs = game["cards"].get(n, {}).get("spell") or {}
        has_effect = n in M.SPELL
        simulable = (c["type"] == "spell" and ((sp.get("dmg") or 0) > 0 or (gcs.get("damage") or 0) > 0 or has_effect
                                               or any(s["u"] in uidx for s in c["summons"]))) or \
                    (c["type"] != "spell" and any(s["u"] in uidx for s in c["summons"]))
        if simulable and len(c["summons"]) <= 4:
            card_names.append(n)
    # unit value: the smallest card cost per unit it comes in (same rule as the app's brain)
    value = {}
    for n, c in cards.items():
        total = sum(s["n"] for s in c["summons"])
        if total > 0:
            for s in c["summons"]:
                v = c["cost"] / total
                if s["u"] and (s["u"] not in value or v < value[s["u"]]):
                    value[s["u"]] = v
    blob = [float(len(unit_names)), float(len(card_names)), float(US), float(CS)]
    for n in unit_names:
        gu = game["units"].get(n)
        if gu is None:   # a unit only the app's table knows: build a row from it
            su = units[n]
            gu = {"hitpoints": su["hp"], "damage": su["dmg"], "hit_speed": su["hs"], "first_hit": su["fh"], "speed": su["spd"] * 60,
                  "range": su["rng"], "sight_range": su["sight"], "collision_radius": 0.5, "mass": 5, "area_damage_radius": su["area"],
                  "lifetime": su["life"] or None, "deploy_time": su["deploy"], "flying": su["fly"], "building": su["bld"],
                  "attacks_air": su["air"], "attacks_ground": su["gnd"], "targets_only_buildings": su["onlyB"]}
        blob += _unit_row(n, gu, game, uidx, value, (units.get(n) or {}).get("sp"))
    for n in card_names:
        c = cards[n]
        gc = game["cards"].get(n) or {}
        gs = gc.get("spell") or {}
        sp = c.get("spell") or {}
        mech = M.SPELL.get(n, {})
        row = dict.fromkeys(CARD_FIELDS, 0.0)
        row["cost"] = float(c["cost"]); row["type"] = float({"troop": 0, "spell": 1, "building": 2}[c["type"]])
        dmg = gs.get("damage") if gs.get("damage") is not None else (sp.get("dmg") or 0.0)
        row["spDmg"] = float(dmg or 0.0)
        row["spR"] = float(gs.get("radius") or sp.get("r") or 0.0)
        tower = mech.get("tower_pct", gs.get("crown_tower_damage_percent", sp.get("tower")))
        row["tpct"] = float(100.0 if tower is None else tower)
        row["maxT"] = float(mech.get("maxt", 3 if n == "lightning" else 0))
        row["nsum"] = float(len(c["summons"]))
        su = [float(uidx.get(s["u"], -1)) for s in c["summons"]] + [-1.0] * 4
        sn = [float(s["n"]) for s in c["summons"]] + [0.0] * 4
        for k in range(4):
            row["su%d" % k] = su[k]; row["sn%d" % k] = sn[k]
        feats = card_features(c, units)
        for k in range(8):
            row["f%d" % k] = feats[k]
        row["lm"] = level_mult(game, n, levels.get(n, level))
        row["waves"] = float(mech.get("waves", gs.get("waves") or 1)) if c["type"] == "spell" else 0.0
        row["wgap"] = float(mech.get("wgap", 0.2)); row["delay"] = float(mech.get("delay", 0.8 if c["type"] == "spell" else 0.0))
        row["stun"] = float(mech.get("stun", 0.0)); row["kb"] = float(mech.get("kb", 0.0)); row["pull"] = float(mech.get("pull", 0.0))
        row["dur"] = float(mech.get("dur", 0.0)); row["dot"] = float(mech.get("dot", 0.0))
        row["line"] = float(mech.get("line", 0.0)); row["linespd"] = float(mech.get("linespd", 8.0))
        row["gndOnly"] = float(mech.get("gnd", 0))
        if "over" in mech:
            row["spawnOver"] = float(mech["over"]); row["su0"] = float(uidx[mech["unit"]]); row["sn0"] = float(mech["count"]); row["nsum"] = 1.0
        blob += [float(row[k]) for k in CARD_FIELDS]
    return np.array(blob, dtype=np.float64), card_names, cards


def random_deck(pool_idx, names, rng, cards, mine=None):
    """Eight card indices: a win condition (sometimes two), up to two spells, troops for the rest."""
    deck = []
    wins = [i for i in pool_idx if names[i] in WIN_CON]
    spells = [i for i in pool_idx if cards[names[i]]["type"] == "spell"]
    troops = [i for i in pool_idx if names[i] not in WIN_CON and cards[names[i]]["type"] != "spell"]
    rng.shuffle(wins); rng.shuffle(spells); rng.shuffle(troops)
    if wins:
        deck.append(wins[0])
    if len(wins) > 1 and rng.random() < 0.3:
        deck.append(wins[1])
    for s in spells[:2]:
        if s not in deck and len(deck) < 8:
            deck.append(s)
    for t in troops:
        if len(deck) < 8 and t not in deck:
            deck.append(t)
    rest = list(pool_idx)
    rng.shuffle(rest)
    for t in rest:
        if len(deck) < 8 and t not in deck:
            deck.append(t)
    return deck[:8]
