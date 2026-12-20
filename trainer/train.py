"""Evolution-strategies training of the bot's neural policy in the fast simulator.

  python train.py --hours 10                      train for 10 hours (use all CPU cores)
  python train.py --hours 10 --deck graveyard,poison,goblinstein,barbarian_barrel,furnace,bomb_tower,electro_spirit,skeletons

Default deck: Electro Giant, Bowler, Baby Dragon, Goblin Hut, Barbarian Barrel, Tornado, Lightning, Witch.

Writes policy.json (the best policy so far, measured against the scripted player) and policy_last.json (resume point).
"""
import argparse, ctypes, json, multiprocessing as mp, os, random, sys, time
import numpy as np
import data_pack
from meta_decks import META

HERE = os.path.dirname(os.path.abspath(__file__))
# Your deck: the bot plays this deck in 90% of the training games, against many different decks (see meta_decks.py).
DEFAULT_DECK = "electro_giant,bowler,baby_dragon,goblin_hut,barbarian_barrel,tornado,lightning,witch"
LIB = None
CARD_NAMES = None
CARDS = None
NPARAM = NFEAT = 0


def init_worker():
    global LIB, CARD_NAMES, CARDS, NPARAM, NFEAT
    LIB = ctypes.CDLL(os.path.join(HERE, "libcrsim.so"))
    blob, CARD_NAMES, CARDS = data_pack.load()
    LIB.cr_load.argtypes = [ctypes.POINTER(ctypes.c_double), ctypes.c_int]
    LIB.cr_eval.argtypes = [ctypes.POINTER(ctypes.c_float), ctypes.c_int, ctypes.POINTER(ctypes.c_float),
                            ctypes.POINTER(ctypes.c_int), ctypes.c_int, ctypes.c_uint64, ctypes.POINTER(ctypes.c_float)]
    rc = LIB.cr_load(blob.ctypes.data_as(ctypes.POINTER(ctypes.c_double)), len(blob))
    if rc != 0:
        raise RuntimeError("cr_load failed %d" % rc)
    # simulator settings: tower levels, start elixir, domain randomisation (env CRSIM_JITTER / CRSIM_SPEED_JITTER)
    LIB.cr_set_cfg.argtypes = [ctypes.POINTER(ctypes.c_double), ctypes.c_int]
    c = data_pack.cfg(jitter=float(os.environ.get("CRSIM_JITTER", "0")), speed_jit=float(os.environ.get("CRSIM_SPEED_JITTER", "0")))
    LIB.cr_set_cfg(c.ctypes.data_as(ctypes.POINTER(ctypes.c_double)), len(c))
    NPARAM = LIB.cr_nparam()
    NFEAT = LIB.cr_nfeat()


def evaluate(job):
    thA, modeB, thB, decks, games, seed = job
    thA = np.ascontiguousarray(thA, dtype=np.float32)
    thB = np.ascontiguousarray(thB if thB is not None else thA, dtype=np.float32)
    decks = np.ascontiguousarray(decks, dtype=np.int32)
    out = np.zeros(4, dtype=np.float32)
    f = ctypes.POINTER(ctypes.c_float)
    LIB.cr_eval(thA.ctypes.data_as(f), modeB, thB.ctypes.data_as(f), decks.ctypes.data_as(ctypes.POINTER(ctypes.c_int)),
                games, ctypes.c_uint64(seed), out.ctypes.data_as(f))
    return out


def make_decks(rng, games, mine_idx, deck_share=0.35, meta_share=0.7, weights=None):
    """A plays your deck in deck_share of the games; the opponent plays a real meta deck in meta_share of them."""
    rows = []
    pool = list(range(len(CARD_NAMES)))
    meta = []
    for d in META.values():
        idx = [CARD_NAMES.index(c) for c in d if c in CARD_NAMES]
        if len(idx) == 8:
            meta.append(idx)
    for _ in range(games):
        a = mine_idx[:] if (mine_idx and rng.random() < deck_share) else data_pack.random_deck(pool, CARD_NAMES, rng, CARDS)
        b = rng.choices(meta, weights if weights and len(weights) == len(meta) else None)[0][:] if (meta and rng.random() < meta_share) else data_pack.random_deck(pool, CARD_NAMES, rng, CARDS)
        rows.append(a + b)
    return np.array(rows, dtype=np.int32)


