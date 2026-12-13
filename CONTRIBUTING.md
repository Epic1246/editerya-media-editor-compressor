# Contributing to Editerya

Thanks for your interest in contributing! Bug reports, translations, codec/filter improvements, and pull requests are welcome.

## Development Setup

- **JDK:** 21
- **Android SDK:** Compile SDK 36 (Min SDK 24)
- **Build tool:** Gradle (`./gradlew`)

## Running Tests & Builds

```bash
# Run all JVM & Robolectric unit tests
./gradlew :app:testDebugUnitTest

# Build debug APK
./gradlew :app:assembleDebug
```

## Guidelines

- **Keep processing 100% local:** Never add analytics, telemetry, ads, cloud upload endpoints, or storage permissions. Media files must stay zero-copy via SAF (`content://`).
- **Protect encoding performance:** Keep software FFmpeg and AI inference isolated in `:encoder` and hardware MediaCodec transcoding isolated in `:turbo`. Do not move transcoding work back onto the UI process or add per-frame main-thread polling.
- **Preserve 120Hz fluidity:** Avoid file I/O, Binder IPC, or heavy state allocations inside Compose recomposition paths.
- **Test domain changes:** Changes to `FfmpegMath`, `CustomFfmpegParser`, `SubtitleParser`, `AiSubtitlePlanner`, or `Media3TurboEngine` should include JVM unit tests under `app/src/test/java/com/editerya/`.
- **Keep PRs focused:** One clear feature or fix per pull request, with a short description of what changed and how it was verified.

## License

By submitting a contribution, you agree that your work will be licensed under the [GNU General Public License v3.0 or later](LICENSE).
