# Changelog

## v2.4.10
- **Vulkan `libplacebo` 8-Bit HDR→SDR Tone-Mapping & Wide-Gamut SDR→BT.709 Pipeline (`FFmpegKit Next`, `FfmpegMath`, `FfmpegEngine`, `EncodingForegroundService`, `CustomFfmpegParser`):**
  - Bundled static `Vulkan-Headers` (1.4.337) + `glslang 15.4.0` + `libplacebo v7.360.1` (`libc++_shared`, 16 KB ELF page-aligned) into the ARM64-v8a FFmpegKit Next AAR with cached 1-frame 64×64 runtime Vulkan probing (`probeLibplaceboVulkanRuntime`) and automatic session-wide CPU `zscale` fallback on runtime Vulkan errors across both main and Turbo prep encode paths.
  - Enabled Vulkan GPU `libplacebo` (`tonemapping=bt.2390:peak_detect=true:contrast_recovery=0.3:gamut_mode=perceptual`) with targeted HDR10 static side-data deletion (`MASTERING_DISPLAY_METADATA`, `CONTENT_LIGHT_LEVEL` — keeping portrait `DISPLAYMATRIX` intact) for explicit PQ/HLG HDR → 8-bit SDR encodes, falling back to CPU `zscale + hable` when Vulkan is unavailable.
  - Added perceptual wide-gamut SDR → 8-bit BT.709 gamut compression (`setparams + libplacebo gamut_mode=perceptual` with CPU `zscale` fallback) strictly for non-HDR 4K 10/12-bit partial-BT.709 (AOSP wide-gamut default) and explicit `bt2020`/`smpte432`/`smpte431`/`bt2020nc`/`bt2020c` SDR sources, leaving 10-bit HEVC preservation and normal 8-bit SDR encodes completely untouched.
  - Added live `[HDR→SDR]` and `[Gamut→BT.709]` engine status logs and preserved Vulkan device/transfer flags (`-hwaccel vulkan`, `-init_hw_device vulkan...`, `-filter_hw_device`, `hwupload`/`hwdownload`) in `CustomFfmpegParser` when custom commands explicitly use `libplacebo`.
