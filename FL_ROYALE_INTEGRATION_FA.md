# FL Royale integration into Ai-Player (source merge)

## What was merged
- Copied the reusable Android on-device Java runtime/session sources from FL Royale into `app/src/main/java/com/firstlight/offline/` (separate package; existing Ai-Player Kotlin classes are unchanged).
- Added the upstream AI model catalog and production uint8 tensor schema under `app/src/main/assets/firstlight/`.
- Preserved FL Royale LICENSE, NOTICE and README under `third_party/FL-Royale/`.
- Existing Ai-Player app ID, UI, Kotlin brain, ONNX dependency, trainers and workflows were retained.

## Important: this is not yet a working FirstLight policy integration
The supplied FL Royale ZIP is a source/build-tool repository, not a self-contained APK/model bundle. Its own build guide requires a separate Firstlight CR checkout, five checkpoint files, a supported Null's Royale ARM64 APK and its downloaded runtime resources. Those checkpoints, game binary/resources and exported ONNX policy files were not present in the supplied FL Royale ZIP.

The Java classes are therefore staged but are NOT connected to `CrBot` and are NOT enabled as a decision source. This avoids silently feeding Ai-Player observations into an incompatible 89-tensor FAIR ABI (plus recurrent state inputs) or using missing model weights. Existing Ai-Player behavior remains the fallback and is unchanged.

## Next required artifacts for full integration
1. Firstlight CR source at the revision documented in FL Royale `docs/build.md`.
2. All five checkpoint files listed in `app/src/main/assets/firstlight/ai_catalog.json`.
3. Exported ONNX files and their exact input/output metadata from the same checkpoint revision.
4. A verified observation adapter mapping Ai-Player `CrState`/tracks/hand/towers to the 89 ordered FAIR tensors.
5. A verified action decoder mapping FirstLight outputs to `CrPlay` hand slot and arena coordinates.

## Existing Ai-Player model compatibility
Ai-Player `CrNeural.kt` in the supplied source expects F=33, SF=13, H=24, 855 parameters. The separate Colab model described by the user was F=41/H=24/1055 parameters. Neither format is the same as FL Royale's recurrent ONNX FAIR policy. Do not overwrite `policy.json` or change `CrNeural` dimensions until a matching model and adapter are tested.

## Build note
The copied Java files use Android and ONNX Runtime APIs. The original app already declares `com.microsoft.onnxruntime:onnxruntime-android:1.20.0`. FL Royale's build guide uses 1.30.0. Compile and runtime compatibility must be checked in GitHub Actions/Android build before treating these staged sources as production-ready. No Gradle version bump was made automatically.
