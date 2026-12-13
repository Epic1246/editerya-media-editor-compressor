# Architecture Overview

## Layered Package Structure

The application (`applicationId = "com.editerya"`, `minSdk = 24`, `targetSdk = 36`, `compileSdk = 36.1`) is organized into five layers under `app/src/main/java/com/example/`:

- **`domain/`** — Pure Kotlin models, media calculations, and parsers with full JVM unit-test coverage:
  - `MediaModels.kt`: `MediaInfo`, `ModeConfigState`, `ProcessingMode` (12 modes), `EncoderCapabilities`, `LiveCpuStatus`, `EncodingState`, and `supportsMedia3HardwareTurbo`.
  - `FfmpegMath.kt`: Adaptive 2-Pass ABR math, VFR rate resolution, aspect-ratio/SAR scaling (`buildScaleFilter`), keyframe seek safety, safe MKV/MP4 container selection, HDR10/colorimetry VUI planning, and command construction.
  - `CustomFfmpegParser.kt`: Multi-step FFmpeg/FFprobe command parser, desktop codec adapter, and sandbox `workDir` path router.
  - `SubtitleParser.kt`: SRT/ASS/SSA/VTT parser, Windows-1254/UTF-8 BOM smart decoding, ASS generator, and binary-search preview cues.
  - `Media3CompatibilityAdvisor.kt`: Upfront container/audio/video/HDR compatibility classifier for MediaCodec Turbo.
  - `CpuTopology.kt`: Heterogeneous big.LITTLE cluster discovery, SIMD capability probing (`NEON`, `DotProd`, `I8MM`), and thread-profile planning.
  - `AiSubtitlePlanner.kt` & `AiLanguageCatalog.kt`: ASR model routing, utterance chunking, delimiter-batched translation planning, and language registry.
  - `AppLocalization.kt`: Bilingual (`tr` / `en`) string table (`AppStrings` interface — intentionally not a `data class` to stay below ART's 255-parameter constructor limit).
- **`data/`** — Native and Android platform engines:
  - `FfmpegEngine.kt`: Zero-copy `saf:` input binding, FFprobe metadata/side-data extraction, encoder/filter capability probing, normalized `fflab-ffmpeg-exec-*` executor, and `FFprobeKit` runner.
  - `Media3TurboEngine.kt` & `DirectMediaCodecTranscoder.kt`: Hardware MediaCodec transcoding pipelines with 3-tier fallback and EGL surface rendering.
  - `MediaStoreSaver.kt`, `PreferencesRepository.kt`, `DeviceCodecInventory.kt`, `VideoFrameScrubber.kt`, `FfmpegPreviewClipEngine.kt`.
- **`ai/`** — External model catalog and zero-copy SAF folder discovery (`AiModelManager.kt`).
- **`service/`** — Foreground orchestration and isolated worker processes:
  - `EncodingForegroundService.kt`: Primary job orchestrator, foreground notification & live status updates, progress throttling, and output saving via `MediaStore`.
  - `AiModelDownloadService.kt`: Dedicated `dataSync` foreground service (`stopWithTask="false"`) for background-resilient AI model downloads with `HTTP Range` resume, sliding WakeLock protection, and notification-shade cancellation.
  - `OemBackgroundSupport.kt`: PackageManager-verified OEM App Launch / Auto-Start detector (`Honor/Huawei`, `Xiaomi/Redmi/POCO`, `OPPO/Realme/OnePlus`, `Vivo/iQOO`, `Asus`, `Meizu`) so startup App Launch guidance is shown strictly on devices that actually ship one.
  - `EncodingJobController.kt`: Monotonic `runId` state guard preventing stale callbacks after cancellation.
  - `RemoteFfmpegWorkerService.kt` (`android:process=":encoder"`): Headless software FFmpeg worker.
  - `RemoteAiSubtitleService.kt` (`android:process=":encoder"`): Headless offline VAD/ASR/translation worker.
  - `RemoteTurboWorkerService.kt` (`android:process=":turbo"`): Headless hardware MediaCodec worker.
  - `CpuPerformanceBooster.kt` & `NativeCpuAffinity.kt` (`app/src/main/cpp/cpu_affinity.c`): Neutral scheduling normalization, affinity unlock, and Scudo allocator decay control.
  - `BackgroundExecutionGuard.kt`: Sliding partial wake-lock renewal and background liveness protection.
- **`ui/`** — Jetpack Compose screens (`ModeConfigScreen`, `ProcessingScreen`, `TurboProcessingScreen`, etc.), reusable components, theme, and `MainViewModel.kt`.

## Multi-Process Isolation (`:encoder` and `:turbo`)

Android OEM power and game-mode daemons frequently restrict sustained CPU workloads executing inside the foreground UI Activity process into narrow cpuset/affinity masks (e.g. 3 cores) even under normal thermal conditions.

To avoid UI-process throttling and hardware codec contention, heavy pipelines run in dedicated headless processes bound via `BIND_AUTO_CREATE | BIND_IMPORTANT`:

| Process | Services | Responsibility | Key Properties |
| :--- | :--- | :--- | :--- |
| Main UI | `MainActivity`, `EncodingForegroundService`, `AiModelDownloadService` | Compose UI, SAF pickers, MediaStore saving, background model downloads, job coordination | `appCategory="video"`, `isGame="false"` |
| `:encoder` | `RemoteFfmpegWorkerService`, `RemoteAiSubtitleService` | Software FFmpeg encoding/probing and offline AI subtitle inference | Full CPU affinity unlocked; opens zero-copy `ffkitsaf:` FDs directly via shared UID |
| `:turbo` | `RemoteTurboWorkerService` | Media3 Transformer & `DirectMediaCodecTranscoder` | Isolated EGL/MediaCodec VPU lifecycle separate from UI and `:encoder` |

All workers fall back transparently to in-process execution if binding is unavailable in restricted or test environments.

## Zero-Copy SAF Storage Pipeline

- Input media files are **never copied** into `cacheDir`. `FfmpegEngine.resolveInputPath` requests a fresh `FFmpegKitConfig.getSafParameterForRead` descriptor per step (`256 KB` buffered `ffkitsaf:` reader).
- Each step receives its own fresh SAF descriptor (`inputTokenProvider`) because single-use SAF descriptors cannot be reused across multi-pass steps.
- Temporary encoded outputs are written inside a per-job `workDir` under `cacheDir`, copied into public `MediaStore` (`Movies/Editerya`, `Music/Editerya`, `Pictures/Editerya`, `Documents/Editerya`), and cleaned up on completion or failure.
