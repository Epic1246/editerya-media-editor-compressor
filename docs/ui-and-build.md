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
- **Codec & Resolution UI Guardrails:** H.264 10-bit remains disabled in UI selectors because mobile hardware decoders lack reliable H.264 Hi10P support; 10-bit is exclusively paired with HEVC (`H.265 Main 10`). Codec cards show concise `Compatibility` / `Quality` (`Uyumluluk` / `Kalite`) badges, ultrawide inputs display long-edge resolution badges (`4K`, `2K`, `1080p`, `720p`), and `ModeConfigScreen` pairs synchronized live FFmpeg + inline MediaCodec bitrate readouts with the smart BPP resolution advisor.
- **3-Tier Silent Background Preview (`TrimConfigSection.kt`, `SubtitleStudioSection.kt`, `FfmpegPreviewClipEngine.kt`):**
  - `PreviewPlaybackMode` classifies preview playback off the main thread with zero user prompts or banners:
    1. `DIRECT_MEDIA3`: Native hardware Media3/ExoPlayer when video, audio, and container are compatible.
    2. `AUDIO_ONLY_FFMPEG`: When **only audio** is incompatible (e.g. 4K 10-bit HEVC MKV with DTS / AC-3 / E-AC-3 / TrueHD), original video stays on fast hardware Media3/ExoPlayer while FFmpeg silently converts only the audio chunk to stereo AAC `.m4a` (`-vn -c:a aac -b:a 96k -ac 2 -use_editlist 0`, ~25–70 ms) and merges it via `FilteringMediaSource(…, C.TRACK_TYPE_VIDEO)` + `MergingMediaSource(true, true, …)`.
    3. `FULL_FFMPEG`: Used automatically only when video/container decoding itself is incompatible or if `DIRECT_MEDIA3`/`AUDIO_ONLY_FFMPEG` errors or stalls at runtime.
- **Expandable Subtitle Font Picker & Editorial Polish:**
  - `SubtitleFontAndSizeSection` keeps the default 3-card aesthetic (`Roboto`, `Montserrat`, `PT Serif`) clean and uncrowded, paired with a compact 180°-rotating downward chevron (`subtitle_font_more_toggle`) that expands 6 additional curated static bold fonts (`Poppins`, `Barlow Condensed`, `Ubuntu`, `IBM Plex Sans Arabic`, `Kanit`, `IBM Plex Mono`). When collapsed with an extra font selected, the compact bar highlights the active font name in its own typeface.
  - Ships the final 108dp adaptive editorial icon across all mipmaps, an auto-hiding scroll-down indicator and clean `Balbal-v2-Manas` (`balbal Community License 1.1`) attribution in the Open-Source Credits dialog, pinned AI subtitle action buttons above Start Encode, and a Subtitle Studio Start guard.

## Critical Platform & Reliability Invariants

1. **Coroutine Cancellation Safety:** Every `catch (t: Throwable)` inside suspending functions must explicitly rethrow `CancellationException` before handling general failures.
2. **Android ICU4C Regex Safety:** Android's ICU4C `PatternNative` rejects bare unescaped `{` and `}` outside character classes and quantifiers, throwing `ExceptionInInitializerError` at class-load time. All literal braces in `Regex(...)` definitions must be escaped (`\{`, `\}`), enforced by unit tests in `SubtitleParserTest` and `CustomFfmpegParserTest`.
3. **JNI Symbol & Raw Linux `SYS_sched_getaffinity` Semantics (`app/src/main/cpp/cpu_affinity.c` & `proguard-rules.pro`):**
   - All 11 native C JNI functions match `com.editerya.service.NativeCpuAffinity` (`Java_com_editerya_service_NativeCpuAffinity_*`) and are protected from R8 shrinking via `-keep class com.editerya.service.NativeCpuAffinity { *; }`.
   - Raw `syscall(SYS_sched_getaffinity, ...)` returns the positive byte count copied on success (not `0`). Always use `raw_get_affinity()` (`rc >= 0 && CPU_COUNT > 0`) rather than checking `== 0` or `!= 0`.