def matchups(mapf, theta, mine, games=60):
    """Win rate of your deck against each meta deck (fixed seed, so runs are comparable)."""
    names, jobs = [], []
    for name, d in META.items():
        if all(c in CARD_NAMES for c in d):
            rows = np.array([mine + [CARD_NAMES.index(c) for c in d]] * games, dtype=np.int32)
            names.append(name)
            jobs.append((theta, 0, None, rows, games, 7))
    return {n: float(r[1]) for n, r in zip(names, mapf(evaluate, jobs))}


def save(path, theta, meta):
    json.dump({"version": 1, "F": NFEAT, "H": 24, "SF": 21, "theta": [float(x) for x in theta], "meta": meta}, open(path, "w"))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--hours", type=float, default=1.0)
    ap.add_argument("--pairs", type=int, default=24, help="antithetic pairs per generation")
    ap.add_argument("--games", type=int, default=6, help="games per candidate")
    ap.add_argument("--sigma", type=float, default=0.12)
    ap.add_argument("--lr", type=float, default=0.04)
    ap.add_argument("--deck", default=DEFAULT_DECK, help="comma separated card names of YOUR deck (default: your Electro Giant deck)")
    ap.add_argument("--workers", type=int, default=0)
    ap.add_argument("--deck-share", type=float, default=0.9, help="share of games in which the bot plays YOUR deck")
    ap.add_argument("--meta-share", type=float, default=0.7, help="share of games against real meta decks (the rest random)")
    ap.add_argument("--eval-games", type=int, default=600, help="games in the held-out check that decides which policy.json is kept (more = less lucky picks)")
    ap.add_argument("--seed", type=int, default=1)
    ap.add_argument("--jitter", type=float, default=0.06, help="random +-share on every card's strength per game (so the bot does not exploit tiny simulator errors)")
    ap.add_argument("--speed-jitter", type=float, default=0.05, help="random +-share on unit speeds per game")
    ap.add_argument("--max-gens", type=int, default=10 ** 9)
    ap.add_argument("--waste-pen", type=float, default=1.0, help="cost of elixir thrown away at 10 (0.0225 per elixir beyond 4, times this; 0 = off)")
    ap.add_argument("--out", default=HERE, help="folder for policy.json / policy_last.json (use a Google Drive folder on Colab)")
    a = ap.parse_args()
    os.environ["CRSIM_WASTE_PEN"] = str(a.waste_pen)
    os.environ["CRSIM_JITTER"] = str(a.jitter); os.environ["CRSIM_SPEED_JITTER"] = str(a.speed_jitter)
    init_worker()
    nw = a.workers or os.cpu_count() or 1
    pool = mp.Pool(nw, initializer=init_worker) if nw > 1 else None
    mapf = pool.map if pool else (lambda f, xs: [f(x) for x in xs])
    rng = random.Random(a.seed)
    nrng = np.random.RandomState(a.seed)
    mine = [CARD_NAMES.index(n) for n in a.deck.split(",") if n in CARD_NAMES] if a.deck else []
    if a.deck and len(mine) < 8:
        print("warning: only %d of your cards are known to the simulator: %s" % (len(mine), [n for n in a.deck.split(",") if n not in CARD_NAMES]))
        mine = []
    os.makedirs(a.out, exist_ok=True)
    path_last = os.path.join(a.out, "policy_last.json")
    if os.path.exists(path_last):
        saved = json.load(open(path_last))
        candidate = np.array(saved.get("theta", []), dtype=np.float64)
        if saved.get("F") == NFEAT and len(candidate) == NPARAM:
            theta = candidate
            print("resumed from compatible policy_last.json")
        else:
            theta = nrng.randn(NPARAM) * 0.15
            print("old model dimensions differ; starting a fresh model")
    else:
        theta = nrng.randn(NPARAM) * 0.15
    m = np.zeros(NPARAM); v = np.zeros(NPARAM); step = 0
    best = -9.0
    opp_theta = theta.copy()
    t0 = time.time(); end = t0 + a.hours * 3600
    games_total = 0; gen = 0
    print("params %d | workers %d | cards in simulator %d" % (NPARAM, nw, len(CARD_NAMES)), flush=True)
    weights = None
    while time.time() < end and gen < a.max_gens:
        gen += 1
        eps = nrng.randn(a.pairs, NPARAM)
        decks = make_decks(rng, a.games, mine, a.deck_share, a.meta_share, weights)
        seed = rng.randrange(1, 2 ** 31)
        jobs = []
        for i in range(a.pairs):
            for sgn in (1, -1):
                th = theta + sgn * a.sigma * eps[i]
                # half of the games against the scripted player, half against an older copy of ourselves
                jobs.append((th, 0, None, decks, a.games, seed))
                jobs.append((th, 1, opp_theta, decks, a.games, seed + 17))
        res = mapf(evaluate, jobs)
        games_total += len(jobs) * a.games
        fit = np.array([res[2 * k][0] + res[2 * k + 1][0] for k in range(2 * a.pairs)]) / 2.0
        diff = fit[0::2] - fit[1::2]
        ranks = np.argsort(np.argsort(fit)) / (len(fit) - 1.0) - 0.5
        rdiff = ranks[0::2] - ranks[1::2]
        grad = (rdiff[:, None] * eps).sum(axis=0) / (a.pairs * a.sigma)
        step += 1
        m = 0.9 * m + 0.1 * grad; v = 0.999 * v + 0.001 * grad * grad
        theta += a.lr * (m / (1 - 0.9 ** step)) / (np.sqrt(v / (1 - 0.999 ** step)) + 1e-8) * 0.5 - 1e-4 * theta
        # every 20 generations: practise more against the decks that still beat us
        if mine and gen % 20 == 1:
            rates = matchups(mapf, theta, mine)
            weights = [1.1 - w for w in rates.values()]
            print("weakest: " + ", ".join("%s %.0f%%" % (n, 100 * w) for n, w in sorted(rates.items(), key=lambda x: x[1])[:4]), flush=True)
        if gen % 5 == 0:
            n_chunks = max(3, a.eval_games // 100)
            decks_e = make_decks(random.Random(999), n_chunks * 100, mine, a.deck_share, a.meta_share)
            chunks = [(theta, 0, None, decks_e[i * 100:(i + 1) * 100], 100, 424242 + i) for i in range(n_chunks)]
            r = np.mean([x for x in mapf(evaluate, chunks)], axis=0)
            if gen % 20 == 0:
                opp_theta = theta.copy()
            print("gen %5d | %6.1f min | games %9d | vs scripted: score %+.3f win %.0f%% draw %.0f%% | fitness %+.3f" % (
                gen, (time.time() - t0) / 60, games_total, r[0], 100 * r[1], 100 * r[2], fit.mean()), flush=True)
            meta = {"gen": gen, "games": games_total, "vs_scripted_score": float(r[0]), "vs_scripted_win": float(r[1])}
            save(path_last, theta, meta)
            if r[0] > best:
                best = r[0]
                save(os.path.join(a.out, "policy.json"), theta, meta)
    save(path_last, theta, {"gen": gen, "games": games_total})
    print("done: %d games in %.1f min, best score vs scripted %+.3f" % (games_total, (time.time() - t0) / 60, best))


if __name__ == "__main__":
    main()
