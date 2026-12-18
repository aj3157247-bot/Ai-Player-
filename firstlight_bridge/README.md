# firstlight_bridge

- `FirstLight_Colab.ipynb` : the only thing you need on a phone. Open it in Google Colab, Run all, copy the printed https address into the app (FirstLight card) and switch it on.
- `card_map.py, obs_builder.py, server.py, test_offline.py` : the server code (already embedded in the notebook). Only needed if you run it on a PC.
- App side: `app/src/main/java/com/clashai/companion/FirstLightClient.kt`, hooked in `CrBot.kt` and `MainActivity.kt`.

Known gaps: never run against the real model (no torch in the sandbox where this was written). Cards fire_spirit / spirit_empress have no verified native id. Tower naming, tower max HP and ruleset_id are assumptions. The model was trained on an offline engine with exact state, so vision noise and latency reduce its strength. Apache-2.0: keep FirstLight_CR's LICENSE/NOTICE if you redistribute its models.
