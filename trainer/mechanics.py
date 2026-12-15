"""Rules of the game that game_data.json (the numbers exported from the game files) does not contain.

Everything here is explicit, so each value can be checked or corrected by one edit.  Confidence marks:
  [firm]   well known and stable behaviour of the game
  [est]    an estimate from memory of how the game plays: calibrate it (calibrate.py) with recorded real matches
Units are tiles and seconds.  Stats written as "L1" are level-1 numbers: the simulator multiplies them by the card level.
"""

# ---- general constants -------------------------------------------------------------------------------------------
TOURNAMENT_LEVEL = 11            # card level shown in the game that all cards are assumed to have [firm for tournament standard]
TOWER_HP_MULT = 2.18             # level multiplier for tower hit points  [est: matches ~3050 hp princess tower]
TOWER_DMG_MULT = 2.18            # level multiplier for tower damage      [est]
TOWER_PROJECTILE_SPEED = 13.0    # tiles per second                       [est]
START_ELIXIR = None              # None: take game_data.json["elixir"]["starting"]
DEFAULT_RANGED_PROJECTILE = 10.0  # tiles per second for an attack with range above MELEE_MAX [est]
MELEE_MAX = 2.0

# ---- projectile speed (tiles / second) of ranged attackers; 0 = the hit lands at once ------------------------------
PROJECTILE = {
    "archers": 9.0, "musketeer": 11.0, "wizard": 7.0, "ice_wizard": 7.0, "electro_wizard": 12.0, "baby_dragon": 6.5,
    "witch": 7.0, "night_witch": 0.0, "mother_witch": 7.0, "princess": 8.0, "dart_goblin": 14.0, "spear_goblin": 10.0,
    "bowler": 7.0, "lava_hound": 7.0, "lava_pup": 7.0, "minion": 0.0, "mega_minion": 0.0, "minions": 0.0, "magic_archer": 14.0,
    "firecracker": 8.0, "hunter": 0.0, "executioner": 8.0, "zappy": 12.0, "flying_machine": 12.0, "cannoneer": 12.0,
    "cannon": 14.0, "mortar": 5.0, "bomb_tower": 5.0, "x_bow": 13.0, "tesla": 0.0, "inferno_tower": 0.0,
    "inferno_dragon": 0.0, "sparky": 0.0, "electro_dragon": 0.0, "ice_spirit": 0.0, "fire_spirit": 0.0,
    "electro_spirit": 0.0, "heal_spirit": 0.0, "royal_ghost": 0.0, "mega_knight": 0.0, "valkyrie": 0.0,
    "phoenix_large": 0.0, "bat": 0.0, "spear_goblin_giant": 10.0, "ram_rider": 0.0, "rune_giant": 0.0,
    "goblin_machine": 10.0, "royal_recruit": 0.0, "fisherman": 0.0, "boss_bandit": 0.0,
}

# ---- special behaviour of single units -----------------------------------------------------------------------------
#   jump      the unit jumps over the river                       [firm: Hog Rider, Royal Hogs]
#   kami      it dies with its attack                             [firm: spirits, Wall Breakers, Battle Ram]
#   stun      the target is stunned for so many seconds           [firm: Electro Wizard/Spirit, Zappy, Ice Spirit freeze]
#   kb        the target is knocked back so many tiles             [est: Bowler]
#   charge    (distance, speed multiplier, first hit multiplier)   [firm: Prince, Dark Prince, Battle Ram]
#   reflect   level-1 damage returned to a melee attacker, which is also stunned [est: Electro Giant]
#   spneed    spawner works only while an enemy is within its range [firm: reworked Goblin Hut]
#   ddmg/ddrad  level-1 damage and radius of the explosion at death  [est]
#   spfirst   time of the first spawn                              [est]
UNIT = {
    "hog_rider": {"jump": 1}, "royal_hog": {"jump": 1},
    "ice_spirit": {"kami": 1, "stun": 1.1}, "fire_spirit": {"kami": 1}, "electro_spirit": {"kami": 1, "stun": 0.5},
    "heal_spirit": {"kami": 1}, "wall_breaker": {"kami": 1}, "battle_ram": {"kami": 1, "charge": (3.0, 2.0, 2.0)},
    "prince": {"charge": (3.5, 2.0, 2.0)}, "dark_prince": {"charge": (3.5, 2.0, 2.0)},
    "electro_wizard": {"stun": 0.5}, "zappy": {"stun": 0.5},
    "bowler": {"kb": 1.5},
    "electro_giant": {"reflect": 60.0},
    "goblin_hut": {"spneed": 1, "spfirst": 0.0},
    "golem": {"ddmg": 110.0, "ddrad": 3.0},
    "witch": {"spfirst": 1.0}, "night_witch": {"spfirst": 1.5}, "tombstone": {"spfirst": 3.5},
    "bomb": {"kami": 0},
}

# ---- spells -----------------------------------------------------------------------------------------------------
#   delay     seconds from the tap until the first hit (flight time)                 [est]
#   waves     number of hits and gap between them (Arrows: 3)                        [firm for waves, est for gap]
#   stun      stun in seconds (Zap, Lightning, Freeze)                                [firm]
#   kb        knock back in tiles                                                     [est]
#   pull      pull speed towards the centre in tiles per second (Tornado)             [est]
#   dur       duration in seconds of Tornado / Poison                                 [est]
#   dot       level-1 damage per second of Poison / Tornado                           [est]
#   line      length in tiles of a rolling spell (Log, Barbarian Barrel), linespd its speed  [est]
#   gnd       only ground troops are hit                                              [firm for Log, Barrel]
#   over      Graveyard: seconds over which the skeletons appear, with unit and number
#   maxt      Lightning: number of targets
SPELL = {
    "arrows":           {"delay": 0.7, "waves": 3, "wgap": 0.2},
    "zap":              {"delay": 0.25, "stun": 0.5},
    "fireball":         {"delay": 1.0, "kb": 1.0},
    "rocket":           {"delay": 1.5, "kb": 1.0},
    "giant_snowball":   {"delay": 0.6, "kb": 1.0},
    "lightning":        {"delay": 0.8, "stun": 0.5, "maxt": 3},
    "the_log":          {"delay": 0.3, "line": 11.0, "linespd": 8.0, "kb": 1.5, "gnd": 1},
    "barbarian_barrel": {"delay": 0.3, "line": 5.0, "linespd": 7.0, "kb": 1.0, "gnd": 1},
    "tornado":          {"delay": 0.5, "dur": 2.5, "pull": 3.5, "dot": 16.0, "tower_pct": 35},
    "poison":           {"delay": 0.7, "dur": 8.0, "dot": 56.0, "tower_pct": 25},
    "graveyard":        {"delay": 0.6, "over": 9.0, "unit": "skeleton", "count": 20},
    "goblin_barrel":    {"delay": 1.1},
    "freeze":           {"delay": 0.7, "stun": 4.0},
}
