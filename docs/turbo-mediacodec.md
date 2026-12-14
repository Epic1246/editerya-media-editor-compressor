# Hardware MediaCodec Turbo Pipeline

## Process & Engine Architecture

Hardware-accelerated transcoding runs in an isolated headless worker process (`RemoteTurboWorkerService` · `android:process=":turbo"`) bound from `EncodingForegroundService` via `RemoteTurboWorkerClient` using a compact binary IPC codec (`TurboIpcCodec`).

Separating `:turbo` from both the UI process and `:encoder` prevents:
- UI-process cpuset/affinity clamping during sustained transcoding (via `:turbo`'s neutral non-ADPF `nice=0` all-thread affinity guard in `CpuPerformanceBooster`, avoiding Honor/Snapdragon PowerHAL `8/8` ↔ `restricted` core-mask ping-pong),
- EGL/OpenGL surface contention with Compose rendering, and
- Native memory/VPU lifecycle overlap with software FFmpeg or AI inference sessions (10-bit HEVC hardware output verification inside `:turbo` uses zero-JNI `MediaExtractor` via `probeTenBitViaExtractor` instead of loading 40 MB of FFmpegKit/FFprobeKit JNI while 4K 10-bit EGL/DMA-BUF buffers are active).

`supportsMedia3HardwareTurbo(media, config)` enables Turbo for target-size modes, video/audio CRF modes, precise CRF trims, and hardsub renders, while automatically staying on software FFmpeg when `preserveSubtitles` is enabled on subtitled media (since Media3 Transformer does not copy embedded soft-subtitle tracks).

## Two-Engine Hardware Execution, Audio-First & 10-Bit → 8-Bit Color Fidelity

1. **Audio-First Architecture (`Media3TurboEngine` + `DirectMediaCodecTranscoder`):**
   - **Pre-Transcode at 0%:** Whenever audio needs re-encoding (Discord/Gmail/WhatsApp AAC downscale, Opus/AC-3/MP3 → AAC, etc.), `DirectMediaCodecTranscoder.preTranscodeAudioToAac` runs **first at 0%** before video encoding begins (~0.3–1.2s). Broken or unsupported audio fails immediately at 0% with `ERROR_CODE_AUDIO_PROCESSING_FAILED` (routing straight to `OFFER_AUDIO_CONVERT`), while incompatible containers report `ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED` (`OFFER_REMUX`).
   - **Bypasses Media3 1.11.1 `AudioSampleExporter` EOS Crash:** With the pre-encoded AAC `.m4a` ready, Media3 Transformer runs strictly **video-only** (`setRemoveAudio(true)`, zero `ForceAudioEncodeProcessor`) and merges audio losslessly in ~40–150 ms via `DirectMediaCodecTranscoder.muxVideoAndAudioFiles`, permanently eliminating Media3 1.11.1's `AudioSampleExporter.queueEndOfStreamToEncoder()` `NullPointerException` (`ERROR_CODE_FAILED_RUNTIME_CHECK — Unexpected runtime error`) at 99–100%.
   - **Upfront Pass-Through Check:** When passing through existing AAC without re-encoding, `verifyAudioTrackReadable` performs a ~15 ms sample sanity check at 0%.
2. **`DirectMediaCodecTranscoder` (Studio ITU-R BT.2390-9 ES 3.0 GPU Shader — Tier 1 for 10-Bit/HDR → 8-Bit, Tier 2 Fallback):**
   - Drives `MediaExtractor -> MediaCodec (decoder) -> OpenGL ES 3.0 Surface -> MediaCodec (encoder) -> MediaMuxer` directly.
   - Selected automatically as **Tier 1** for non-Hardsub 10-bit HDR (PQ/HLG), wide-gamut BT.2020 SDR, and 10-bit SDR → 8-bit outputs (0% overhead on 8-bit SDR sources, which remain on Media3 Tier 1).
   - Runs a custom Studio **ITU-R BT.2390-9** ES 3.0 fragment shader (`__samplerExternal2DY2YEXT` with Limited/Full BT.2020 matrices + OES fallback) sharing exact color math with `HdrSdrColorScience` (203-nit ITU-R BT.2408 diffuse white, hue-preserving soft BT.2020 → BT.709 gamut compression, Stevens/Hunt perceptual contrast & saturation, exact BT.709 OETF, and triangular-PDF IGN dithering), replacing Media3's `sdrMaxLuminance = 500.0` green-channel dimming shader.
   - Configures non-realtime `KEY_PRIORITY = 1`, explicit `AVCProfileHigh` (CABAC + 8×8 DCT) for 8-bit H.264 and `HEVCProfileMain` for 8-bit H.265, preserves 10-bit HEVC Main10 / HDR signaling via EGL ES 3.0 RGBA1010102 when targeting 10-bit, and stamps explicit BT.709 SDR tags on 8-bit outputs.
3. **`Media3TurboEngine` (Primary Media3 Transformer Path — Tier 1 for 8-Bit SDR / 10-Bit HEVC / Hardsub, Tier 2/3 Fallback):**
   - Uses `TurboEncoderFactory` wrapping `DefaultEncoderFactory` across all resolutions with non-realtime `KEY_PRIORITY = 1`, chip-validated finite `KEY_OPERATING_RATE`, exact post-`FrameDropEffect` `KEY_FRAME_RATE` synchronization, `AVCProfileHigh` (H.264), `.cq`/`low_latency`/alias filtering, MediaTek VBR routing (`c2.mtk.*`), and in-place CBR → VBR → `CleanHardwareEncoderFactory` fallback.
   - Attaches **`Media3HdrSdrRestoreGlEffect`** right before `OverlayEffect` whenever Media3 itself tone-maps HDR → 8-bit SDR (Hardsub overlay jobs or Direct fallback), restoring ITU-R BT.2408 203-nit contrast, deep BT.709 blacks, and vivid saturation while keeping burned-in subtitles crisp white.
   - Marks `ERROR_CODE_FAILED_RUNTIME_CHECK` as recoverable across tiers and formats full exception root causes in diagnostic reports (`formatExportExceptionDetail`).
   - Round-trips `colorRange`, `hdrMasterDisplay`, and `hdrMaxCll` across `:turbo` IPC (`TurboIpcCodec`) so HDR peak nits and range are preserved identically in the isolated worker.

## Upfront Diagnostics & Progressive Recovery

Before starting hardware encoding, `Media3CompatibilityAdvisor.diagnose` compares probed `MediaInfo` against `DeviceCodecInventory` to identify container, audio, video, or HDR incompatibilities upfront:

1. **Step 1 — Silent Remux / Pre-Cut:** For incompatible containers or long-movie trims, FFmpeg performs a fast lossless pre-cut or remux into a temporary file so MediaCodec only processes the exact clip bracket (`computeAdjustedTrimConfigAfterPreCut`).
2. **Step 2 — Audio-Only AAC Prep:** Converts unsupported audio codecs (e.g. DTS/TrueHD/E-AC-3/AC-3/Vorbis/PCM) to AAC while keeping video lossless, then automatically slides back to Turbo:
   - Pre-selects the active FFmpeg mode's configured audio bitrate (`resolvePreferredAudioRecoveryBitrateKbps`), while keeping the full quick-chip ladder from **`64k` & `96k`** up to source quality (`768k`).
   - Prevents false "video incompatible" CRF fallbacks on multichannel sources by downmixing `>2ch` (5.1/7.1) to stereo (`-ac 2`) at `<= 192k`, capping `7.1` (`>6ch`) to `5.1` (`-ac 6`), normalizing AAC timestamps (`aresample=async=1:first_pts=0`), enforcing safe 5.1 FDK-AAC minimum bitrate floors (`24k/ch`), and pre-transcoding AAC via Audio-First whenever pass-through fails.
3. **Step 3 — Video-Only or Video+Audio CRF Prep:** Runs software FFmpeg inside `:encoder` into a temporary MP4 when hardware decoders reject the source bitstream, then hands back to `:turbo`.
4. **Missing Audio Rescue (`rescueMissingTurboAudio`):** Verifies the muxed output via `FfmpegEngine.probeEncodedOutput` and remuxes or re-encodes audio if a hardware muxer silently dropped the audio track.
