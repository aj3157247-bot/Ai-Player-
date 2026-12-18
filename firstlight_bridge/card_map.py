"""Card-name mapping between the ClashAI app (crbot/cards.json names) and FirstLight_CR native card ids."""
from __future__ import annotations

import json
import re
from pathlib import Path

_norm = lambda s: re.sub(r"[^a-z0-9]", "", s.lower())

# ClashAI name -> FirstLight native name, only where the plain normalised names differ.
ALIASES = {
    "archers": "Archer", "bandit": "Assassin", "barbarian_barrel": "BarbLog", "cannon_cart": "MovingCannon",
    "dart_goblin": "BlowdartGoblin", "elite_barbarians": "AngryBarbarians", "executioner": "AxeMan",
    "flying_machine": "DartBarrell", "furnace": "FirespiritHut", "giant_snowball": "Snowball",
    "guards": "SkeletonWarriors", "heal_spirit": "Heal", "ice_golem": "IceGolemite", "ice_spirit": "IceSpirits",
    "lumberjack": "RageBarbarian", "magic_archer": "EliteArcher", "mother_witch": "WitchMother",
    "night_witch": "DarkWitch", "royal_ghost": "Ghost", "rune_giant": "GiantBuffer",
    "skeleton_barrel": "SkeletonBalloon", "sparky": "ZapMachine", "the_log": "Log", "void": "DarkMagic",
    "zappies": "MiniSparkys",
    # NOT VERIFIED (run `python -m firstlight_bridge.card_map --check`): leftover native names are Ronin, MergeMaiden.
    # "spirit_empress": "?", "fire_spirit": "?",
}


class CardMap:
    def __init__(self, card_support_json: str | Path, app_cards_json: str | Path | None = None):
        support = json.loads(Path(card_support_json).read_text(encoding="utf8"))["supported_cards"]
        self.by_native = {_norm(c["name"]): c for c in support}
        self.form_availability = {int(c["card_id"]): int(c.get("form_availability", 0)) for c in support}
        self.id_to_name = {int(c["card_id"]): c["name"] for c in support}
        self.unit_to_card: dict[str, str] = {}
        if app_cards_json:
            for card in json.loads(Path(app_cards_json).read_text(encoding="utf8")):
                for unit in card.get("units", []):
                    self.unit_to_card.setdefault(unit, card["name"])

    def card_id(self, app_name: str | None) -> int | None:
        if not app_name:
            return None
        native = ALIASES.get(app_name, app_name)
        entry = self.by_native.get(_norm(native))
        return int(entry["card_id"]) if entry else None

    def card_id_for_unit(self, unit_name: str) -> int | None:
        return self.card_id(self.unit_to_card.get(unit_name, unit_name))

    def unmapped(self, app_names):
        return [n for n in app_names if self.card_id(n) is None]


if __name__ == "__main__":
    import argparse

    p = argparse.ArgumentParser()
    p.add_argument("--check", action="store_true")
    p.add_argument("--support", required=True, help="native_runner/data/competitive/card_support.json")
    p.add_argument("--cards", required=True, help="app/src/main/assets/crbot/cards.json")
    a = p.parse_args()
    cm = CardMap(a.support, a.cards)
    names = [c["name"] for c in json.loads(Path(a.cards).read_text(encoding="utf8"))]
    print("unmapped:", cm.unmapped(names))