4. **Manifest Process, Cross-Device GPU & OEM Visibility (`AndroidManifest.xml`):**
   - Keep `android:appCategory="video"`, `android:isGame="false"`, and non-exported worker declarations for `:encoder` (`RemoteFfmpegWorkerService`, `RemoteAiSubtitleService`), `:turbo` (`RemoteTurboWorkerService`), and `AiModelDownloadService` (`dataSync`).
   - Optional `<uses-native-library android:required="false">` declarations cover Adreno (`libOpenCL.so`), Pixel (`libOpenCL-pixel.so`), Mali (`libGLES_mali.so`), and PowerVR (`libPVROCL.so`) GPU runtimes with automatic CPU fallback.
   - `<queries>` declares OEM system managers for accurate Android 11+ `PackageManager.resolveActivity(..., flags = 0)` detection so App Launch prompts never appear on Pixel, Samsung One UI, Sony, Motorola, Nothing, or AOSP devices.
   - `backup_rules.xml` and `data_extraction_rules.xml` exclude `datastore/fflab_prefs.preferences_pb`, and `PreferencesRepository` binds OEM App Launch confirmation to `packageInfo.firstInstallTime` so fresh installs never show pre-approved.
   - Legacy Android 7–9 (`API 24–28`) storage saving in `MediaStoreSaver` falls back gracefully to app-scoped external storage (`file_paths.xml` `<external-files-path>`) if `WRITE_EXTERNAL_STORAGE` is denied.

## Build, Verification & Release Pipeline

- **Single-Engine Release Guarantee (`app/build.gradle.kts` & `.github/workflows/build-apk.yml`):**
  - Release builds pass `-PrequireCustomFfmpeg=true --no-configuration-cache` and refuse to fall back to Maven FFmpegKit 8.x if `app/libs/ffmpeg-kit-custom-arm64-gpl.aar` is absent. Local developer builds also support user-level `~/.gradle/gradle.properties` keys (`EDITERYA_FFMPEG_AAR_DIR` defaulting to `~/.android/libs`, `EDITERYA_KEYSTORE_PATH`, `EDITERYA_STORE_PASSWORD`, `EDITERYA_KEY_PASSWORD`).
  - CI caches the compiled FFmpegKit Next AAR, Sherpa-ONNX v2.0.3 AAR, and Robolectric SDK 36 JAR. Release signing **strictly requires** permanent GitHub Repository Secrets (`RELEASE_KEYSTORE_BASE64`, `STORE_PASSWORD`, `KEY_PASSWORD`) with **zero** GitHub Actions keystore cache fallback (failing fast if any secret is missing), keeping the public repository safe while guaranteeing every `com.editerya` Release APK upgrades cleanly in-place over previous versions.
  - Every CI run builds with `enable_libplacebo=1` unconditionally enabled across all current and future branches (reusing the cached Vulkan + `libplacebo` FFmpegKit Next AAR), executes `gradle testDebugUnitTest` followed by `gradle assembleRelease` (R8 minification + resource shrinking, `arm64-v8a` only), and runs binary verification confirming `com.editerya`, **strict FFmpeg `9.*`** (extracted directly from the `FFmpeg version n?...` banner inside `libavutil.so` in both the AAR and Release APK, never matching speaker layouts like `7.1.4`), 10-bit `libx265`, `libass`, Vulkan `libplacebo`, Sherpa-ONNX, LiteRT-LM, valid v2/v3 APK signing certificate (`apksigner verify --print-certs` compatible with Build-Tools 36), zero unwanted ABIs, and zero legacy libraries.
  - Before publishing, CI generates `Editerya.apk.sha256`, extracts the APK & signing certificate SHA-256 digests, and records a cryptographic Sigstore SLSA build provenance attestation (`actions/attest-build-provenance@v4`, requiring `id-token: write` and `attestations: write`, automatically skipped on private repositories).
  - To avoid GitHub Actions artifact storage quotas, the workflow uploads **zero** Actions APK/ZIP artifacts and publishes the verified R8 Release APK + `Editerya.apk.sha256` directly to GitHub Releases: **`main`** publishes stable Latest releases (`v2.4.10`, `prerelease: false`, `make_latest: "true"`), **`main-test`** publishes Beta prereleases (`v2.4.11-beta`, `prerelease: true`, `make_latest: "false"`), and **`mediacodec`** publishes MediaCodec test prereleases (`v2.4.11-mediacodec-exp`, `prerelease: true`, `make_latest: "false"`), each with embedded verification commands (`sha256sum -c`, `gh attestation verify`, `apksigner verify --print-certs`).
