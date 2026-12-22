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
- **Codec UI Guardrail & Editorial Top Labels (`EncoderControls.kt`):** H.264 10-bit remains disabled in UI selectors because mobile hardware decoders lack reliable H.264 Hi10P support; 10-bit is exclusively paired with HEVC (`H.265 Main 10`). The H.264 and H.265 selector tiles use a taller `88.dp` minimum height with `PlayfairDisplay` editorial top badges (`"Uyumluluk"`/`"Compatibility"` for H.264, `"Kalite"`/`"Quality"` for H.265).
- **3-Tier Silent Background Preview (`TrimConfigSection.kt`, `SubtitleStudioSection.kt`, `FfmpegPreviewClipEngine.kt`):**
  - `PreviewPlaybackMode` classifies preview playback off the main thread with zero user prompts or banners:
    1. `DIRECT_MEDIA3`: Native hardware Media3/ExoPlayer when video, audio, and container are compatible.
    2. `AUDIO_ONLY_FFMPEG`: When **only audio** is incompatible (e.g. 4K 10-bit HEVC MKV with DTS / AC-3 / E-AC-3 / TrueHD), original video stays on fast hardware Media3/ExoPlayer while FFmpeg silently converts only the audio chunk to stereo AAC `.m4a` (`-vn -c:a aac -b:a 96k -ac 2 -use_editlist 0`, ~25–70 ms) and merges it via `FilteringMediaSource(…, C.TRACK_TYPE_VIDEO)` + `MergingMediaSource(true, true, …)`.
    3. `FULL_FFMPEG`: Used automatically only when video/container decoding itself is incompatible or if `DIRECT_MEDIA3`/`AUDIO_ONLY_FFMPEG` errors or stalls at runtime.
- **Expandable Subtitle Font Picker (`SubtitleFontAndSizeSection`):**
  - Keeps the default 3-card aesthetic (`Roboto`, `Montserrat`, `PT Serif`) clean and uncrowded, paired with a compact 180°-rotating downward chevron (`subtitle_font_more_toggle`) that expands 6 additional curated static bold fonts (`Poppins`, `Barlow Condensed`, `Ubuntu`, `IBM Plex Sans Arabic`, `Kanit`, `IBM Plex Mono`). When collapsed with an extra font selected, the compact bar highlights the active font name in its own typeface.
- **120Hz Infinite Subtitle Ribbon Timestamp Ruler (`InfiniteHorizontalSubtitleRibbon`):**
  - Renders crisp monospace per-second timestamps (`0:00`, `0:01`, `1:05`, `1:01:01`) directly inside the top `26.dp` Canvas ruler (`subtitle_ribbon_ruler`) via a `remember`-cached `android.graphics.Paint` and reusable `CharArray(16)` (`writeRibbonRulerSecond`), achieving zero per-frame String/Paint allocations and zero Compose recompositions during 120Hz scrolling and momentum flings without altering the `132.dp` box height or cue pill geometry.
- **Live Target-Size Bitrate & Sharpness Header (`TwoPassTargetSummaryCard` in `ModeConfigScreen.kt`):**
  - Dynamically recomputes and displays the live planned video bitrate, audio bitrate, resolution, FPS, and BPP sharpness status as soon as the user adjusts target MB, codec, audio bitrate, resolution, or FPS — matching the exact budget used by both FFmpeg 2-Pass and MediaCodec Turbo.
- **1:1 `108dp`-Framed `#06` Editorial Pencil Launcher Icon:**
  - Approved `#06` artwork features the `15px` pure `#000000` original-S-contour play triangle, warm copper-cinnamon 3D beveled yellow pencil barrel borders, and untouched terracotta background, wood-grain, and glossy graphite highlight artwork.
  - Adaptive foreground (`768×768` `drawable-nodpi/ic_launcher_editorial_pencil.png` with `0dp` inset and matching terracotta-orange gradient `ic_launcher_background.xml`) embeds the exact `512×512` `#06` artwork centered inside `128px` seamless terracotta + continuous 3D pencil-barrel bleed margins (`512/768 = 72/108`) so Android's `72dp` launcher mask matches the legacy `mipmap-mdpi` through `mipmap-xxxhdpi` icons 1:1 without `1.5×` zoom cropping.
- **Open-Source Credits Dialog (`MainActivity.kt`):** Displays a subtle bottom fade and tappable downward arrow indicator whenever additional credit cards remain below the viewport.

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
  - Release builds pass `-PrequireCustomFfmpeg=true --no-configuration-cache` and refuse to fall back to Maven FFmpegKit 8.x if `app/libs/ffmpeg-kit-custom-arm64-gpl.aar` is absent.
  - CI caches the compiled FFmpegKit Next AAR, Sherpa-ONNX v2.0.3 AAR, Robolectric SDK 36 JAR, and Gradle User Home via `gradle/actions/setup-gradle@v6` with `cache-provider: basic` (open-source provider for this private repository). Gradle build cache stays enabled for speed during normal builds; run `./gradlew clean` for final release packages or whenever cache-induced inconsistency is suspected. Release signing **strictly requires** permanent GitHub Repository Secrets (`RELEASE_KEYSTORE_BASE64`, `STORE_PASSWORD`, `KEY_PASSWORD`) with **zero** GitHub Actions keystore cache fallback (failing fast if any secret is missing), keeping the repository safe while guaranteeing every `com.editerya` Release APK upgrades cleanly in-place over previous versions.
  - Every CI run executes `gradle testDebugUnitTest` followed by `gradle assembleRelease` (R8 minification + resource shrinking, `arm64-v8a` only) and runs binary verification confirming `com.editerya`, FFmpeg 9.x, 10-bit `libx265`, `libass`, Sherpa-ONNX, LiteRT-LM, valid v2/v3 APK signing certificate (`apksigner verify --print-certs`), zero unwanted ABIs, and zero legacy libraries.
  - Before publishing, CI extracts the signing certificate SHA-256 digest and records a cryptographic Sigstore SLSA build provenance attestation (`actions/attest-build-provenance@v4`, requiring `id-token: write` and `attestations: write`).
  - To avoid GitHub Actions artifact storage quotas, the workflow uploads **zero** Actions APK/ZIP artifacts and publishes strictly the verified R8 Release APK (`Editerya.apk`, stable filename, no `.sha256` sidecar asset) directly to GitHub Releases as the latest release (`make_latest: "true"`). `README.md` points permanently to `releases/latest/download/Editerya.apk` with a dynamic Shields.io release badge so downloads always resolve to the newest release automatically.
  - After staging the signed `dist/Editerya.apk`, CI installs the Revyl CLI and uploads the signed APK to Revyl Android App ID `70a914d5-e4fe-4441-85bb-44857ec7287d` using `REVYL_API_KEY`.
  - **`MCP` Branch Bundled Test Video (`assets/bundled_test_video/`):** On the `MCP` test branch, an uncompressed (`noCompress += "mkv"`) 4K 10-bit `.mkv` clip is bundled in `app/src/main/assets/bundled_test_video/` and automatically extracted once into `filesDir/bundled_test_video/` and pre-selected on fresh app launch (`MainActivity` → `MainViewModel.preloadBundledTestVideoIfNeeded()`, with `<files-path>` `FileProvider` support for external playback) to enable zero-setup remote Revyl device testing without affecting unit/Robolectric tests or incoming share intents.
