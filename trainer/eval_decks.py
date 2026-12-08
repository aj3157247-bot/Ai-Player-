"""Win rate of a trained policy with your deck against every meta deck (against the scripted player).
Usage: python eval_decks.py [policy.json]"""
import json, os, sys
import numpy as np
import train
from meta_decks import META

train.init_worker()
path = sys.argv[1] if len(sys.argv) > 1 else os.path.join(train.HERE, "policy.json")
theta = np.array(json.load(open(path))["theta"], dtype=np.float64)
mine = [train.CARD_NAMES.index(c) for c in train.DEFAULT_DECK.split(",")]
for name, deck in META.items():
    if any(c not in train.CARD_NAMES for c in deck):
        print("%-18s skipped (unknown card)" % name)
        continue
    rows = np.array([mine + [train.CARD_NAMES.index(c) for c in deck]] * 200, dtype=np.int32)
    r = train.evaluate((theta, 0, None, rows, 200, 7))
    print("%-18s win %3.0f%%  draw %3.0f%%" % (name, 100 * r[1], 100 * r[2]))
