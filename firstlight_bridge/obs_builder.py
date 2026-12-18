"""Turn one ClashAI vision frame into FirstLight FAIR ObservationV1 / EpisodeConfigV1 dictionaries.

Coordinates: both projects use the same 18x32 arena with tile (0,0) at the bottom-left and our side at the bottom,
which is native owner 0. Native world units are tile*1000, so tile (tx,ty) is centred at ((tx+.5)*1000,(ty+.5)*1000).

Frame JSON (sent by the phone, see FirstLightClient.kt):
{ "elapsed_ms": int, "remaining_ms": int|-1, "overtime": bool, "elixir": int,
  "hand": [name|null]*4, "next": name|null, "ready": [bool]*4,
  "towers": {"left_ally_princess": hp, ... "ally_king": hp, ... "enemy_king": hp},   # -1 unknown, 0 destroyed
  "allies":  [{"id": int, "unit": str, "tx": int, "ty": int, "hp": float|null}], "enemies": [...],
  "own_deck": [8 names], "opp_cards": [names seen so far] }
"""
from __future__ import annotations

import random

from .card_map import CardMap

CELL = 1000.0
TICK_MS = 50
OWNER = 0  # we always play from the bottom

_TOWER_TILES = {  # (owner, kind) -> centre tile, from CrVision's arena rectangles
    (0, "princess_left"): (3.5, 6.5), (0, "princess_right"): (14.5, 6.5), (0, "king"): (9.0, 3.0),
    (1, "princess_left"): (14.5, 25.5), (1, "princess_right"): (3.5, 25.5), (1, "king"): (9.0, 29.0),
}
_APP_TOWER = {
    (0, "princess_left"): "left_ally_princess", (0, "princess_right"): "right_ally_princess", (0, "king"): "ally_king",
    (1, "princess_left"): "right_enemy_princess", (1, "princess_right"): "left_enemy_princess", (1, "king"): "enemy_king",
}
DEFAULT_MAX_HP = {"princess": 3052.0, "king": 4824.0}  # overwritten by the first HP value read in the match
PRINCESS_TOWER_TROOP_ID = 159_000_000


