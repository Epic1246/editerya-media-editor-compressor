# Hardware MediaCodec Turbo Pipeline

## Process & Engine Architecture

Hardware-accelerated transcoding runs in an isolated headless worker process (`RemoteTurboWorkerService` · `android:process=":turbo"`) bound from `EncodingForegroundService` via `RemoteTurboWorkerClient` using a compact binary IPC codec (`TurboIpcCodec`, forwarding full probed color and HDR static metadata including `colorPrimaries`, `colorTransfer`, `colorSpace`, `colorRange`, `hdrMasterDisplay`, and `hdrMaxCll`).

Separating `:turbo` from both the UI process and `:encoder` prevents:
- UI-process cpuset/affinity clamping during sustained transcoding (via `:turbo`'s neutral non-ADPF `nice=0` all-thread affinity guard in `CpuPerformanceBooster`, avoiding Honor/Snapdragon PowerHAL `8/8` ↔ `restricted` core-mask ping-pong),
- EGL/OpenGL surface contention with Compose rendering, and
- Native memory/VPU lifecycle overlap with software FFmpeg or AI inference sessions.

**Strict 10-Bit Output Verification (`verifyTenBitSatisfied`):** Neither `Media3TurboEngine` nor `DirectMediaCodecTranscoder` trusts `ExportResult.colorInfo.lumaBitdepth` or requested encoder flags (`outputIs10Bit = null` on completion). `probeTenBitViaExtractor` (`evaluateExtractorTenBitFormat`) runs zero-JNI `MediaExtractor` inspection first and confirms 10-bit **only** when an explicit HEVC 10-bit `KEY_PROFILE` (`HEVCProfileMain10`, `HEVCProfileMain10HDR10`, or `HEVCProfileMain10HDR10Plus`) is present; if `KEY_PROFILE` is missing (even when HDR color tags exist), it returns `null` so `verifyTenBitSatisfied` falls back to `FfmpegEngine.probeEncodedOutput` for authoritative `pix_fmt`/`profile` verification.

`supportsMedia3HardwareTurbo(media, config)` enables Turbo for target-size modes, video/audio CRF modes, precise CRF trims, and hardsub renders, while automatically staying on software FFmpeg when `preserveSubtitles` is enabled on subtitled media (since Media3 Transformer does not copy embedded soft-subtitle tracks).

## Two-Engine Hardware Execution & Smart 10-Bit Routing

- **Why 10-Bit Routing Splits by Transfer Curve (`Media3TurboEngine.shouldPreferDirectForTenBit`):** Media3 Transformer `1.11.1` activates 10-bit EGL (`RGBA_1010102`) and `COLOR_Format32bitABGR2101010` **only** when `ColorInfo.isTransferHdr()` (`ST2084` PQ or `HLG`) is true; for 10-bit non-HDR-transfer sources (10-bit SDR, 4K BT.2020-primaries SDR, or partial-tag HEVC Main 10), Media3 downgrades the OpenGL surface to 8-bit `RGBA_8888` and discards HEVC SPS `matrix_coeffs`.
  - **10-bit HEVC without explicit PQ/HLG transfer (no Hardsub, API 33+ with `COLOR_Format32bitABGR2101010`):** Routes **`DirectMediaCodecTranscoder` FIRST** as Tier 1 for true end-to-end 10-bit EGL `RGBA_1010102` + `COLOR_Format32bitABGR2101010` transcoding, with Media3 Transformer as Tier 2 fallback.
  - **Explicit PQ/HLG HDR, Hardsub overlays, 8-bit encodes, or pre-API-33 / non-ABGR2101010 devices:** Routes **Media3 Transformer FIRST** as Tier 1, with `DirectMediaCodecTranscoder` as Tier 2 (non-Hardsub) and 30 FPS / clean-minimal recovery as Tier 3.

1. **`DirectMediaCodecTranscoder` (Direct Zero-Copy 8-Bit & 10-Bit EGL Surface Path):**
   - Drives `MediaExtractor -> MediaCodec (decoder) -> EGL ES 2.0/3.0 Surface -> MediaCodec (encoder) -> MediaMuxer` directly for supported MP4/MKV streams.
   - **10-Bit Surface Negotiation:** On API 33+ with `COLOR_Format32bitABGR2101010` (`0x7F00AAA2`) support, tries `COLOR_Format32bitABGR2101010` + `createInputSurface()` first alongside 10-bit EGL `RGBA_1010102` and `HEVCProfileMain10`/`Main10HDR10`, falling back automatically to `COLOR_FormatSurface` inside the same retry loop if an OEM codec rejects `ABGR2101010` in either `configure()` or `createInputSurface()`.
   - **Unified Color Resolution & `MediaMuxer` Backfill (`DirectTranscodeMath`):** Unwraps AOSP extended `KEY_COLOR_STANDARD` values (`>= 0x10000`, e.g. `0x10007` for unspecified primaries + BT.709 matrix), merges FFprobe color hints forwarded via `DirectTranscodeRequest`, preserves AOSP's 4K `COLOR_STANDARD_BT2020` wide-gamut default for 4K 10-bit partial-tag BT.709 sources, completes partial SDR tuples (`COLOR_TRANSFER_SDR_VIDEO` + `COLOR_RANGE_LIMITED`), fills missing decoder keys without overriding existing container keys, and backfills missing `KEY_COLOR_STANDARD` / `KEY_COLOR_TRANSFER` / `KEY_COLOR_RANGE` / `KEY_HDR_STATIC_INFO` onto `encoder.outputFormat` right before `MediaMuxer.addTrack()` so MP4 `colr` is always written.
   - Configures non-realtime `KEY_PRIORITY = 1`, explicit `AVCProfileHigh` (CABAC + 8×8 DCT) for 8-bit H.264 and `HEVCProfileMain` for 8-bit H.265 (with clean fallback), and enforces clean codec stop/release ordering plus explicit `MediaMuxer.stop()` verification so truncated files never report success.
2. **`Media3TurboEngine` (Media3 Transformer Path):**
   - Uses `TurboEncoderFactory` wrapping `DefaultEncoderFactory` across all resolutions (including 1440p and 4K) with non-realtime `KEY_PRIORITY = 1`, chip-validated finite `KEY_OPERATING_RATE`, exact post-`FrameDropEffect` `KEY_FRAME_RATE` synchronization (preventing 60/120 → 30 FPS and VFR per-frame bitrate halving while keeping FFprobe's true average VFR FPS), `AVCProfileHigh` (H.264), `.cq`/`low_latency`/alias encoder filtering, automatic MediaTek VBR routing (`c2.mtk.*`), tight decimal-MB bitrate margins, and in-place CBR → VBR → `CleanHardwareEncoderFactory` fallback.
   - Handles explicit PQ/HLG HDR (`HDR_MODE_KEEP_HDR` for 10-bit, MediaCodec/OpenGL HDR-to-SDR tone-mapping for 8-bit), zero-garbage GPU hardsub overlays (`SubtitleBitmapOverlay` via Media3 `OverlayEffect`), frame-rate conversion, scaling, and a 3-tier recovery chain with a brief VPU cooldown window between tiers.

## Upfront Diagnostics & Progressive Recovery

Before starting hardware encoding, `Media3CompatibilityAdvisor.diagnose` compares probed `MediaInfo` against `DeviceCodecInventory` to identify container, audio, video, or HDR incompatibilities upfront:

1. **Step 1 — Silent Remux / Pre-Cut:** For incompatible containers or long-movie trims, FFmpeg performs a fast lossless pre-cut or remux into a temporary file so MediaCodec only processes the exact clip bracket (`computeAdjustedTrimConfigAfterPreCut`).
2. **Step 2 — Audio-Only AAC Prep:** Converts unsupported audio codecs (e.g. DTS/TrueHD/E-AC-3/AC-3/Vorbis/PCM) to AAC while keeping video lossless, then automatically slides back to Turbo:
   - Pre-selects the active FFmpeg mode's configured audio bitrate (`resolvePreferredAudioRecoveryBitrateKbps`), while keeping the full quick-chip ladder from **`64k` & `96k`** up to source quality (`768k`).
   - Prevents false "video incompatible" CRF fallbacks on multichannel sources by downmixing `>2ch` (5.1/7.1) to stereo (`-ac 2`) at `<= 192k`, capping `7.1` (`>6ch`) to `5.1` (`-ac 6`), disabling MP4 AAC priming edit-lists (`-use_editlist 0`), enforcing safe 5.1 FDK-AAC minimum bitrate floors (`24k/ch`), and automatically setting `forceAudioReencode = true` on Tier 2/3 if Tier 1 AAC pass-through fails.
3. **Step 3 — Video-Only or Video+Audio CRF Prep:** Runs software FFmpeg inside `:encoder` into a temporary MP4 when hardware decoders reject the source bitstream, then hands back to `:turbo`.
4. **Missing Audio Rescue (`rescueMissingTurboAudio`):** Verifies the muxed output via `FfmpegEngine.probeEncodedOutput` and remuxes or re-encodes audio if a hardware muxer silently dropped the audio track.

## Live Telemetry & H.264 Hardware Limit Advisor

- **Split Audio-First Live MB Telemetry (`sampleLiveTurboSizeKb`):** During split Audio-First hardware Turbo encodes, `EncodingForegroundService` samples the active partial output file size off the main thread so live MB progress remains accurate throughout the encode.
- **Separate H.264 Low-BPP Hardware Limit Dialog (`ProcessingScreen`):** Before starting an H.264 Hardware Turbo encode at extreme compression ratios (`FfmpegMath.shouldWarnHardwareH264LowBpp`), `ProcessingScreen` presents a dedicated warning dialog (kept separate from the classic "In a Hurry" confirmation) offering one-tap switching to **H.265 Turbo**, applying `FfmpegMath.resolveHardwareH264SafeStepDown` resolution, or proceeding anyway.
