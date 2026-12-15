"""Measures the real game from the app's recordings (states.jsonl inside a recorder zip) and writes data/calibration.json,
which data_pack.py applies to the simulator.  Step 1 of "make the simulator match the game".

    python calibrate.py recording1.zip recording2.zip ...        (or a folder with states.jsonl files / zips)
    python calibrate.py --selftest                               (checks the tool against the simulator itself)

What it measures:  the walking speed of every unit type (tiles / second, median over all recorded samples) and compares it
with the simulator's speed.  Ratios within 0.9-1.1 are normal for tracking noise; the file stores the ratio only when at
least MIN_SAMPLES samples exist and it is clearly different from 1, so noise never changes the simulator.
Assumption: track x / y are in tiles of the 18 x 32 arena (the app's tile grid) and "ms" is the real clock.
"""
import glob, io, json, os, statistics, sys, zipfile
import numpy as np

HERE = os.path.dirname(os.path.abspath(__file__))
MIN_SAMPLES = 25
OUT = os.path.join(HERE, "data", "calibration.json")


def read_states(path):
    texts = []
    if path.endswith(".zip"):
        with zipfile.ZipFile(path) as z:
            for n in z.namelist():
                if n.endswith("states.jsonl"):
                    texts.append(z.read(n).decode("utf-8", "ignore"))
    elif os.path.isdir(path):
        for p in glob.glob(os.path.join(path, "**", "*.zip"), recursive=True) + glob.glob(os.path.join(path, "**", "states.jsonl"), recursive=True):
            return_ = read_states(p)
            texts += [json.dumps(r) for r in return_]
        return [json.loads(t) for t in texts]
    else:
        texts.append(open(path, encoding="utf-8", errors="ignore").read())
    rows = []
    for t in texts:
        for line in t.splitlines():
            line = line.strip()
            if line.startswith("{"):
                try:
                    r = json.loads(line)
                except ValueError:
                    continue
                if r.get("state"):
                    rows.append(r)
    return rows


def speeds(rows):
    """{unit: [tiles/s samples]} from consecutive observations of the same track."""
    last = {}
    out = {}
    for r in rows:
        ms = r["ms"] / 1000.0
        for t in r.get("tracks", []):
            key = t["id"]
            if key in last:
                ms0, x0, y0 = last[key]
                dt = ms - ms0
                if 0.2 <= dt <= 1.5 and ms - t.get("born", ms0) > 1.5 if "born" in t and t["born"] < 1e6 else 0.2 <= dt <= 1.5:
                    d = ((t["x"] - x0) ** 2 + (t["y"] - y0) ** 2) ** 0.5
                    if 0.03 < d / dt < 6.0:       # moving, not a jump of the tracker
                        out.setdefault(t["unit"], []).append(d / dt)
            last[key] = (ms, t["x"], t["y"])
    return out


def sim_speeds():
    g = json.load(open(os.path.join(HERE, "..", "clashroyalebuildabot", "data", "game_data.json")))["units"]
    return {k: (v.get("speed") or 0) / 60.0 for k, v in g.items()}


def main():
    args = [a for a in sys.argv[1:] if not a.startswith("--")]
    if "--selftest" in sys.argv:
        return selftest()
    if not args:
        print(__doc__); return 1
    rows = []
    for a in args:
        rows += read_states(a)
    sp = speeds(rows)
    ref = sim_speeds()
    result = {"speed_scale": {}}
    print("%-18s %8s %8s %7s %s" % ("unit", "real", "sim", "ratio", "samples"))
    for u, v in sorted(sp.items()):
        if u not in ref or ref[u] <= 0:
            continue
        med = statistics.median(v)
        ratio = med / ref[u]
        mark = ""
        if len(v) >= MIN_SAMPLES and abs(ratio - 1) > 0.12:
            result["speed_scale"][u] = round(ratio, 3); mark = "  <- stored"
        print("%-18s %8.2f %8.2f %7.2f %d%s" % (u, med, ref[u], ratio, len(v), mark))
    json.dump(result, open(OUT, "w"), indent=1)
    print("wrote", OUT)
    return 0


def selftest():
    """Builds a recording from the simulator (known speeds) and checks that calibrate measures ratio ~ 1."""
    import validate_sim as V
    S = V.S
    rec = []
    for k, (unit, x) in enumerate([("giant", 3.5), ("knight", 3.5), ("hog_rider", 14.5), ("musketeer", 14.5)]):   # one at a time: no bumping
        for r in S.run([(0.0, 0, unit, x, 8.5)], 25, 0.5):
            tr = [{"id": k, "unit": u, "ally": True, "x": float(px), "y": float(py), "born": 0.0} for px, py, hp, u in V.units_at(r)]
            rec.append({"ms": (k * 100 + float(r[0])) * 1000, "state": True, "tracks": tr})
    sp = speeds(rec); ref = sim_speeds()
    ok = True
    for u in ("giant", "knight", "hog_rider", "musketeer"):
        med = statistics.median(sp[u]); ratio = med / ref[u]
        print("%-10s measured %.2f  game_data %.2f  ratio %.2f" % (u, med, ref[u], ratio))
        ok &= 0.85 < ratio < 1.15
    print("selftest", "ok" if ok else "FAILED")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
