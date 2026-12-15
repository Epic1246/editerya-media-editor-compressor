# Architecture Overview

## Layered Package Structure

The application (`applicationId = "com.editerya"`, `namespace = "com.editerya"`, `minSdk = 24`, `targetSdk = 36`, `compileSdk = 36.1`) is organized into six packages under `app/src/main/java/com/editerya/`:

- **`domain/`** — Pure Kotlin models, media calculations, and parsers with full JVM unit-test coverage:
  - `MediaModels.kt`: `MediaInfo` (including `needsHdrToSdrTonemap` and `isWideGamutSdr`), `ModeConfigState`, `ProcessingMode` (12 modes), `EncoderCapabilities`, `LiveCpuStatus`, `EncodingState`, and `supportsMedia3HardwareTurbo`.
  - `FfmpegMath.kt` & `HdrSdrColorScience.kt`: Adaptive 2-Pass ABR math with 10-tier anti-overshoot budgeting, strict `< 700 kbps` resolution/FPS recommendation gating, VFR rate resolution, aspect-ratio/SAR scaling (`buildScaleFilter`), keyframe seek safety, safe MKV/MP4 container selection, raw FFmpeg `-pix_fmt` command construction (zero extra FFmpeg 10-bit/HDR color filters), and shared ITU-R BT.2390-9 color math for MediaCodec.
  - `CustomFfmpegParser.kt`: Multi-step FFmpeg/FFprobe command parser, desktop codec adapter, and sandbox `workDir` path router.
  - `SubtitleParser.kt`: SRT/ASS/SSA/VTT parser, Windows-1254/UTF-8 BOM smart decoding, ASS generator, binary-search preview cues, and `SubtitleFontOption` (9 bundled static bold fonts: 3 primary + 6 expandable, including native Arabic/Thai/Hindi/Cyrillic/Greek).
  - `Media3CompatibilityAdvisor.kt`: Upfront container/audio/video/HDR compatibility classifier, FFmpeg-aligned audio recovery bitrate pre-selection (`64k`–`768k`), and multichannel safety rules for MediaCodec Turbo.
  - `CpuTopology.kt`: Heterogeneous big.LITTLE cluster discovery, SIMD capability probing (`NEON`, `DotProd`, `I8MM`), thread-profile planning, and hardware-only `ActivePerformanceStamps` badges.
  - `AiSubtitlePlanner.kt` & `AiLanguageCatalog.kt`: ASR model routing, utterance chunking, script-aware `prefill_128` delimiter-batched Hy-MT3 translation planning, 4-layer zero-leak validation, and language registry.
  - `AppLocalization.kt`: Bilingual (`tr` / `en`) string table (`AppStrings` interface — intentionally not a `data class` to stay below ART's 255-parameter constructor limit).
- **`data/`** — Native and Android platform engines:
  - `FfmpegEngine.kt`: Zero-copy `saf:` input binding, FFprobe metadata/side-data extraction (including Dolby Vision side-data and ~3 ms `MediaExtractor` 10-bit colorimetry recovery), encoder/filter capability probing, `libass` fontconfig registration (`fontsDir` + Android `/system/fonts` fallback), normalized `fflab-ffmpeg-exec-*` executor, and `FFprobeKit` runner.
  - `Media3TurboEngine.kt` & `DirectMediaCodecTranscoder.kt`: Hardware MediaCodec transcoding pipelines with Audio-First video-only Media3 execution (lossless `extractAudioCopyToM4a` + `preTranscodeAudioToAac`), single-pass CBR-first (non-MediaTek) / VBR (MediaTek) anti-overshoot rate control without `KEY_OPERATING_RATE` throttling, clean single-tap GL_LINEAR OES/YUV rendering with native buffer sizing and stride alignment, Studio ITU-R BT.2390-9 OpenGL ES 3.0 GPU HDR→SDR tone-mapping, zero-JNI `MediaExtractor` 10-bit verification, and EGL surface rendering.
  - `FfmpegPreviewClipEngine.kt` & `VideoFrameScrubber.kt`: Hardware-first timeline frame scrubbing plus the 3-tier silent background preview engine (`DIRECT_MEDIA3` → `AUDIO_ONLY_FFMPEG` via `FilteringMediaSource` + `MergingMediaSource` → `FULL_FFMPEG`).
  - `SubtitleBitmapOverlay.kt`, `MediaStoreSaver.kt`, `PreferencesRepository.kt`, `DeviceCodecInventory.kt`.
- **`ai/`** — Offline 16-file AI model catalog and zero-permission private storage management (`filesDir/ai_models/`) (`AiModelManager.kt`).
- **`service/`** — Foreground orchestration and isolated worker processes:
  - `EncodingForegroundService.kt`: Primary job orchestrator, foreground notification & live status updates (including Audio-First split-file live MB telemetry via `sampleLiveTurboSizeKb`), progress throttling, and output saving via `MediaStore`.
  - `AiModelDownloadService.kt`: Dedicated `dataSync` foreground service (`stopWithTask="false"`) for parallel background-resilient AI model downloads with `HTTP Range` resume, sliding WakeLock protection, and notification-shade cancellation.
  - `OemBackgroundSupport.kt`: PackageManager-verified OEM App Launch / Auto-Start detector (`Honor/Huawei`, `Xiaomi/Redmi/POCO`, `OPPO/Realme/OnePlus`, `Vivo/iQOO`, `Asus`, `Meizu`) so startup App Launch guidance is shown strictly on devices that actually ship one.
  - `EncodingJobController.kt`: Monotonic `runId` state guard preventing stale callbacks after cancellation.
  - `RemoteFfmpegWorkerService.kt` (`android:process=":encoder"`): Headless software FFmpeg worker.
  - `RemoteAiSubtitleService.kt` (`android:process=":encoder"`): Headless offline VAD/ASR/translation worker supporting both full 3-stage generation and direct Stage-3 Hy-MT3 translation of already-loaded subtitles.
  - `RemoteTurboWorkerService.kt` (`android:process=":turbo"`): Headless hardware MediaCodec worker.
  - `CpuPerformanceBooster.kt` & `NativeCpuAffinity.kt` (`app/src/main/cpp/cpu_affinity.c`, JNI `Java_com_editerya_service_NativeCpuAffinity_*`): Neutral non-ADPF `nice=0` scheduling normalization, full-core affinity unlock (for both `:encoder` and `:turbo`), and Scudo allocator decay control.
  - `BackgroundExecutionGuard.kt`: Sliding partial wake-lock renewal and background liveness protection.
- **`ui/`** — Jetpack Compose screens (`ModeConfigScreen`, `ProcessingScreen`, `TurboProcessingScreen`, `AiSubtitleProcessingScreen`, `HistorySheet`), reusable components (`AiSubtitleStudioCard`, `SubtitleStudioSection`, `EncoderControls`, etc.), Cream & Cello theme, and `MainViewModel.kt` (including process-scoped `GeneratedSubtitleSessionCache`).
- **`util/`** — Crash diagnostics persistence (`CrashDiagnostics.kt`, stored inside private `filesDir`).

## Multi-Process Isolation (`:encoder` and `:turbo`)

Android OEM power and game-mode daemons frequently restrict sustained CPU workloads executing inside the foreground UI Activity process into narrow cpuset/affinity masks (e.g. 3 cores) even under normal thermal conditions.

To avoid UI-process throttling and hardware codec contention, heavy pipelines run in dedicated headless processes bound via `BIND_AUTO_CREATE | BIND_IMPORTANT`:

| Process | Services | Responsibility | Key Properties |
| :--- | :--- | :--- | :--- |
| Main UI | `MainActivity`, `EncodingForegroundService`, `AiModelDownloadService` | Compose UI, SAF pickers, MediaStore saving, background model downloads, job coordination | `appCategory="video"`, `isGame="false"` |
| `:encoder` | `RemoteFfmpegWorkerService`, `RemoteAiSubtitleService` | Software FFmpeg encoding/probing and offline AI subtitle inference | Full CPU affinity unlocked; opens zero-copy `ffkitsaf:` FDs directly via shared UID |
| `:turbo` | `RemoteTurboWorkerService` | Media3 Transformer & `DirectMediaCodecTranscoder` | Isolated EGL/MediaCodec VPU lifecycle, neutral non-ADPF `nice=0` affinity guard, zero-JNI `MediaExtractor` 10-bit verification |

All workers fall back transparently to in-process execution if binding is unavailable in restricted or test environments.

## Zero-Copy SAF Storage Pipeline

- Input media files are **never copied** into `cacheDir`. `FfmpegEngine.resolveInputPath` requests a fresh `FFmpegKitConfig.getSafParameterForRead` descriptor per step (`256 KB` buffered `ffkitsaf:` reader).
- Each step receives its own fresh SAF descriptor (`inputTokenProvider`) because single-use SAF descriptors cannot be reused across multi-pass steps.
- Temporary encoded outputs are written inside a per-job `workDir` under `cacheDir`, copied into public `MediaStore` (`Movies/Editerya`, `Music/Editerya`, `Pictures/Editerya`, `Documents/Editerya`), and cleaned up on completion or failure.
