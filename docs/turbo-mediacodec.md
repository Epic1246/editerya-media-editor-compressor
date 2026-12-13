# Hardware MediaCodec Turbo Pipeline

## Process & Engine Architecture

Hardware-accelerated transcoding runs in an isolated headless worker process (`RemoteTurboWorkerService` · `android:process=":turbo"`) bound from `EncodingForegroundService` via `RemoteTurboWorkerClient` using a compact binary IPC codec (`TurboIpcCodec`).

Separating `:turbo` from both the UI process and `:encoder` prevents:
- UI-process cpuset/affinity clamping during sustained transcoding,
- EGL/OpenGL surface contention with Compose rendering, and
- Native memory/VPU lifecycle overlap with software FFmpeg or AI inference sessions.

`supportsMedia3HardwareTurbo(media, config)` enables Turbo for target-size modes, video/audio CRF modes, precise CRF trims, and hardsub renders, while automatically staying on software FFmpeg when `preserveSubtitles` is enabled on subtitled media (since Media3 Transformer does not copy embedded soft-subtitle tracks).

## Two-Engine Hardware Execution

1. **`DirectMediaCodecTranscoder` (Fast Zero-Copy Surface Path):**
   - Drives `MediaExtractor -> MediaCodec (decoder) -> EGL Surface -> MediaCodec (encoder) -> MediaMuxer` directly for supported MP4/MKV streams.
   - Preserves 10-bit HEVC Main10 and HDR signaling where supported by the device encoder.
   - Enforces clean codec stop/release ordering and explicit `MediaMuxer.stop()` verification so truncated files never report success.
2. **`Media3TurboEngine` (Media3 Transformer Path):**
   - Uses `CleanHardwareEncoderFactory` to select hardware AVC/HEVC encoders cleanly, supports Bitmap/Canvas hardsub overlays (`SubtitleOverlayEffect`), frame-rate conversion, scaling, and HDR-to-SDR tone-mapping fallback when required by 8-bit targets.
   - Includes a 3-tier recovery chain (CBR/VBR adjustments, profile downgrade, audio transcode fallback) and enforces a brief VPU cooldown window when handing off between codecs.

## Upfront Diagnostics & Progressive Recovery

Before starting hardware encoding, `Media3CompatibilityAdvisor.diagnose` compares probed `MediaInfo` against `DeviceCodecInventory` to identify container, audio, video, or HDR incompatibilities upfront:

1. **Step 1 — Silent Remux / Pre-Cut:** For incompatible containers or long-movie trims, FFmpeg performs a fast lossless pre-cut or remux into a temporary file so MediaCodec only processes the exact clip bracket (`computeAdjustedTrimConfigAfterPreCut`).
2. **Step 2 — Audio-Only AAC Prep:** Converts unsupported audio codecs (e.g. DTS/TrueHD/Vorbis/PCM) to AAC while keeping video lossless, then automatically slides back to Turbo.
3. **Step 3 — Video-Only or Video+Audio CRF Prep:** Runs software FFmpeg inside `:encoder` into a temporary MP4 when hardware decoders reject the source bitstream, then hands back to `:turbo`.
4. **Missing Audio Rescue (`rescueMissingTurboAudio`):** Verifies the muxed output via `FfmpegEngine.probeEncodedOutput` and remuxes or re-encodes audio if a hardware muxer silently dropped the audio track.