- **Editorial Pencil Studio Accents (`EditorialPencilIcons`, `ModeGridSection`, `MainActivity`):**
  - Replaced the vertical brown bar beside the `Target Size`, `Trim Video`, and `More Tools` section headings with a zero-allocation Jetpack Compose `Canvas` realistic golden-cedar 3-facet wooden pencil (`14°` italic slant matching Editerya's Playfair Display headings and launcher icon, featuring a 3-arch scalloped wood collar, cedar wood grain, crimped brushed-brass ferrule, glossy graphite specular glint, and soft paper shadow).
  - Replaced the `ⓘ` info button to the left of the `Editerya` top bar title with a custom pencil-shaped `ⓘ` icon (`EditorialPencilInfoIcon`) where the rounded eraser cap forms the dot of `i` and the faceted wooden shaft + graphite nib form the stem.

## v2.4.9
- **MediaCodec 10-Bit Double-Encode Fix (`0% -> 100% -> 0% -> 100%`) & Zero-JNI Verification:**
  - Paired explicit `HEVCProfileMain10` / `HEVCProfileMain10HDR10` with the device's highest supported `KEY_LEVEL` (`highestHevc10Level` / `highestHevc10HdrLevel`, with automatic fallback) in both `DirectMediaCodecTranscoder` (`buildTenBitEncoderAttempts`) and `Media3TurboEngine` so Android C2 drivers no longer hit 4K level-mismatch `BAD_VALUE` and silently drop Tier 1 to 8-bit `HEVCProfileMain`.
  - Fixed `queryHardwareVideoEncoderCaps` and Media3's `preferred10BitEncoderSelector` to exclude `.cq`, `.low_latency`, and alias encoders, upgrade `hdrCodecName` across capability tiers, and match Media3 `1.11.1`'s per-transfer `FEATURE_HdrEditing` check (`supportsPqHdrEditing` / `supportsHlgHdrEditing`), routing non-Dolby-Vision PQ/HLG HDR directly to `DirectMediaCodecTranscoder` Tier 1 whenever Media3 or `MediaExtractor` cannot preserve the source transfer curve (e.g. VP9 HDR in MKV/WebM).
  - Added Frame-0 (~15–20 ms, `0%`) 8-bit/HDR downgrade abort guards in both `DirectMediaCodecTranscoder` (`INFO_OUTPUT_FORMAT_CHANGED`), `Media3TurboEngine` (`Transformer.Listener.onFallbackApplied`), and `TenBitGuardedVideoCodec` (`Codec.getOutputFormat()`), added pure-Kotlin zero-JNI `hvcC` + Annex-B HEVC SPS parsing (`parseHevcCsdIsTenBit`) for `<2 ms` 10-bit verification inside `:turbo`, and deferred emitting `100%` progress until `verifyTenBitSatisfied` succeeds.
- **10-Bit SDR/Wide-Gamut/HDR Color Fidelity Overhaul (FFmpeg 9.0.2 + MediaCodec/Media3):**
  - **FFmpeg 9.0.2 (`FfmpegMath`, `MediaModels`):** Added metadata-only `setparams=color_primaries=...:color_trc=...:colorspace=...:range=...` across all 6 video encode paths (fixing FFmpeg `9.0.2` Trac #11238 / #11309 where `enc_open()` wiped encoder `color_primaries`/`color_trc` and omitted the MP4 `colr` box), pinned explicit `swscale` `in_color_matrix`/`out_color_matrix`/`in_range`/`out_range` on `scale` filters, completed partial SDR/HDR color tuples without fabricating tags on untagged media, and preserved Android AOSP's 4K `BT.2020` wide-gamut primaries (`color_primaries=bt2020`, `color_trc=bt709`, `colorspace=bt709`, `color_range=tv`) for 4K 10-bit/12-bit partial-tag BT.709 sources across both 4K and downscaled outputs.
  - **Hardware MediaCodec (`Media3TurboEngine`, `DirectMediaCodecTranscoder`):** Routed 10-bit non-PQ/non-HLG HEVC jobs (without Hardsub) on Android 13+ (`COLOR_Format32bitABGR2101010`) to `DirectMediaCodecTranscoder` FIRST so Media3 Transformer `1.11.1` never downgrades 10-bit SDR / 4K BT.2020-SDR to 8-bit `RGBA_8888`, added `COLOR_Format32bitABGR2101010` → `COLOR_FormatSurface` retry guarding both `configure()` and `createInputSurface()`, unwrapped AOSP extended `KEY_COLOR_STANDARD` codes (e.g. `0x10007`), added `MediaMuxer` `colr` & `KEY_HDR_STATIC_INFO` backfill, and enforced strict `KEY_PROFILE` / FFprobe 10-bit output verification (`outputIs10Bit = null` on completion).
  - **Deep 10-Bit Probing & `:turbo` IPC (`FfmpegEngine`, `RemoteTurboWorkerService`):** Added single-frame `ffprobe -show_frames` (HLG SEI, Mastering Display, MaxCLL, Dolby Vision BL compat, HDR10+ SMPTE2094-40) and `MediaExtractor` color fallbacks when 10-bit/12-bit stream headers report `unknown`, and forwarded `colorRange`, `hdrMasterDisplay`, and `hdrMaxCll` through `TurboIpcCodec`.
- **AI Subtitle Studio (`Hy-MT3`, Auto-ASR/LID & Stage 3 UX):** Fixed Hy-MT3 prompt leakage, enabled `prefill_128` batching, added Stage 3 GPU loading waiting box (exclusively in Stage 3), added direct Hy-MT3 translation of loaded `.srt`/embedded subtitles without re-running ASR, added multi-window Auto-LID with Qwen3-first specialist ASR routing, Subtitle Studio Start guard, ribbon timestamp ruler, and automatic scroll to the model download progress bar.
- **Editorial UI, Session History, Pinned Actions, Codec Badges & Final Icon:** Applied final 108dp adaptive app icon and mipmaps, added scroll-down indicator and clean Balbal attribution in the Open-Source Credits dialog, added per-video subtitle session history (`GeneratedSubtitleSessionCache`), pinned AI subtitle action buttons above Start Encode, and added `Compatibility`/`Quality` (`Uyumluluk`/`Kalite`) codec badges.
- **Live Bitrate / MB Telemetry, Smart Resolution Advisor & `slow 2-pass` Default:** Synchronized live FFmpeg + inline MediaCodec bitrate readouts across all target-size controls, added split Audio-First live MB telemetry (`sampleLiveTurboSizeKb`), cleaned hardware-only performance stamps, preserved strict `<700 kbps` guard alongside the smart BPP resolution advisor, and defaulted 2-pass target-size modes to `slow`.
- **Ultrawide Resolution Badges & Separate H.264 Hardware Limit Dialog:** Added long-edge ultrawide resolution badge detection (`3840x1600` → `4K`, `2560x1080` → `2K`, etc.) and added a separate H.264 hardware limit warning dialog on `ProcessingScreen` offering H.265 Turbo, safe step-down resolution, or proceed-anyway while keeping the classic "In a Hurry" confirmation clean.
- **FFmpeg 96k AAC Multichannel Clarity, Licensing & Build/CI Hardening:** Unified multichannel AAC downmix (`FfmpegMath.resolveSafeAacTargetChannels` → `-ac 2` for `>2ch` at `<=192k`) with `MediaExtractor` audio-channel fallback, updated `Balbal-v2-Manas` (`balbal Community License 1.1`) attribution and Build from Source guide, added user-level Gradle signing/AAR properties, fixed `apksigner` Build-Tools 36 SHA-256 parsing, and skipped Sigstore SLSA attestation on private repos.
- **CI FFmpeg 9.x Binary Verification Fix & Beta Prerelease:** Updated `.github/workflows/build-apk.yml` to parse the embedded `FFmpeg version n?...` banner (`9.0.2`) directly from `libavutil.so` in both the cached AAR and Release APK (eliminating the false `7.1.4` surround speaker layout match), enforced a strict FFmpeg `9.*` CI gate without invalidating the Nix AAR cache, added automatic release tag updates, and configured `main-test` for `v2.4.8-beta` prereleases.

## v2.4.8
- **Clean `com.editerya` Package, Namespace & JNI Migration:** Migrated all Kotlin source/test packages, Android `namespace`, ProGuard keep rule, internal service `ACTION_*` constants, and all 11 native C JNI symbols (`Java_com_editerya_service_NativeCpuAffinity_*`) cleanly from legacy `com.example` to `com.editerya` while keeping `applicationId = "com.editerya"`, DataStore storage, FileProvider authorities, and permanent APK signing 100% upgrade-compatible.
- **Expandable Subtitle Font Picker + Arabic & Asian Script Support:**
  - Preserved the clean 3-card subtitle font row (`Roboto`, `Montserrat`, `PT Serif`) and added a sleek expandable downward-chevron toggle revealing 6 additional curated static bold fonts (`Poppins`, `Barlow Condensed`, `Ubuntu`, `IBM Plex Sans Arabic`, `Kanit`, `IBM Plex Mono`).
  - Added Android system font directory fallback (`/system/fonts`, `/product/fonts`) after bundled fonts in FFmpeg `libass` fontconfig registration so Arabic (RTL), Persian, Chinese, Japanese, Korean, Hindi, Thai, and Hebrew render cleanly across Live Preview, MediaCodec Hardsub, and FFmpeg `libass` Hardsub with zero APK bloat.

## v2.4.7
- **Silent Fast Audio-Only Preview Mode (Trim & Subtitle Studio):**
  - Introduced a 3-tier silent background preview pipeline (`DIRECT_MEDIA3` → `AUDIO_ONLY_FFMPEG` → `FULL_FFMPEG`). When ONLY audio is incompatible (e.g. 4K HEVC MKV with DTS / AC-3 / E-AC-3 / TrueHD), original video stays on fast hardware Media3/ExoPlayer while FFmpeg silently replaces only the audio chunk to AAC (~25–70 ms) via `FilteringMediaSource` + `MergingMediaSource`. Falls back silently to full FFmpeg video+audio preview only when video/container decoding itself is incompatible or fails at runtime.
- **README Screenshots:** Restored direct raw image tab links so clicking any showcase screenshot opens full resolution for effortless zooming.

## v2.4.6
- **MediaCodec Audio Pre-Convert & Multichannel Recovery Fixes:**
  - Pre-selected the active FFmpeg step's configured audio bitrate in the Turbo "Convert Audio" prompt (instead of forcing source bitrate), while keeping the full quick-chip ladder from **64k & 96k** up to source quality (768k).
  - Fixed false "video incompatible" fallbacks into the CRF menu after converting incompatible surround/MKV audio at compact bitrates (`64k`–`192k`) by downmixing multichannel (`> 2ch`) to stereo at `<= 192k`, capping `7.1` (`> 6ch`) to `5.1`, disabling FFmpeg MP4 AAC priming edit-lists (`-use_editlist 0`), enforcing safe 5.1 FDK-AAC minimum bitrate floors, and automatically re-encoding AAC on Tier 2/3 if Tier 1 AAC pass-through fails.
- **4K 10-Bit `:turbo` Stability & Steady 8/8 Core Scheduling:**
  - Verified 10-bit HEVC hardware outputs inside `:turbo` via zero-JNI `MediaExtractor` (avoiding loading 40 MB of FFmpegKit/FFprobeKit JNI while 4K 10-bit EGL/DMA-BUF buffers are active).
  - Switched `:turbo`'s `CpuPerformanceBooster` to the neutral non-ADPF `nice 0` all-thread affinity guard (matching software FFmpeg), eliminating Honor/Snapdragon PowerHAL `8/8` ↔ `restricted` core-mask ping-pong during MediaCodec encodes.
- **Public Repository & Permanent Signing Hardening:** Removed release keystore caching from GitHub Actions (`build-apk.yml`), strictly requiring permanent GitHub Secrets on release builds.

## v2.4.5
- **Hardware Turbo (MediaCodec) Visual Quality Overhaul:** Fixed target-size / 2-pass ABR pixelation in hardware MediaCodec encodes without touching software FFmpeg speed, Trim/Subtitle previews, or existing workflows:
  - Synchronized encoder `KEY_FRAME_RATE` with post-`FrameDropEffect` output FPS (`30 fps`) and stopped overriding FFprobe's true VFR average FPS with `MediaExtractor`'s nominal ceiling, preventing 60/120 → 30 FPS and VFR per-frame bitrate halving.
  - Switched hardware encoder `KEY_PRIORITY` from realtime (`0`) to non-realtime (`1`) across all tiers while keeping finite chip-validated `KEY_OPERATING_RATE`, avoiding low-latency realtime rate-control macroblocking on Qualcomm C2 / Venus drivers.
  - Enabled Media3 `DefaultEncoderFactory` with `AVCProfileHigh` (CABAC + 8×8 DCT) across all 8-bit resolutions (including 1440p and 4K) and explicitly requested `AVCProfileHigh` / `HEVCProfileMain` + SDR color metadata in `CleanHardwareEncoderFactory` and `DirectMediaCodecTranscoder` instead of falling back to H.264 Baseline Profile.
  - Reclaimed 4%–12% real video bitrate by removing stacked over-conservative mux/margin/stress deductions while staying strictly under decimal MB limits, added automatic MediaTek VBR routing (`c2.mtk.*` / Dimensity / Helio), filtered `.cq`/`low_latency`/alias encoders, and added in-place Tier 1 CBR → VBR → CleanHardware fallback.

## v2.4.4
- **Build & Packaging Hygiene:** Removed unused Gradle plugins and template dependencies from the build configuration, renamed the base app theme to `Theme.Editerya`, and standardized release packaging metadata with zero runtime or performance changes.

## v2.4.3
- **Public Repository Launch & Documentation:** Added `CONTRIBUTING.md`, `SECURITY.md`, clickable full-resolution README showcase screenshots (`docs/screenshots/`), and direct Release APK download badge.

## v2.4.2
- **Refined Editorial App Icon:** Centered and widened the hand-drawn filmstrip, slimmed the wooden editorial pencil, thickened the charcoal sketch linework, and lifted the warm Cream & Cello tones across the adaptive icon and all launcher mipmap densities.

## v2.4.1
- **Original Cream & Cello Theme:** Restored the signature single Cream & Cello daylight theme without extra theme selectors.
- **Zero-Permission Private AI Storage & Parallel Downloads:** Removed folder/file SAF linking; all 16 offline subtitle models download simultaneously in parallel into private app storage (`filesDir/ai_models/`) and clean up automatically on uninstall.
- **Unified Auto Subtitles Language Chips:** Both Turkish and English UIs support a customizable persistent 2nd quick language (defaulting to Turkish in TR UI, German in EN UI) and replace the Original output chip directly with a clean `No Translation` / `Çeviri Yok` chip.
- **Documentation & Licensing:** Full GNU GPL-3.0 `LICENSE`, `THIRD_PARTY_LICENSES.md`, `CHANGELOG.md`, and concise `README.md`.

## v2.3.0
- **Permanent Package & Signing:** Migrated `applicationId` to `com.editerya` with permanent upgradeable Release signing.
- **OEM-Aware Startup Guard:** Displays OEM App Launch step exclusively on phones that ship an OEM startup manager, bound to `firstInstallTime` with Auto Backup exclusion.
- **Background AI Model Downloads:** Added `dataSync` foreground download service with WakeLock and HTTP Range resume.
- **Cross-Device Compatibility:** Added optional Mali/PowerVR GPU declarations and API 24–28 storage fallbacks.

## v2.2.0
- **4K HEVC 10-bit & Subtitle Safety:** Fixed 29-subtitle `mov_text` OOM (`-12`) via automatic MKV routing, closed-GOP `libx265`, HDR10 VUI/SEI preservation, and `zscale` Hable 8-bit SDR tone-mapping.
- **Custom FFmpeg Expansion:** Verified and fixed multi-step commands, filtergraphs, and `ffprobe` inspection.
