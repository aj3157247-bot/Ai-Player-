# ClashAI Android wrapper

This Android Studio project packages the complete original ClashAI Python project unchanged at `app/src/main/assets/original-clashai-project.zip` and provides a native Android entry point to its existing HTTP/WebSocket dashboard.

## Important architecture note

The supplied upstream project explicitly targets Python 3.12 on Linux/Windows x86-64 and depends on desktop ADB, OpenCV, SciPy, ONNX Runtime GPU, FastAPI and related packages. It is **not** an Android-native Python distribution. This app therefore does not pretend that the Python bot engine is running inside Android: it connects to an instance of the original API that is running on a compatible host. All original source files, ONNX models, game data, tests and documentation are retained in the bundled ZIP.

## Build APK

Open `android-app` in Android Studio (JDK 17, Android SDK 35), or run:

```bash
gradle --no-daemon assembleDebug
```

APK: `app/build/outputs/apk/debug/app-debug.apk`

GitHub Actions workflow: `../.github/workflows/android.yml` (run manually using Actions → Build ClashAI Android APK; download the artifact).

## Connect

Run the original project's API on a compatible host, bound to a LAN interface only on a trusted private network, then enter `http://HOST_LAN_IP:8000` in the app. Do not expose the unauthenticated API to the public internet. The Android app remembers the address.

## Preserved source

The original project archive is bundled unchanged as `app/src/main/assets/original-clashai-project.zip`. This wrapper does not remove or rewrite its Python code or model files.
