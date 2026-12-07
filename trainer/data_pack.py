"""Packs the app's sim_units.json / sim_cards.json into the flat array the C simulator reads.

The same numbers (and the same card feature formulas) are used by the app (CrNeural.kt), so a policy trained here
sees a card in the phone exactly as it saw it in training."""
import json, os
import numpy as np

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


def load(data_dir=None):
    d = data_dir or os.path.join(HERE, "data")
    units = json.load(open(os.path.join(d, "sim_units.json")))
    cards = json.load(open(os.path.join(d, "sim_cards.json")))
    known = {c["name"] for c in json.load(open(os.path.join(d, "cards.json")))}
    unit_names = sorted(units)
    uidx = {n: i for i, n in enumerate(unit_names)}
    card_names = []
    for n in sorted(cards):
        c = cards[n]
        if n not in known:
            continue
        sp = c.get("spell") or {}
        simulable = (c["type"] == "spell" and ((sp.get("dmg") or 0) > 0 or any(s["u"] in units for s in c["summons"]))) or \
                    (c["type"] != "spell" and any(s["u"] in units for s in c["summons"]))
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
    blob = [float(len(unit_names)), float(len(card_names))]
    for n in unit_names:
        u = units[n]
        sp = u.get("sp") or {}
        blob += [u["hp"], u["dmg"], u["hs"], u["fh"], u["spd"], u["rng"], u["sight"], float(u["fly"]), float(u["bld"]),
                 float(u["air"]), float(u["gnd"]), float(u["onlyB"]), u["area"], u["life"], u["deploy"], 0.6,
                 float(sp.get("n") or 0), float(uidx.get(sp.get("u"), -1)), float(sp.get("i") or 0.0), value.get(n, 0.35)]
    for n in card_names:
        c = cards[n]
        sp = c.get("spell") or {}
        typ = {"troop": 0, "spell": 1, "building": 2}[c["type"]]
        su = [float(uidx.get(s["u"], -1)) for s in c["summons"]] + [-1.0] * 4
        sn = [float(s["n"]) for s in c["summons"]] + [0.0] * 4
        tower = sp.get("tower")
        blob += [float(c["cost"]), float(typ), float(sp.get("dmg") or 0.0), float(sp.get("r") or 0.0),
                 float(100.0 if tower is None else tower), 3.0 if n == "lightning" else 0.0, float(len(c["summons"]))]
        blob += su[:4] + sn[:4] + card_features(c, units)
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