class Builder:
    def __init__(self, cards: CardMap, ruleset_id: str, seed: int | None = None):
        self.cards, self.ruleset_id = cards, ruleset_id
        self.seed = seed if seed is not None else random.randrange(1 << 31)
        self.max_hp: dict[str, float] = {}
        self.entity_ids: dict[tuple[bool, int], int] = {}

    # ---- episode -------------------------------------------------------------------------------------------
    def episode(self, frame: dict) -> dict:
        own = [self.cards.card_id(n) for n in frame.get("own_deck", [])]
        opp = [self.cards.card_id(n) for n in frame.get("opp_cards", [])]
        own = self._complete(own, avoid=set())
        opp = self._complete(opp, avoid=set(own))
        forms = lambda deck: [self.cards.form_availability.get(c, 0) for c in deck]
        return {
            "version": "episode-config.v1", "ruleset_id": self.ruleset_id, "deck0": own, "deck1": opp,
            "seed": self.seed, "observation_tier": "fair", "tick_ms": TICK_MS,
            "tags": {"deck0_form_availability": forms(own), "deck1_form_availability": forms(opp)},
        }

    def _complete(self, ids, avoid):
        """Exactly 8 unique supported ids: known cards first, then deterministic filler for the unknown slots."""
        out: list[int] = []
        for c in ids:
            if c and c not in out and c not in avoid:
                out.append(c)
        pool = sorted(i for i in self.cards.id_to_name if i not in out and i not in avoid)
        rng = random.Random(self.seed)
        while len(out) < 8:
            out.append(pool.pop(rng.randrange(len(pool))))
        return out[:8]

    # ---- observation ---------------------------------------------------------------------------------------
    def observation(self, frame: dict) -> dict:
        tick = int(frame["elapsed_ms"]) // TICK_MS
        hand = [self.cards.card_id(n) for n in frame.get("hand", [None] * 4)]
        ready = list(frame.get("ready", [True] * 4))
        elixir = max(0.0, min(10.0, float(frame.get("elixir", 0))))
        players = [
            {"version": "player-state.v1", "owner": 0, "crowns": self._crowns(frame, enemy=True),
             "elixir_exact": elixir, "elixir_visible": elixir, "hand": [h or 0 for h in hand] if all(hand) else [],
             "next_card": self.cards.card_id(frame.get("next")), "private_state_visible": True},
            {"version": "player-state.v1", "owner": 1, "crowns": self._crowns(frame, enemy=False),
             "private_state_visible": False},
        ]
        slot_ok = tuple(bool(h) and bool(r) and self._affordable(frame, h, elixir) for h, r in zip(hand, ready))
        return {
            "version": "observation.v1", "tier": "fair", "tick": tick, "owner": OWNER,
            "time": {"elapsed_ms": int(frame["elapsed_ms"]),
                     "remaining_ms": None if frame.get("remaining_ms", -1) < 0 else int(frame["remaining_ms"]),
                     "elixir_multiplier": 2.0 if frame.get("overtime") else 1.0, "tick_ms": TICK_MS},
            "phase": "overtime" if frame.get("overtime") else "regulation",
            "players": players, "towers": self._towers(frame),
            "entities": self._entities(frame),
            "action_mask": {"kinds": {"wait": True, "play_card": any(slot_ok)}, "hand_slots": list(slot_ok)},
        }

    def _affordable(self, frame, card_id, elixir):
        return True  # the app's `ready` flag (card drawn in colour) already encodes affordability

    def _crowns(self, frame, enemy):
        names = ("left_enemy_princess", "right_enemy_princess", "enemy_king") if enemy else (
            "left_ally_princess", "right_ally_princess", "ally_king")
        return min(3, sum(1 for n in names if frame.get("towers", {}).get(n, -1) == 0))

    def _towers(self, frame):
        out = []
        for (owner, kind), (cx, cy) in _TOWER_TILES.items():
            name = _APP_TOWER[(owner, kind)]
            hp = frame.get("towers", {}).get(name, -1)
            key = "king" if kind == "king" else "princess"
            mkey = f"{owner}:{kind}"
            if hp and hp > 0:
                self.max_hp[mkey] = max(self.max_hp.get(mkey, 0.0), float(hp))
            max_hp = self.max_hp.get(mkey, DEFAULT_MAX_HP[key])
            cur = max_hp if hp == -1 else max(0.0, min(float(hp), max_hp))
            out.append({
                "version": "tower-state.v1", "entity_id": 100 + owner * 10 + len(out), "owner": owner,
                "tower_kind": kind, "position": [cx * CELL, cy * CELL], "hitpoints": cur, "max_hitpoints": max_hp,
                "tower_troop_id": None if kind == "king" else PRINCESS_TOWER_TROOP_ID, "active": cur > 0,
            })
        return out

    def _entities(self, frame):
        out = []
        for ally, key in ((True, "allies"), (False, "enemies")):
            for d in frame.get(key, []):
                card_id = self.cards.card_id_for_unit(d["unit"])
                if card_id is None:
                    continue  # the model rejects unknown public entities; skip instead of crashing the match
                eid = self.entity_ids.setdefault((ally, int(d.get("id", 0))), 1000 + len(self.entity_ids))
                hp = d.get("hp")
                out.append({
                    "version": "entity-state.v1", "entity_id": eid, "owner": 0 if ally else 1, "card_id": card_id,
                    "entity_kind": "troop", "position": [(d["tx"] + 0.5) * CELL, max(0.0, d["ty"] - 0.5) * CELL],  # detector tile is ~1 above the unit foot
                    "hitpoints": hp, "max_hitpoints": hp, "visible": True,
                })
        return out

    # ---- action -> phone -------------------------------------------------------------------------------------
    @staticmethod
    def to_tap(action: dict) -> dict:
        if action.get("kind") != "play_card":
            return {"kind": "wait"}
        gx, gy = action["target_grid"]
        return {"kind": "play_card", "hand_slot": int(action["hand_slot"]), "tx": int(gx), "ty": int(gy)}
