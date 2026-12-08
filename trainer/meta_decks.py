"""Realistic opposing decks (popular ladder archetypes) so that training is not against random piles of cards.
Cards the simulator does not know are replaced by close ones. Add your own decks here: eight card names each."""
META = {
    "hog_cycle": ["hog_rider", "musketeer", "ice_golem", "ice_spirit", "skeletons", "cannon", "fireball", "the_log"],
    "golem_beatdown": ["golem", "night_witch", "baby_dragon", "lumberjack", "zap", "lightning", "mega_minion", "barbarian_barrel"],
    "lava_loon": ["lava_hound", "balloon", "mega_minion", "minions", "tombstone", "zap", "arrows", "guards"],
    "pekka_bridge": ["pekka", "battle_ram", "bandit", "royal_ghost", "electro_wizard", "zap", "poison", "magic_archer"],
    "royal_giant": ["royal_giant", "fisherman", "hunter", "lightning", "furnace", "the_log", "royal_delivery", "skeletons"],
    "xbow_cycle": ["x_bow", "tesla", "archers", "ice_golem", "skeletons", "knight", "fireball", "the_log"],
    "mega_knight": ["mega_knight", "bandit", "wall_breakers", "ice_spirit", "zap", "inferno_dragon", "goblin_gang", "minions"],
    "miner_poison": ["miner", "poison", "valkyrie", "knight", "bats", "skeletons", "goblin_gang", "the_log"],
    "goblin_barrel": ["goblin_barrel", "princess", "goblin_gang", "knight", "inferno_tower", "rocket", "the_log", "ice_spirit"],
    "ram_rider": ["ram_rider", "royal_ghost", "flying_machine", "zappies", "bomb_tower", "fireball", "arrows", "dart_goblin"],
    "giant_prince": ["giant", "dark_prince", "prince", "valkyrie", "musketeer", "zap", "fireball", "wizard"],
    "electro_giant": ["electro_giant", "zap", "lightning", "electro_wizard", "mother_witch", "night_witch", "guards", "cannon"],
    "log_bait_drill": ["goblin_drill", "poison", "knight", "skeletons", "bats", "goblin_gang", "bomb_tower", "the_log"],
    "royal_hogs": ["royal_hogs", "musketeer", "fireball", "the_log", "goblin_gang", "tesla", "ice_spirit", "knight"],
    "balloon_cycle": ["balloon", "musketeer", "ice_golem", "ice_spirit", "skeletons", "tesla", "fireball", "the_log"],
    # the same kind of deck as yours, so the bot also learns to face Graveyard
    "graveyard_mirror": ["graveyard", "poison", "knight", "ice_wizard", "barbarian_barrel", "skeletons", "tombstone", "bats"],
}
