# Elite memory patch (2026-12-16)

## Changed files
- `crsim.c`
- `libcrsim.so`

## What changed
- The simulator now keeps a separate 32-play opponent history, including spells and card IDs.
- Scripted opponents use only publicly observed plays (never hidden hand/queue data).
- When building a push at high elixir, the scripted opponent estimates the lane where the opponent recently committed elixir and can pressure the opposite lane.
- The old neural feature history is kept separate and unchanged. ABI remains F=41, NPARAM=1055, VERSION=2.

## Install in Colab
Copy these two files into:
`/content/drive/MyDrive/Ai-Player/trainer_memory/`

Then rebuild in that folder if needed:
```bash
cd /content/drive/MyDrive/Ai-Player/trainer_memory
gcc -O3 -shared -fPIC -o libcrsim.so crsim.c -lm
```

## Validation note
The ZIP supplied in this chat does not contain `clashroyalebuildabot/data/game_data.json`, which `validate_sim.py` requires. Keep the existing file at the path expected by `data_pack.py`, then run:
```bash
python validate_sim.py
```
The C library compiled successfully here and reports F=41, NPARAM=1055, VERSION=2.
