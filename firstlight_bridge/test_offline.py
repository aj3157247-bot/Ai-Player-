"""Stdlib-only checks: card mapping, ObservationV1/EpisodeConfigV1 validation, dry-run server round trip.
Run from the folder that contains firstlight_bridge/:
  python -m firstlight_bridge.test_offline --repo ../FirstLight_CR-main --cards ../Ai-Player--main/app/src/main/assets/crbot/cards.json
"""
import argparse
import json
import sys
import threading
import urllib.request
from pathlib import Path


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--repo", required=True)
    p.add_argument("--cards", required=True)
    a = p.parse_args()
    sys.path.insert(0, a.repo)
    from native_runner.contracts import EpisodeConfigV1, ObservationV1

    from .card_map import CardMap
    from .obs_builder import Builder
    from . import server

    cm = CardMap(Path(a.repo) / "native_runner/data/competitive/card_support.json", a.cards)
    names = [c["name"] for c in json.loads(Path(a.cards).read_text(encoding="utf8"))]
    print("unmapped app cards:", cm.unmapped(names))
    frame = {
        "elapsed_ms": 6000, "remaining_ms": 174000, "overtime": False, "elixir": 6,
        "hand": ["knight", "musketeer", "fireball", "zap"], "next": "giant", "ready": [True, True, True, True],
        "towers": {"left_ally_princess": 3000, "right_ally_princess": 3000, "ally_king": 4800,
                   "left_enemy_princess": 3000, "right_enemy_princess": 2500, "enemy_king": -1},
        "allies": [{"id": 1, "unit": "knight", "tx": 5, "ty": 10, "hp": None}],
        "enemies": [{"id": 7, "unit": "giant", "tx": 9, "ty": 20, "hp": 3000.0}],
        "own_deck": ["knight", "musketeer", "fireball", "zap", "giant", "archers", "minions", "cannon"],
        "opp_cards": ["hog_rider"],
    }
    b = Builder(cm, "0" * 64, seed=1)
    ep, obs = b.episode(frame), b.observation(frame)
    EpisodeConfigV1.from_mapping(ep)
    o = ObservationV1.from_mapping(obs)
    print("EpisodeConfigV1 + ObservationV1 valid; tick", o.tick, "entities", len(o.entities), "towers", len(o.towers))

    class A:  # dry-run server round trip
        repo, cards, checkpoint, device, ruleset_id, dry_run = a.repo, a.cards, None, "cpu", "0" * 64, True

    srv = server.ThreadingHTTPServer(("127.0.0.1", 0), server.make_handler(server.Bridge(A)))
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    url = f"http://127.0.0.1:{srv.server_address[1]}"
    post = lambda path, body: json.loads(urllib.request.urlopen(urllib.request.Request(
        url + path, json.dumps(body).encode(), {"Content-Type": "application/json"})).read())
    print("start:", post("/start", {"frame": frame}))
    frame["elapsed_ms"] = 8000
    print("act:", post("/act", {"frame": frame}))
    print("ALL OK")


if __name__ == "__main__":
    main()
