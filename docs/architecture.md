# Architecture Overview

## Layered Package Structure

The application (`applicationId = "com.editerya"`, `namespace = "com.editerya"`, `minSdk = 24`, `targetSdk = 36`, `compileSdk = 36.1`) is organized into five layers under `app/src/main/java/com/editerya/`:

- **`domain/`** — Pure Kotlin models, media calculations, and parsers with full JVM unit-test coverage:
  - `MediaModels.kt`: `MediaInfo` (including `isUhd4kOrLarger`, SEI-aware `isHdrVideo`, genuine-HDR `isRealHdrSource`, primary audio `audioLanguage`/`audioTitle`, and `attachmentStreamCount`), `ModeConfigState`, `ProcessingMode` (12 modes), `EncoderCapabilities`, `LiveCpuStatus`, `EncodingState` (including `Running.isSavingToStorage`), and `supportsMedia3HardwareTurbo`.
  - `FfmpegMath.kt`: Adaptive `slow` 2-Pass ABR math, live FFmpeg/MediaCodec bitrate readouts, strict `<700 kbps` guard & smart BPP resolution advisor, ultrawide long-edge resolution badge detection, H.264 hardware low-BPP limit checks (`shouldWarnHardwareH264LowBpp`, `resolveHardwareH264SafeStepDown`), unified multichannel AAC downmix (`resolveSafeAacTargetChannels`), VFR rate resolution, color-pinned aspect-ratio/SAR scaling (`buildScaleFilter`), keyframe seek safety, chapter/stream-metadata-safe trimming with output `-t` capping, subtitle `-bsf:s setts` timestamp/duration clamping, and audio/multi-subtitle/attachment tag restoration (`appendTrimDurationAndMetadataArgs`), rounding-safe trim end validation & clamping (`isTrimEndBeyondDuration`, `formatSliderTimestamp`), safe MKV/MP4 container selection (keeping ISO-BMFF `mov_text`/`tx3g` sources in `.mp4` with `-c:s copy` and transcoding `mov_text`/`tx3g` to `srt` when muxing into `.mkv`/`.mka`), complete SDR/4K wide-gamut/HDR10/HLG color planning (`setparams` MP4 `colr` tagging + VUI/SEI, Vulkan `libplacebo` BT.2390 8-bit HDR→SDR tone-mapping with targeted HDR10 side-data cleanup, perceptual wide-gamut SDR→BT.709 gamut compression, and CPU `zscale` fallback), and command construction.
  - `CustomFfmpegParser.kt` & `CustomCommandTurboCompatibility.kt`: Multi-step FFmpeg/FFprobe command parser, desktop codec adapter (with Vulkan/`hwupload` flag preservation when `libplacebo` is explicitly used), sandbox `workDir` path router, and safe Custom Command → MediaCodec Turbo eligibility/config translation.
  - `SubtitleParser.kt`: SRT/ASS/SSA/VTT parser, Windows-1254/UTF-8 BOM smart decoding, ASS generator, binary-search preview cues, and `SubtitleFontOption` (9 bundled static bold fonts: 3 primary + 6 expandable, including native Arabic/Thai/Hindi/Cyrillic/Greek).
  - `Media3CompatibilityAdvisor.kt`: Upfront container/audio/video/HDR compatibility classifier, FFmpeg-aligned audio recovery bitrate pre-selection (`64k`–`768k`), and multichannel safety rules for MediaCodec Turbo.
  - `CpuTopology.kt`: Heterogeneous big.LITTLE cluster discovery, SIMD capability probing (`NEON`, `DotProd`, `I8MM`), clean hardware-only performance stamps, and thread-profile planning.
  - `AiSubtitlePlanner.kt` & `AiLanguageCatalog.kt`: Multi-window Auto-LID, Qwen3-first specialist Auto-ASR routing, direct subtitle translation planning, utterance chunking, script-aware `prefill_128` Hy-MT3 batching with leak/loop guards, and language registry.
  - `AppLocalization.kt`: Bilingual (`tr` / `en`) string table (`AppStrings` interface — intentionally not a `data class` to stay below ART's 255-parameter constructor limit).
- **`data/`** — Native and Android platform engines:
  - `FfmpegEngine.kt`: Zero-copy `saf:` input binding, FFprobe stream + 10-bit frame-0 SEI + `MediaExtractor` metadata/color/audio-channel/audio-tag/attachment-count extraction, encoder/filter capability probing (including cached 64×64 Vulkan `libplacebo` smoke test and `resolveHdrTonemapPlan`), `libass` fontconfig registration (`fontsDir` + Android `/system/fonts` fallback), normalized `fflab-ffmpeg-exec-*` executor with per-step `MonotonicFfmpegProgressTracker` (`StatisticsCallback` high-water guard), and `FFprobeKit` runner.
  - `Media3TurboEngine.kt` & `DirectMediaCodecTranscoder.kt`: Hardware MediaCodec transcoding pipelines with Direct-first 10-bit non-HDR routing on API 33+ (`RGBA_1010102` + `COLOR_Format32bitABGR2101010` with `COLOR_FormatSurface` fallback), Direct-first 8-bit H.264 & `hevc8` zero-copy OpenGL ES 3.0 `ShaderColorMode` pipelines (`HDR_PQ_TO_SDR_BT2390` & `HDR_HLG_TO_SDR_BT2390` with BT.1886 `L^(1/2.2)` inverse display EOTF, `WIDE_GAMUT_BT2020_SDR_TO_BT709`, zero-overhead `PASSTHROUGH`), Media3 `HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL` fallback, AOSP extended color-standard unwrapping, `MediaMuxer` `colr` backfill & 8-bit HDR static-info stripping, 3-tier recovery, and strict `KEY_PROFILE` / FFprobe 10-bit output verification.
  - `FfmpegPreviewClipEngine.kt` & `VideoFrameScrubber.kt`: Hardware-first timeline frame scrubbing plus the 3-tier silent background preview engine (`DIRECT_MEDIA3` → `AUDIO_ONLY_FFMPEG` via `FilteringMediaSource` + `MergingMediaSource` with optional end-flush margin → `FULL_FFMPEG`).
  - `SubtitleBitmapOverlay.kt`, `MediaStoreSaver.kt`, `PreferencesRepository.kt`, `DeviceCodecInventory.kt`.
- **`ai/`** — Offline 16-file AI model catalog and zero-permission private storage management (`filesDir/ai_models/`) (`AiModelManager.kt`).
- **`service/`** — Foreground orchestration and isolated worker processes:
  - `EncodingForegroundService.kt`: Primary job orchestrator, foreground notification & live status updates (including `[HDR→SDR]` / `[Gamut→BT.709]` engine logs, automatic Vulkan→`zscale` runtime retry across main and Turbo prep encodes, and forced `100%` `"Saving to gallery…"` state/notification emission before `MediaStoreSaver.saveToPublicStorage`), split Audio-First live MB telemetry (`sampleLiveTurboSizeKb`), progress throttling, and output saving via `MediaStore`.
  - `AiModelDownloadService.kt`: Dedicated `dataSync` foreground service (`stopWithTask="false"`) for parallel background-resilient AI model downloads with `HTTP Range` resume, sliding WakeLock protection, and notification-shade cancellation.
  - `OemBackgroundSupport.kt`: PackageManager-verified OEM App Launch / Auto-Start detector (`Honor/Huawei`, `Xiaomi/Redmi/POCO`, `OPPO/Realme/OnePlus`, `Vivo/iQOO`, `Asus`, `Meizu`) so startup App Launch guidance is shown strictly on devices that actually ship one.
  - `EncodingJobController.kt`: Monotonic `runId` state guard preventing stale callbacks after cancellation.
  - `RemoteFfmpegWorkerService.kt` (`android:process=":encoder"`): Headless software FFmpeg worker.
  - `RemoteAiSubtitleService.kt` (`android:process=":encoder"`): Headless offline VAD/ASR/translation worker.
  - `RemoteTurboWorkerService.kt` (`android:process=":turbo"`): Headless hardware MediaCodec worker (`TurboIpcCodec` forwards full color and HDR static metadata).
  - `CpuPerformanceBooster.kt` & `NativeCpuAffinity.kt` (`app/src/main/cpp/cpu_affinity.c`, JNI `Java_com_editerya_service_NativeCpuAffinity_*`): Neutral non-ADPF `nice=0` scheduling normalization, full-core affinity unlock (for both `:encoder` and `:turbo`), and Scudo allocator decay control.
  - `BackgroundExecutionGuard.kt`: Sliding partial wake-lock renewal and background liveness protection.
- **`ui/`** — Jetpack Compose screens (`ModeConfigScreen` with `OutputAndCommandPreviewCard` copy/Customize shortcut and `PresetSection` `FAST`/`VERYSLOW` notes, `ProcessingScreen` with separate H.264 hardware limit warning dialog prioritizing safe resolution step-down and zero-overhead `ffmpeg_finalizing_info_card` at `100%` / `isSavingToStorage` / 4 s stall at `>= 88%`, `TurboProcessingScreen`, `AiSubtitleProcessingScreen`), reusable components (`MediaHeroCard` with Cancel/Clear action and centered animated editorial `"Auto-added"` label above it after `editCompletedOutput`, plus active-selection `EditorialPencilIcons`), `GeneratedSubtitleSessionCache`, theme, and `MainViewModel.kt` (`clearSelectedMedia`, `mediaAutoAddedFromEdit`).

## Multi-Process Isolation (`:encoder` and `:turbo`)

Android OEM power and game-mode daemons frequently restrict sustained CPU workloads executing inside the foreground UI Activity process into narrow cpuset/affinity masks (e.g. 3 cores) even under normal thermal conditions.

To avoid UI-process throttling and hardware codec contention, heavy pipelines run in dedicated headless processes bound via `BIND_AUTO_CREATE | BIND_IMPORTANT`:

| Process | Services | Responsibility | Key Properties |
| :--- | :--- | :--- | :--- |
| Main UI | `MainActivity`, `EncodingForegroundService`, `AiModelDownloadService` | Compose UI, SAF pickers, MediaStore saving, background model downloads, job coordination | `appCategory="video"`, `isGame="false"` |
| `:encoder` | `RemoteFfmpegWorkerService`, `RemoteAiSubtitleService` | Software FFmpeg encoding/probing and offline AI subtitle inference | Full CPU affinity unlocked; opens zero-copy `ffkitsaf:` FDs directly via shared UID |
| `:turbo` | `RemoteTurboWorkerService` | `DirectMediaCodecTranscoder` & Media3 Transformer | Isolated EGL/MediaCodec VPU lifecycle, zero-copy GLSL ES 3.0 BT.2390 / BT.2020→BT.709 8-bit shaders, neutral non-ADPF `nice=0` affinity guard, full color/HDR IPC, strict `KEY_PROFILE` / FFprobe 10-bit verification |

All workers fall back transparently to in-process execution if binding is unavailable in restricted or test environments.

## Zero-Copy SAF Storage Pipeline

- Input media files are **never copied** into `cacheDir`. `FfmpegEngine.resolveInputPath` requests a fresh `FFmpegKitConfig.getSafParameterForRead` descriptor per step (`256 KB` buffered `ffkitsaf:` reader).
- Each step receives its own fresh SAF descriptor (`inputTokenProvider`) because single-use SAF descriptors cannot be reused across multi-pass steps.
- Temporary encoded outputs are written inside a per-job `workDir` under `cacheDir`, copied into public `MediaStore` (`Movies/Editerya`, `Music/Editerya`, `Pictures/Editerya`, `Documents/Editerya`), and cleaned up on completion or failure.
