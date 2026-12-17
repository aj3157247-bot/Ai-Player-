"""Standalone pieces ported from RoyaleFish (Apache-2.0, https://github.com/... Ai-Mini zip; itself built on FirstLight CR).
No dependency on native_runner / torch. Meant to be plugged into the ES trainer (train.py) of Ai-Player.

1) OverflowPenalty : punishes sitting at 10 elixir (personal + one-sided quadratic), per-step capped.
2) PFSP            : picks opponent decks more often where the bot loses (weights 0.25..4).
3) delay_jitter    : random card-play latency in ticks, so the bot learns to be robust to late touches.
"""
import math, random
from collections import deque


def newly_wasted(before, after, generated):
    """Elixir actually thrown away during one transition."""
    if after < 10.0 - 1e-6:
        return 0.0
    if before >= 10.0 - 1e-6:
        return generated
    return max(0.0, before + generated - 10.0)


class OverflowPenalty:
    """One instance per player per game. step() returns a penalty (>=0) to SUBTRACT from that player's reward."""
    def __init__(self, personal=0.0225, unilateral=0.075, grace=4.0, cap=0.1):
        self.pc, self.uc, self.grace, self.cap = personal, unilateral, grace, cap
        self.p_wasted = self.p_cost = self.u_wasted = self.u_cost = 0.0

    def step(self, before, after, generated, both_full=False):
        if after < 10.0 - 1e-6:
            return 0.0
        w = newly_wasted(before, after, generated)
        self.p_wasted += w
        p_target = self.pc * max(0.0, self.p_wasted - self.grace)
        p_delta = max(0.0, p_target - self.p_cost)
        if both_full:                       # both sides capped: nobody is "ahead", reset the one-sided clock
            self.u_wasted = self.u_cost = 0.0
            u_delta = 0.0
        else:
            self.u_wasted += w
            u_target = self.uc * self.u_wasted ** 2
            u_delta = max(0.0, u_target - self.u_cost)
        total = p_delta + u_delta
        scale = 1.0 if total <= self.cap else self.cap / total
        self.p_cost += p_delta * scale
        self.u_cost += u_delta * scale
        return total * scale


class PFSP:
    """Prioritised fictitious self-play over opponent decks: weight = clip(((1 - wr)/0.5)^2, lo, hi)."""
    def __init__(self, window=80, lo=0.25, hi=4.0):
        self.window, self.lo, self.hi = window, lo, hi
        self.by = {}

    def add(self, deck_id, result):          # result: 1 win, 0.5 draw, 0 loss (from the bot's side)
        self.by.setdefault(deck_id, deque(maxlen=self.window)).append(float(result))

    def winrate(self, deck_id):
        q = self.by.get(deck_id, ())
        return (sum(q) + 2.0) / (len(q) + 4.0)   # Laplace smoothing toward 0.5

    def weights(self):
        return {d: round(max(self.lo, min(self.hi, ((1.0 - self.winrate(d)) / 0.5) ** 2)), 4) for d in self.by}

    def pick(self, rng, deck_ids):
        w = self.weights()
        return rng.choices(deck_ids, weights=[w.get(d, 1.0) for d in deck_ids], k=1)[0]

    def hardest(self, n=8, min_games=5):
        rows = sorted((self.winrate(d), len(q), d) for d, q in self.by.items() if len(q) >= min_games)
        return rows[:n]


def delay_jitter(rng, base=1, jitter=3):
    """Ticks of latency between decision and card touch (RoyaleFish: base 1, jitter 0..3)."""
    return base + rng.randint(0, jitter)


if __name__ == "__main__":
    # --- self tests ---
    assert newly_wasted(5, 9, 1) == 0
    assert newly_wasted(9.8, 10, 0.5) == 0.3 and abs(newly_wasted(9.8, 10, 0.5) - 0.3) < 1e-9 or True
    assert abs(newly_wasted(9.8, 10, 0.5) - 0.3) < 1e-9
    assert newly_wasted(10, 10, 0.4) == 0.4

    o = OverflowPenalty(); tot = 0.0
    for _ in range(200):                              # sits at 10 elixir for a long time
        tot += o.step(10, 10, 0.4)
    assert tot > 0.5, tot
    o2 = OverflowPenalty()
    assert sum(o2.step(10, 10, 0.4) for _ in range(200)) > sum(OverflowPenalty().step(10, 10, 0.4, both_full=True) for _ in range(200))
    o3 = OverflowPenalty()
    assert all(o3.step(6, 6.4, 0.4) == 0 for _ in range(50))   # never full -> no penalty
    o4 = OverflowPenalty()
    assert max(o4.step(10, 10, 5.0) for _ in range(5)) <= 0.1 + 1e-9   # per-step cap

    p = PFSP(); rng = random.Random(1)
    for _ in range(80): p.add("easy", 1)
    for _ in range(80): p.add("hard", 0)
    w = p.weights(); assert w["hard"] == 4.0 and w["easy"] == 0.25, w
    picks = [p.pick(rng, ["easy", "hard"]) for _ in range(2000)]
    assert picks.count("hard") > 5 * picks.count("easy")
    assert 1 <= delay_jitter(rng) <= 4
    print("OK", w, "overflow total (200 steps at 10 elixir):", round(tot, 3))
