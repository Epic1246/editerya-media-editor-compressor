# Hardware MediaCodec Turbo Pipeline

## Process & Engine Architecture

Hardware-accelerated transcoding runs in an isolated headless worker process (`RemoteTurboWorkerService` · `android:process=":turbo"`) bound from `EncodingForegroundService` via `RemoteTurboWorkerClient` using a compact binary IPC codec (`TurboIpcCodec`).

Separating `:turbo` from both the UI process and `:encoder` prevents:
- UI-process cpuset/affinity clamping during sustained transcoding (via `:turbo`'s neutral non-ADPF `nice=0` all-thread affinity guard in `CpuPerformanceBooster`, avoiding Honor/Snapdragon PowerHAL `8/8` ↔ `restricted` core-mask ping-pong),
- EGL/OpenGL surface contention with Compose rendering, and
- Native memory/VPU lifecycle overlap with software FFmpeg or AI inference sessions (10-bit HEVC hardware output verification inside `:turbo` uses zero-JNI `MediaExtractor` via `probeTenBitViaExtractor` instead of loading 40 MB of FFmpegKit/FFprobeKit JNI while 4K 10-bit EGL/DMA-BUF buffers are active).

`supportsMedia3HardwareTurbo(media, config)` enables Turbo for target-size modes, video/audio CRF modes, precise CRF trims, and hardsub renders, while automatically staying on software FFmpeg when `preserveSubtitles` is enabled on subtitled media (since Media3 Transformer does not copy embedded soft-subtitle tracks).

## Two-Engine Hardware Execution & 10-Bit → 8-Bit Color Fidelity

1. **`Media3TurboEngine` (Primary Media3 Transformer Path — Tier 1 & Tier 3):**
   - Uses `TurboEncoderFactory` wrapping `DefaultEncoderFactory` across all resolutions (including 1440p and 4K) with non-realtime `KEY_PRIORITY = 1`, chip-validated finite `KEY_OPERATING_RATE`, exact post-`FrameDropEffect` `KEY_FRAME_RATE` synchronization (preventing 60/120 → 30 FPS and VFR per-frame bitrate halving while keeping FFprobe's true average VFR FPS), `AVCProfileHigh` (H.264), `.cq`/`low_latency`/alias encoder filtering, automatic MediaTek VBR routing (`c2.mtk.*`), tight decimal-MB bitrate margins, and in-place CBR → VBR → `CleanHardwareEncoderFactory` fallback.
   - **Automatic 10-Bit/HDR → 8-Bit OpenGL GPU Tone-Mapping:** `resolveCompositionHdrMode(wants10BitHevc)` keeps `HDR_MODE_KEEP_HDR` for 10-bit HEVC outputs and unconditionally selects **`Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL`** across **all** 8-bit SDR tiers (including Tier 1). Bypassing Qualcomm/OEM `HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_MEDIACODEC` (`KEY_COLOR_TRANSFER_REQUEST`) eliminates washed-out/grey un-tonemapped PQ/BT.2020 frames at ~0–5% GPU shader cost (0% on SDR sources), while stamping explicit BT.709 SDR tags across every tier (`DefaultEncoderFactory` and `CleanHardwareEncoderFactory`).
   - Supports zero-garbage GPU hardsub overlays (`SubtitleBitmapOverlay` via Media3 `OverlayEffect`), frame-rate conversion, scaling, and a 3-tier recovery chain with a brief VPU cooldown window between tiers.
2. **`DirectMediaCodecTranscoder` (Direct Zero-Copy EGL Surface Path — Tier 2):**
   - Drives `MediaExtractor -> MediaCodec (decoder) -> EGL Surface -> MediaCodec (encoder) -> MediaMuxer` directly for supported MP4/MKV streams.
   - Configures non-realtime `KEY_PRIORITY = 1`, explicit `AVCProfileHigh` (CABAC + 8×8 DCT) for 8-bit H.264 and `HEVCProfileMain` for 8-bit H.265 (with clean fallback), preserves 10-bit HEVC Main10 / HDR signaling via EGL ES 3.0 RGBA1010102 when supported, and stamps explicit BT.709 SDR tags on 10-bit SDR → 8-bit and HD SDR outputs.
   - Whenever an HDR source (`isMediaFormatHdr || request.sourceIsHdr`) targets 8-bit SDR, `DirectMediaCodecTranscoder` unconditionally returns `ERROR_HDR_NEEDS_OPENGL` so HDR → 8-bit never falls into broken decoder-level `KEY_COLOR_TRANSFER_REQUEST` washout and always routes cleanly to Media3's OpenGL GPU shader.
   - Enforces clean codec stop/release ordering and explicit `MediaMuxer.stop()` verification so truncated files never report success.

## Upfront Diagnostics & Progressive Recovery

Before starting hardware encoding, `Media3CompatibilityAdvisor.diagnose` compares probed `MediaInfo` against `DeviceCodecInventory` to identify container, audio, video, or HDR incompatibilities upfront:

1. **Step 1 — Silent Remux / Pre-Cut:** For incompatible containers or long-movie trims, FFmpeg performs a fast lossless pre-cut or remux into a temporary file so MediaCodec only processes the exact clip bracket (`computeAdjustedTrimConfigAfterPreCut`).
2. **Step 2 — Audio-Only AAC Prep:** Converts unsupported audio codecs (e.g. DTS/TrueHD/E-AC-3/AC-3/Vorbis/PCM) to AAC while keeping video lossless, then automatically slides back to Turbo:
   - Pre-selects the active FFmpeg mode's configured audio bitrate (`resolvePreferredAudioRecoveryBitrateKbps`), while keeping the full quick-chip ladder from **`64k` & `96k`** up to source quality (`768k`).
   - Prevents false "video incompatible" CRF fallbacks on multichannel sources by downmixing `>2ch` (5.1/7.1) to stereo (`-ac 2`) at `<= 192k`, capping `7.1` (`>6ch`) to `5.1` (`-ac 6`), disabling MP4 AAC priming edit-lists (`-use_editlist 0`), enforcing safe 5.1 FDK-AAC minimum bitrate floors (`24k/ch`), and automatically setting `forceAudioReencode = true` on Tier 2/3 if Tier 1 AAC pass-through fails.
3. **Step 3 — Video-Only or Video+Audio CRF Prep:** Runs software FFmpeg inside `:encoder` into a temporary MP4 when hardware decoders reject the source bitstream, then hands back to `:turbo`.
4. **Missing Audio Rescue (`rescueMissingTurboAudio`):** Verifies the muxed output via `FfmpegEngine.probeEncodedOutput` and remuxes or re-encodes audio if a hardware muxer silently dropped the audio track.
