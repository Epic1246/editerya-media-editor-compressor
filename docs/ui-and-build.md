# UI Architecture, Platform Guardrails & Build System

## Jetpack Compose UI Guidelines

- **Design System (`ui/theme/`):** Single Cream & Cello warm editorial daylight palette (`Color.kt`, `Theme.kt`) paired with a 4-font typography hierarchy (`Type.kt`).
- **120Hz Smoothness & Zero Main-Thread Churn:**
  - Never mutate `mutableStateOf` during composition, perform file I/O (`file.length()`) on the main thread, or issue per-percent Binder IPC (`canPostPromotedNotifications()`).
  - High-frequency progress/gauge animations read animation state inside the Draw/GraphicsLayer phase (`State<Float>` lambdas rather than `by animateFloatAsState` delegation).
  - `ProcessingScreen` displays live worker core status (`LiveCpuStatus`) sampled on a 3-second cache (~0.03 ms, no `/proc/self/task` scans).
- **Localization (`AppLocalization.kt`):**
  - All user-visible text flows through `AppStrings` (`TurkishStrings` / `EnglishStrings`), never `stringResource()`.
  - `AppStrings` and large configuration classes must **never** be declared as `data class` (exceeding 255 constructor parameters triggers ART `VerifyError`).
- **Live Status Notifications:** Keep compact pill text (`shortCriticalText`) within 4 characters so system live-update pills render statically without scrolling.
- **Codec UI Guardrail:** H.264 10-bit remains disabled in UI selectors because mobile hardware decoders lack reliable H.264 Hi10P support; 10-bit is exclusively paired with HEVC (`H.265 Main 10`).

## Critical Platform & Reliability Invariants

1. **Coroutine Cancellation Safety:** Every `catch (t: Throwable)` inside suspending functions must explicitly rethrow `CancellationException` before handling general failures.
2. **Android ICU4C Regex Safety:** Android's ICU4C `PatternNative` rejects bare unescaped `{` and `}` outside character classes and quantifiers, throwing `ExceptionInInitializerError` at class-load time. All literal braces in `Regex(...)` definitions must be escaped (`\{`, `\}`), enforced by unit tests in `SubtitleParserTest` and `CustomFfmpegParserTest`.
3. **Raw Linux `SYS_sched_getaffinity` Return Semantics (`app/src/main/cpp/cpu_affinity.c`):** Raw `syscall(SYS_sched_getaffinity, ...)` returns the positive byte count copied on success (not `0`). Always use `raw_get_affinity()` (`rc >= 0 && CPU_COUNT > 0`) rather than checking `== 0` or `!= 0`.
4. **Manifest Process, Cross-Device GPU & OEM Visibility (`AndroidManifest.xml`):**
   - Keep `android:appCategory="video"`, `android:isGame="false"`, and non-exported worker declarations for `:encoder` (`RemoteFfmpegWorkerService`, `RemoteAiSubtitleService`), `:turbo` (`RemoteTurboWorkerService`), and `AiModelDownloadService` (`dataSync`).
   - Optional `<uses-native-library android:required="false">` declarations cover Adreno (`libOpenCL.so`), Pixel (`libOpenCL-pixel.so`), Mali (`libGLES_mali.so`), and PowerVR (`libPVROCL.so`) GPU runtimes with automatic CPU fallback.
   - `<queries>` declares OEM system managers for accurate Android 11+ `PackageManager.resolveActivity(..., flags = 0)` detection so App Launch prompts never appear on Pixel, Samsung One UI, Sony, Motorola, Nothing, or AOSP devices.
   - `backup_rules.xml` and `data_extraction_rules.xml` exclude `datastore/fflab_prefs.preferences_pb`, and `PreferencesRepository` binds OEM App Launch confirmation to `packageInfo.firstInstallTime` so fresh installs never show pre-approved.
   - Legacy Android 7–9 (`API 24–28`) storage saving in `MediaStoreSaver` falls back gracefully to app-scoped external storage (`file_paths.xml` `<external-files-path>`) if `WRITE_EXTERNAL_STORAGE` is denied.

## Build, Verification & Release Pipeline

- **Single-Engine Release Guarantee (`app/build.gradle.kts` & `.github/workflows/build-apk.yml`):**
  - Release builds pass `-PrequireCustomFfmpeg=true --no-configuration-cache` and refuse to fall back to Maven FFmpegKit 8.x if `app/libs/ffmpeg-kit-custom-arm64-gpl.aar` is absent.
  - CI caches the compiled FFmpegKit Next AAR, Sherpa-ONNX v2.0.3 AAR, and Robolectric SDK 36 JAR. Release signing uses permanent repository secrets (`RELEASE_KEYSTORE_BASE64`, `STORE_PASSWORD`, `KEY_PASSWORD`) backed by `release-upload-keystore-stable-v1` cache fallback, ensuring every `com.editerya` Release APK upgrades cleanly in-place over previous versions.
  - Every CI run executes `./gradlew testDebugUnitTest` followed by `./gradlew assembleRelease` (R8 minification + resource shrinking, `arm64-v8a` only) and runs binary verification confirming `com.editerya`, FFmpeg 9.x, 10-bit `libx265`, `libass`, Sherpa-ONNX, LiteRT-LM, valid APK signing certificate, zero unwanted ABIs, and zero legacy libraries.
  - To avoid GitHub Actions artifact storage quotas, the workflow uploads **zero** Actions APK/ZIP artifacts and publishes the verified R8 Release APK directly to GitHub Releases as the latest release (`make_latest: "true"`).
