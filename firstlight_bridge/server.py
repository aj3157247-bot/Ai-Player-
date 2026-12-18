"""Local HTTP bridge: phone frame in -> FirstLight policy decision out.

  python -m firstlight_bridge.server --repo /path/FirstLight_CR-main --cards /path/app/.../crbot/cards.json \
         --checkpoint checkpoints/General/checkpoint-step-00000460.pt --host 0.0.0.0 --port 8765
  add --dry-run to test the wiring without torch/model (plays a fixed dummy move).

POST /start  {frame}      begin a match (sends deck info, builds EpisodeConfig)
POST /act    {frame}      returns {"kind":"wait"} or {"kind":"play_card","hand_slot":i,"tx":x,"ty":y}
POST /end    {}           end the match
"""
from __future__ import annotations

import argparse
import json
import sys
import time
import traceback
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

from .card_map import CardMap
from .obs_builder import Builder

FIRST_DECISION_TICK = 90  # expert.FIRST_POLICY_DECISION_TICK
DECISION_TICKS = 5  # expert.POLICY_DECISION_TICKS


class Match:
    def __init__(self, service, builder):
        self.service, self.builder = service, builder
        self.last_act_tick = None
        self.started = False


class Bridge:
    def __init__(self, args):
        self.args = args
        repo = Path(args.repo)
        sys.path.insert(0, str(repo))
        data = repo / "native_runner/data/competitive/card_support.json"
        self.cards = CardMap(data, args.cards)
        self.service = None
        if not args.dry_run:
            import torch  # noqa: F401
            from native_runner.training.v4.policy_session import load_policy_v4
            from native_runner.training.v4.serve_policy import PolicyService

            torch.set_num_threads(2)
            self.service = PolicyService(load_policy_v4(args.checkpoint, device=args.device), device=args.device)
        self.match: Match | None = None
        self.stats = {"acts": 0, "plays": 0, "errors": 0, "last_error": "", "last_kind": "", "model": "dry-run" if args.dry_run else str(args.checkpoint)}

    def start(self, frame):
        if self.service:
            self.service.end()
        builder = Builder(self.cards, self.args.ruleset_id)
        self.match = Match(self.service, builder)
        self.match.episode = builder.episode(frame)
        self.match.first_obs = None
        return {"ok": True, "deck0": self.match.episode["deck0"], "deck1": self.match.episode["deck1"]}

    def act(self, frame):
        m = self.match
        if m is None:
            self.start(frame)
            m = self.match
        obs = m.builder.observation(frame)
        tick = obs["tick"]
        if self.args.dry_run:
            if tick >= FIRST_DECISION_TICK and any(obs["action_mask"]["hand_slots"]) and tick % 40 == 0:
                slot = obs["action_mask"]["hand_slots"].index(True)
                return {"kind": "play_card", "hand_slot": slot, "tx": 9, "ty": 8, "dry_run": True}
            return {"kind": "wait"}
        if not m.started:
            elixir = {"0": obs["players"][0]["elixir_exact"], "1": 5.0}
            reply = m.service.handle({"op": "start", "episode": m.episode, "observation": obs, "initial_elixir": elixir})
            if not reply.get("ok"):
                return {"kind": "wait", "error": reply.get("error")}
            m.started = True
        if tick < FIRST_DECISION_TICK:
            m.service.handle({"op": "observe", "observation": obs})
            return {"kind": "wait"}
        if m.last_act_tick is not None and tick - m.last_act_tick < DECISION_TICKS:
            return {"kind": "wait"}  # act exactly once per decision step: it advances the recurrent state
        m.last_act_tick = tick
        reply = m.service.handle({"op": "act", "observation": obs})
        if not reply.get("ok"):
            m.started = False  # the service drops the episode on error; restart next frame
            return {"kind": "wait", "error": reply.get("error")}
        acts = [a for a in reply["actions"] if a.get("kind") == "play_card"]
        return Builder.to_tap(acts[0]) if acts else {"kind": "wait", "inference_ms": reply.get("inference_ms")}

    def end(self):
        if self.service:
            self.service.end()
        self.match = None
        return {"ok": True}


def make_handler(bridge):
    class H(BaseHTTPRequestHandler):
        def do_POST(self):  # noqa: N802
            try:
                body = json.loads(self.rfile.read(int(self.headers.get("Content-Length", 0))) or b"{}")
                path = self.path.rstrip("/")
                if path == "/start":
                    out = bridge.start(body.get("frame", body))
                elif path == "/act":
                    t0 = time.time()
                    out = bridge.act(body.get("frame", body))
                    out["server_ms"] = int((time.time() - t0) * 1000)
                    st = bridge.stats
                    st["acts"] += 1
                    st["last_kind"] = out.get("kind", "")
                    if out.get("kind") == "play_card":
                        st["plays"] += 1
                    if out.get("error"):
                        st["errors"] += 1
                        st["last_error"] = out["error"]
                        print("[act error]", out["error"], flush=True)
                    elif st["acts"] <= 3 or st["acts"] % 50 == 0:
                        print("[act]", st["acts"], out, flush=True)
                elif path == "/end":
                    out = bridge.end()
                else:
                    self.send_error(404)
                    return
                data = json.dumps(out).encode()
                self.send_response(200)
            except Exception as error:  # keep the bot alive: a bad frame must not crash the match
                traceback.print_exc()
                bridge.stats["errors"] += 1
                bridge.stats["last_error"] = f"{type(error).__name__}: {error}"
                data = json.dumps({"kind": "wait", "error": f"{type(error).__name__}: {error}"}).encode()
                self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def do_GET(self):  # noqa: N802  (open the tunnel address in a phone browser to check the server)
            data = json.dumps({"ok": True, **bridge.stats}, ensure_ascii=False).encode()
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def log_message(self, *a):
            pass

    return H


def main(argv=None):
    p = argparse.ArgumentParser()
    p.add_argument("--repo", required=True, help="FirstLight_CR checkout (contains native_runner/)")
    p.add_argument("--cards", required=True, help="ClashAI crbot/cards.json")
    p.add_argument("--checkpoint")
    p.add_argument("--device", default="cpu")
    p.add_argument("--ruleset-id", default="0" * 64)
    p.add_argument("--host", default="127.0.0.1")
    p.add_argument("--port", type=int, default=8765)
    p.add_argument("--dry-run", action="store_true")
    a = p.parse_args(argv)
    if not a.dry_run and not a.checkpoint:
        p.error("--checkpoint is required unless --dry-run")
    bridge = Bridge(a)
    print(f"bridge on http://{a.host}:{a.port}  ({'dry-run' if a.dry_run else a.checkpoint})", flush=True)
    ThreadingHTTPServer((a.host, a.port), make_handler(bridge)).serve_forever()


if __name__ == "__main__":
    main()
