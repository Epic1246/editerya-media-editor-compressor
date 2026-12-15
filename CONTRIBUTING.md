# Contributing to Editerya

Thanks for your interest in contributing! Bug reports, translations, codec/filter improvements, and pull requests are welcome.

## Development Setup

- **JDK:** 21
- **Android SDK:** Compile SDK 36 (Min SDK 24), CMake 3.22.1+, NDK
- **Build tool:** Gradle 9.3.1 (`gradle` on `PATH`, or Android Studio — `gradle-wrapper.jar` is intentionally omitted from git)
- **Required local AAR:** Download [`sherpa-onnx-static-link-onnxruntime-2.0.3.aar`](https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.3/sherpa-onnx-static-link-onnxruntime-2.0.3.aar) into `app/libs/`
- **Debug keystore:** Generate a local `debug.keystore` at the repository root before running `assembleDebug`:
  ```bash
  keytool -genkeypair -v -keystore debug.keystore -storepass android -keypass android \
    -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Android Debug,O=Android,C=US"
  ```

## Running Tests & Builds

```bash
# Run all JVM & Robolectric unit tests (uses Maven FFmpegKit fallback locally)
gradle :app:testDebugUnitTest

# Build debug APK
gradle :app:assembleDebug
```

For compiling the full custom ARM64-O3 FFmpegKit Next (`FFmpeg 9.0.x`) AAR via Nix (`scripts/build_optimized_ffmpegkit_arm64.sh`) and building a strict release APK (`-PrequireCustomFfmpeg=true`), see [`.github/workflows/build-apk.yml`](.github/workflows/build-apk.yml) and [`docs/ui-and-build.md`](docs/ui-and-build.md).

## Guidelines

- **Keep processing 100% local:** Never add analytics, telemetry, ads, cloud upload endpoints, or storage permissions. Media files must stay zero-copy via SAF (`content://`).
- **Protect encoding performance:** Keep software FFmpeg and AI inference isolated in `:encoder` and hardware MediaCodec transcoding isolated in `:turbo`. Do not move transcoding work back onto the UI process or add per-frame main-thread polling.
- **Preserve 120Hz fluidity:** Avoid file I/O, Binder IPC, or heavy state allocations inside Compose recomposition paths.
- **Test domain changes:** Changes to `FfmpegMath`, `CustomFfmpegParser`, `SubtitleParser`, `AiSubtitlePlanner`, or `Media3TurboEngine` should include JVM unit tests under `app/src/test/java/com/editerya/`.
- **Keep PRs focused:** One clear feature or fix per pull request, with a short description of what changed and how it was verified.

## License

By submitting a contribution, you agree that your work will be licensed under the [GNU General Public License v3.0 or later](LICENSE).
