# Changelog

## v2.4.29
- **Single-Pass High-Speed MediaCodec ABR, 10-Bit → 8-Bit Display-Gamma Color & 4K H.264 Guard (`DirectMediaCodecTranscoder`, `Media3TurboEngine`, `HdrSdrColorScience`, `HybridGpuPipeFeeder`, `FfmpegMath`, `ModeConfigScreen`, `EncoderControls`):**
  - Replaced the slow full-video Pass 1 hardware re-decode scan with a fast **single-pass closed-loop ABR** loop (non-blocking `0 ms` decoder input saturation, `2 ms` output polling, `includeComplexity = false`, `bFrames = 0` for zero Media3 fallback, smooth `2.0 s` / `8%` deadband / `±22%` step-clamped updates, `0.50×` bitrate floor, opening-GOP `< 4.5 s` brake damping, and IDR-excluded `emaGain`).
  - Eliminated silent `samplerExternalOES` double tone-mapping in both `DirectMediaCodecTranscoder` and `HybridGpuPipeFeeder` (strictly requiring raw `GL_EXT_YUV_target` with exact 10-bit P010 limited offsets `64/1023` & `512/1023`, falling back cleanly to 16-bit `rgb48le` `.cube` LUT in FFmpeg or Media3 OpenGL when unsupported) and upgraded `HdrSdrColorScience` (Kotlin `.cube` LUT + GLSL) to display-referred **sRGB / BT.1886 OETF** with `0.75 * Y + 0.25 * maxRGB` luma-preserving tone-mapping.
  - Added an expanded physical `16×16` macroblock Q-overflow detector (`FfmpegMath.shouldWarnHardwareH264LowBpp`: `480p..4K` floor, fixed slice/NAL/MV overhead, target-MB HW VBR margin notch, `(fps/30)^0.70` temporal scaling, and short/medium/long multi-GOP duration pressure) paired with simulated safe step-down resolution selection (`FfmpegMath.resolveHardwareH264SafeStepDown`, returning the highest safe resolution among **2K / 1080p / 720p / 480p** or `null` when even `480p` overflows). Moved the warning out of the classic **"Acelem Var"** (MediaCodec) dialog into a **separate second confirmation dialog** (`ProcessingScreen`) triggered only on **"Hızlandır"** when Q-overflow risk is detected, offering 1-tap **"H.265 ile Hızlandır"**, safe resolution step-down (**"2K / 1080p / 720p / 480p çözünürlük ile Hızlandır"**), **"Yine de Hızlandır"**, and **"Geri Dön"** while preserving all other settings, and updated `FfmpegMath.formatEffectiveResolutionBadge` to label ultrawide/CinemaScope videos by long-edge tiers (`3840×1600` → `4K`, `2560×1080` → `2K`, `1920×800` → `1080p`, `1280×534` → `720p`) without mislabeling 20:9 portrait phones.
- **Specialist-Priority Qwen3-First `AUTO` ASR Routing (`AiSubtitlePlanner`, `RemoteAiSubtitleService`):**
  - Reordered `AUTO_ALL` probing to run **Qwen3-ASR 0.6B first** across 5 timeline-stratified clips (`resolveSpecialistAutoRouteFromQwenProbe`), ensuring that if **any** probed clip contains Asian/MENA specialist speech (`ja/ko/zh/yue/ar/fa/hi/id/ms/vi/th`) or Turkish (`tr` tag or Turkish words/diacritics), routing immediately picks **`Qwen3-ASR`** or **`Balbal-v2-Manas`** even when the video also includes English words or intros (leaving per-utterance auto language active on bilingual clips so both English and Japanese/Asian utterances transcribe accurately). Parakeet Ultra is selected only when zero Asian/MENA or Turkish speech is detected.
- **Subtitle Studio Start Guard & Auto-Scroll to Model Download Bar (`ModeConfigScreen`, `AiSubtitleStudioCard`):**
  - Disabled and visually dimmed `"İşlemi Başlat"` (`start_encoding_button`) in `EMBED_SUBTITLES` whenever `subtitleCues` is empty, automatically enabling it as soon as subtitles are loaded or the first manual cue box is added.
  - Added smooth automatic scrolling (`LazyListState` + `BringIntoViewRequester`) straight to the model download progress bar when tapping `"Modelleri İndir"`.

## v2.4.28
- **Hardware 2-Pass ABR H.264 Rate Control & Zero-Overshoot Budget Lock (`DirectMediaCodecTranscoder`, `Media3TurboEngine`):**
  - Added an ultra-fast GPU-downscaled (`<= 640px` 16-aligned, zero disk I/O) hardware Pass 1 complexity & scene-cut profiler (`runHardwarePass1ComplexityScan`) paired with `HardwareTwoPassRateController` (`qcomp = 0.60` per-second allocation, real-time 0.5 s `PARAMETER_KEY_VIDEO_BITRATE` closed-loop feedback, live hardware `emaGain` calibration, and scene-cut `PARAMETER_KEY_REQUEST_SYNC_FRAME` triggers) routed as Tier 1 for non-Hardsub 8-bit H.264 Target-Size encodes with Tier 2 Media3 fallback.
  - Relaxed tight-tier H.264 upper QP ceilings (`qpPMax = 47..51`) while keeping calm opening `qpMin`/`initialQp` so closed-loop rate control eliminates both second-half quality collapse and target-MB overshoots; tightened Tier 2 fallback VBR margin to `0.840`.
- **Consistent 10-Bit → 8-Bit Color Fidelity Across All Resolutions & FFmpeg HDR Detection (`DirectMediaCodecTranscoder`, `HybridGpuPipeFeeder`, `Media3TurboEngine`, `FfmpegEngine`, `EncodingForegroundService`, `HdrSdrColorScience`):**
  - Fixed invalid `#extension GL_OES_EGL_image_external : require` inside `#version 300 es` YUV shaders (switched to valid ESSL 3.00 `GL_EXT_YUV_target` + `essl3` alt + OES fallback), unified the Studio ES 3.0 shader for all 10-bit→8-bit inputs with runtime `INFO_OUTPUT_FORMAT_CHANGED` transfer/standard/range upgrades, and unconditionally stamped BT.709 SDR Limited tags on both encoder input and `MediaMuxer` output across all resolutions (including `< 720p` downscales).
  - Hardened `FfmpegEngine.probeMedia` with API 30+ `MediaMetadataRetriever` color probing and a fast single-frame FFprobe bitstream VUI/SEI fallback (`probeVideoColorFromFirstFrame`) for untagged 10/12-bit MKVs, plus a one-shot `[Renk]` / `[Color]` terminal line reporting the active color tier.
- **Multi-Window Stratified AI Auto-Language Detection & Delete Confirmation (`AiSubtitlePlanner`, `RemoteAiSubtitleService`, `AiSubtitleStudioCard`):**
  - Upgraded `AUTO_ALL` speech probing from the first 3 VAD clips to up to 5 timeline-stratified clips with strict per-clip English consensus (`hasStrongEnglishAutoProbeConsensus`) and Qwen3-ASR majority voting (`resolveQwen3AutoProbeWinner`), preventing brief English intros (e.g. 5-second greetings on Japanese VTuber clips) from hijacking detection away from Qwen3-ASR without altering Hy-MT3-1.8B or Stage 2/3 optimization.
  - Added a warning confirmation `AlertDialog` before deleting downloaded offline AI subtitle models.
- **2-Pass ABR Default `slow` Preset & Smarter Resolution/FPS Advisor (`MainViewModel`, `ModeConfigScreen`, `FfmpegMath`, `EncoderControls`):**
  - Set `PresetOption.SLOW` as both the default and starred recommendation (`★`) for all 2-Pass ABR Target-Size modes while keeping CRF modes on `PresetOption.FAST`.
  - Upgraded `FfmpegMath.recommendTargetSizeFpsAndResolution` to proactively pre-select `1080p` on `> 1080p` sources (4K/1440p) at tight BPP (`< 0.036`) and `720p`/`480p` below `0.022`/`0.015` BPP, while preserving high frame rates (`> 30 FPS`) via resolution scaling first and dropping to `30 FPS` only under extreme bitrate starvation (`< 500 kbps` or `< 0.014` BPP).

## v2.4.27
- **Fine-Grained 7-Tier BPP Hardware H.264 QP Ladder & Strict `< 10 MB` VBR Calibration (`Media3TurboEngine`):**
  - Expanded `computeH264QualityPlan` from 3 coarse buckets to a smooth **7-tier BPP-calibrated QP ladder** (`≥ 0.080`, `0.045–0.080`, `0.028–0.045`, `0.018–0.028`, `0.012–0.018`, `0.0085–0.012`, `< 0.0085`):
    - Abundant/high-BPP videos (short clips, 720p/1080p) unlock low `qpMin` (`16..24`) for crisp detail while capping spikes at `36..42`.
    - Tight 4K/1080p target-size clips (`0.0085–0.012 bpp`, e.g. 24s 4K → 10 MB) raise `qpPMin` to `35` (`qpIMin = 33`, `initialQp = 36/38`) so easy scenes stop overspending bits at `QP 32–34` and redirect budget so high-motion peaks stay capped at **`QP 44`** (eliminating remaining `QP 47` bursts).
    - Extreme long-video starvation (`< 0.0085 bpp`, e.g. multi-minute 4K/1080p into 10–20 MB) leaves `qpPMax/BMax = 51` uncapped so long clips never overshoot their MB limit while still blocking opening reservoir blowouts and `QP=51` IDR collapse (`qpIMax = 45`).
  - Restored non-MediaTek H.264 VBR `baseMargin` to `0.855` (`0.75×` stress drop) to eliminate the `+284 KB` 10 MB overshoot observed in `v2.4.26` while preserving H.265 completely unchanged.

## v2.4.26
- **Fixed MediaCodec Hardware H.264 Post-5s Macroblock / `QP=51` Collapse (`Media3TurboEngine`, `DirectMediaCodecTranscoder`):**
  - Enabled **H.264 B-frames** (`KEY_MAX_B_FRAMES = 2` → fallback `1` → `0` on API 29+ with `AVCProfileHigh`) in both `DirectMediaCodecTranscoder` (with B-frame-safe non-monotonic `MediaMuxer` PTS pass-through so `ctts` timestamps stay exact) and `CleanHardwareEncoderFactory` (promoted to primary for 8-bit SDR H.264 Target-Size with `DefaultEncoderFactory` fallback), upgrading hardware H.264 from 0-B-frame `I-P-P-P` (`maxRef=1`) to bidirectional `I-B-B-P` prediction.
  - Added maximum offline hardware **`KEY_COMPLEXITY`** (`complexityRange.upper`), **5-second H.264 Target-Size GOP**, and **API 31+ BPP-aware QP bounds** (`KEY_VIDEO_QP_I/P/B_MIN/MAX`, plus runtime-checked Qualcomm `vendor.qti-ext-enc-qp-range.*` and `vendor.qti-ext-enc-initial-qp.*`) to stop initial `t=0..2s` bit-reservoir blowouts (`initQp=20`), prevent periodic IDR keyframes from collapsing into `21 KB / QP=50–51` mosaics, and keep P-frames below the destructive `QP=51` cliff.
  - Tuned non-MediaTek H.264 VBR margin (`0.885` base, `0.55×` stress drop) to reclaim ~150–200 kbps of needlessly discarded budget while preserving strict `< 10 MB` / `< 20 MB` single-pass target-size compliance and leaving H.265 completely unchanged.

## v2.4.25
- **Complete 10-Bit HDR10/HLG Passthrough & 3-Tier 8-Bit FFmpeg Color Pipeline (`FfmpegMath`, `HdrSdrColorScience`, `HdrKeyframePeakAnalyzer`, `HybridGpuPipeFeeder`, `RemoteFfmpegWorkerService`, `EncodingForegroundService`):**
  - **10-Bit HEVC Output Preservation (`yuv420p10le`):** Restored full source VUI colorimetry (`-color_primaries`, `-color_trc`, `-colorspace`, `-color_range`) plus `libx265` HDR10 SEI (`hdr10=1:hdr10-opt=1`, `master-display`, `max-cll`) and HLG (`atc-sei=18`) alongside closed-GOP `open-gop=0:repeat-headers=1` with zero tone-mapping overhead.
  - **Katman 0 (Non-HDR 10-Bit → 8-Bit SDR):** Locked matrix and range (`in_color_matrix=bt709:out_color_matrix=bt709:in_range=<tv|pc>:out_range=tv,format=yuv420p`) for 10-bit BT.709 SDR (**Katman 0A**), and added post-downscale SIMD YUV `colorspace=all=bt709:iall=bt2020:irange=<tv|pc>:range=tv:fast=1,format=yuv420p` with automatic `33³` Wide-Gamut `.cube` LUT fallback for 10-bit BT.2020 SDR (**Katman 0B**). Always stamps BT.709 SDR Limited VUI (`-color_primaries`/`-color_trc`/`-colorspace`/`-color_range` + x264/x265 VUI) and never tags 8-bit outputs with HDR metadata.
  - **Katman 1 (True HDR PQ/HLG → 8-Bit Hybrid GPU Shader → Raw NV12 Pipe → FFmpeg):** Added lightweight decoder-only + headless OpenGL ES 3.0 component (`HybridGpuPipeFeeder`) inside `:encoder` sharing the exact `HdrSdrColorScience` ITU-R BT.2390-9 GLSL shader (`ditherStrength = 0.0f` on Target-Size and `< 8 Mbps`), GPU BT.709 Limited NV12 packing in a `(W/4)×(H*3/2)` `RGBA8` FBO, double-buffered `GL_PIXEL_PACK_BUFFER` readback, deterministic `CfrPipePacer` (VFR→CFR across 1-Pass CRF and 2-Pass ABR), and zero-compression kernel pipes (`ParcelFileDescriptor.createPipe()` → `-f rawvideo -pix_fmt nv12 -i pipe:<fd>`) with automatic silent fallback to Katman 2 on any decoder/EGL/pipe error.
  - **Katman 2 (True HDR PQ/HLG → 8-Bit CPU Fallback):** Added fast (~100–250ms) 8–12 keyframe 10-bit PQ 99.5th-percentile peak luminance pre-scanner (`HdrKeyframePeakAnalyzer`) when `MaxCLL` is missing/invalid or contradicts `Mastering Display` by >2.5×, upgraded default `.cube` LUT to L2/L3-cache-friendly `33×33×33` (`STUDIO_LUT_GRID_SIZE = 33`, 8× smaller than `65³`) applied strictly after downscaling, and ensured Hardsub `ass=...` always runs after `lut3d` and `format=yuv420p`.

## v2.4.24
- **Fixed MediaCodec Hardware H.264 Quality Collapse After 4–5 Seconds (`Media3TurboEngine`):**
  - Switched hardware **H.264** target-size encoding to single-pass **`BITRATE_MODE_VBR`** (`resolveShouldUseCbr`) whenever VBR is supported, preventing Qualcomm `c2.qti.avc.encoder`'s strict CBR leaky-bucket catch-up from starving IDR keyframes to `QP=51` (~20 KB for 4K IDRs) and locking P-frames into a permanent `QP=51` macroblock spiral after the first 4–5 seconds, while activating Android 12+ VBR quality floors and preserving strict single-pass anti-overshoot headroom (`0.855` base margin).
  - Applied a **4-second GOP** (`resolveTargetGopSeconds`) on H.264 target-size encodes so periodic forced IDRs stop consuming 25–30% of tight 4K/1080p budgets (~350–400 kbps reclaimed for sharper IDRs and cleaner P-frames) and requested resolution/FPS-safe `AVCProfileHigh` (CABAC + 8×8 DCT) via `resolveSafeSdrProfileLevel` in Media3's 8-bit H.264 VBR factory (`setEnableFallback(true)`).
  - Preserved non-MediaTek **H.265** CBR-first, 2-second GOP, and 10-bit HEVC Main10 output behavior completely unchanged.

## v2.4.23
- **1:1 `108dp`-Framed Adaptive Launcher Icon (`drawable-nodpi/ic_launcher_editorial_pencil.png`):**
  - Framed the exact `#06` (`512×512`) editorial pencil artwork inside a `768×768` adaptive foreground canvas (`128px` seamless terracotta gradient + continuous 3D yellow barrel bleed on all four sides, exact `72/108` ratio) so Android's `72dp` launcher mask renders the installed icon identically to the preview without `1.5×` zoom cropping.
- **APK-Only GitHub Releases (`.github/workflows/build-apk.yml`):**
  - Removed `Editerya.apk.sha256` generation and release upload so GitHub Releases publish strictly `Editerya.apk` alongside Sigstore SLSA build provenance attestation.
- **Taller H.264 / H.265 Codec Cards with Editorial Top Labels (`EncoderControls`, `AppLocalization`):**
  - Increased H.264 and H.265 codec tile height (`minHeight = 88.dp`) and added `PlayfairDisplay` editorial top labels: `"Uyumluluk"` (`"Compatibility"`) on H.264 and `"Kalite"` (`"Quality"`) on H.265.
- **Refined Stage 3 GPU Loading Copy (`AppLocalization`):**
  - Updated the Stage 3 `%1`/`%2` waiting card copy (`aiSubFeedWaitingPlaceholder`) in Turkish and English with clearer punctuation explaining GPU memory loading and upcoming scrollable translation cards.
- **Pinned Auto-Subtitle CTAs & Session-Persisted Subtitle History (`ModeConfigScreen`, `AiSubtitleStudioCard`, `SubtitleStudioSection`, `MainViewModel`, `MainActivity`):**
  - Pinned `"Otomatik Altyazı Oluştur"` (or `"Modelleri İndir"` when missing) directly above `"İşlemi Başlat"` whenever the Auto-Subtitle accordion is open (hiding automatically when collapsed).
  - When a subtitle is already loaded (auto-generated, uploaded, or embedded), `"Yüklü Altyazıyı Çevir"` appears as a separate button directly above `"Otomatik Altyazı Oluştur"` instead of morphing the main button, keeping classic audio ASR+translation and direct Hy-MT3 loaded-subtitle translation distinct without altering Hy-MT3 engine internals.
  - Listed every auto-generated/translated subtitle as a selectable card directly below `"Dosya Seç"` inside `"Altyazı Kaynağı"` backed by process-scoped `GeneratedSubtitleSessionCache`: repeated runs append cleanly without overwriting prior outputs and survive Back navigation until the selected video URI changes or the app process is terminated.

## v2.4.22
- **High-Contrast 15px Pitch-Black Play-Triangle & 3D Copper-Cinnamon Barrel App Icon (Adaptive + Legacy Densities):**
  - Applied the approved `15px` pure `#000000` original-S-contour play-triangle launcher icon with warm copper-cinnamon 3D beveled barrel borders (`drawable-nodpi/ic_launcher_editorial_pencil.png` + all 10 `mipmap-mdpi` through `mipmap-xxxhdpi` square and circular assets), preserving flush outer barrel alignment and untouched terracotta background, wood-grain, and glossy graphite highlight artwork for crisp small-icon legibility.

## v2.4.21
- **Cleaner 10-Bit & HDR Target-Size Hardware Output Without Spatial Dither Shimmer (`DirectMediaCodecTranscoder`, `Media3TurboEngine`):**
  - Disabled 1-LSB spatial IGN dithering (`DirectTranscodeMath.resolveIgnDitherStrength` → `0.0f`) on all Target-Size encodes and on any encode below `8 Mbps` so 1-pass hardware encoders never spend bitrate coding random high-frequency dither noise as shimmering macroblocks, while retaining anti-banding dithering strictly on high-bitrate (`≥ 8 Mbps`) CRF encodes.
  - Preserved the full 10-bit color pipeline (`shouldPreferDirectColorPipeline` covering HDR, wide-gamut BT.2020, and all 10-bit SDR inputs), 2-second GOP, strict anti-overshoot target-size margins, `< 700k` recommendation threshold, and Studio ITU-R BT.2390-9 HDR→SDR shader intact.

## v2.4.20
- **Clean 12px Original-Contour App Icon (Adaptive + Legacy Densities):**
  - Applied the approved `12px` original-contour play-triangle launcher icon (`drawable-nodpi/ic_launcher_editorial_pencil.png` + all 10 `mipmap-mdpi` through `mipmap-xxxhdpi` square and circular assets) preserving the exact original peeling curve, flush outer barrel corners, and untouched background/wood-grain artwork.
- **Strict `< 700 kbps` Rule for Resolution & FPS Recommendations (`FfmpegMath`, `ModeConfigScreen`, `EncoderControls`):**
  - Restricted both automatic FPS/resolution downscaling (`recommendTargetSizeFpsAndResolution`) and UI recommendation banners (`shouldRecommend30Fps720p`, `FpsAndResolutionSection`) strictly to `< 700 kbps` (`LOW_BITRATE_RECOMMEND_THRESHOLD_KBPS`). Whenever calculated video bitrate is `≥ 700 kbps`, untouched resolution and FPS remain `ORIGINAL` with zero downgrade warnings.
- **Eliminated MediaCodec 10 MB Overshoot (`Media3TurboEngine`):**
  - Tightened single-pass hardware target-size budget planning (`muxOverheadBytes = 2.2% + 80 KB`, CBR `baseMargin = 0.900`, VBR `baseMargin = 0.855`, `≤10 MB` notch `0.025` → `0.875` effective CBR margin, `≤25 MB` notch `0.015`, VBR fallback trim `0.92`/`0.90`) so 10 MB (and 20/25/100 MB) hardware encodes stay strictly under decimal `targetMb * 1,000,000` bytes in a single pass even under Qualcomm C2 +10–12% CBR rate-control drift.
- **Removed Later-Added FFmpeg 10-Bit/HDR Color Logic (`FfmpegMath`, `EncodingForegroundService`, `FfmpegEngine`):**
  - Stripped all later-added FFmpeg 10-bit/HDR color filters and metadata injections (`eq=contrast/brightness/saturation/gamma`, `format=yuv420p` tonemap chain, forced `-color_primaries`/`-color_trc`/`-colorspace`/`-color_range`, and x265 `hdr10=1`/`master-display`/`max-cll`/`atc-sei`) so FFmpeg runs cleanly with standard `-pix_fmt yuv420p` / `-pix_fmt yuv420p10le` while leaving MediaCodec's `HdrSdrColorScience` intact.

## v2.4.19
- **Permanent Fix for MediaCodec Double-Encode, 3% Reset & Corrupted Horizontal-Line Output (`Media3TurboEngine`, `DirectMediaCodecTranscoder`):**
  - **Eliminated 3% → 0% Tier 1 Crash & Fallback:** Migrated Media3 1.11.1 `Composition` construction to explicit track-typed `EditedMediaItemSequence.withVideoFrom` / `withAudioAndVideoFrom` (matching `setRemoveAudio(true)` on Audio-First jobs), restored `Composition.HDR_MODE_KEEP_HDR` on standard 8-bit SDR inputs, cleared non-HDR `ColorInfo` in `TurboEncoderFactory.prepareVideoFormat`, restored a 2-second GOP (`iFrameInterval = 2s`), and stopped forcing oversized device maximum levels (such as `AVCLevel62`) into `DefaultEncoderFactory` / `CleanHardwareEncoderFactory` / `DirectMediaCodecTranscoder` (adding `resolveSafeSdrProfileLevel` capped to resolution/FPS spec levels).
  - **Eliminated 100% → 0% Full Second Encode Pass:** Removed the `enforceTargetSizeLimit` overshoot re-encode loop and restored proven single-pass **hardware CBR** (`BITRATE_MODE_CBR`, `0.960` usable budget margin) on non-MediaTek chips with clean in-place **hardware VBR** (`0.910` margin) fallback on MediaTek / non-CBR encoders, keeping zero `KEY_OPERATING_RATE` VPU throttling for high perceptual quality in strictly ONE pass.
  - **Eliminated Horizontal-Line & Pixel Corruption in `DirectMediaCodecTranscoder`:** Removed the broken `uDownscaleStep` 4-tap manual OES/YUV coordinate offset sampling from all 5 OpenGL ES fragment shaders (which sampled outside the `uSTMatrix` crop rect into raw DMA-BUF stride padding), fixed decoder `SurfaceTexture.setDefaultBufferSize` to use native coded dimensions (`sourceCodedWidth × sourceCodedHeight`) instead of downscaled encoder dimensions, and aligned encoded dimensions to hardware `widthAlignment`/`heightAlignment` (`DirectTranscodeMath.alignDimension`).
- **Accurate Low-BPP Resolution/FPS Warning & Clean Inline MediaCodec Bitrate Caption (`AppLocalization`, `EncoderControls`, `ModeConfigScreen`):**
  - Fixed false `"Video bit hızı 700k altına düşüyor"` / `"below 700k"` warnings when effective bitrate is `≥ 700k` on high-resolution/high-FPS sources (e.g., 4K at `2895k`) by showing targeted resolution/FPS advice (`recommendLowerResFpsText`).
  - Removed the separate MediaCodec/budget-quality/resolution row from `TwoPassTargetSummaryCard` and placed a compact `SpaceGroteskFontFamily` `10sp` `MediaCodec ${turboVkbps}k` caption cleanly above the dynamic video bitrate readout.

## v2.4.18
- **14px S-Curved Play-Triangle App Icon Refinement (Adaptive + Legacy Densities):**
  - Thickened the play-triangle outline along the sharpened pencil seam to `14px` while preserving the original subtle S-curved peeling contour and keeping all background, wood-grain, pencil-barrel, and graphite-highlight pixels bit-identical (`drawable-nodpi/ic_launcher_editorial_pencil.png` + all 10 `mipmap-mdpi` through `mipmap-xxxhdpi` square and round launcher assets).
- **Open-Source Credits Dialog Scroll Indicator & Clean Balbal Label (`MainActivity`, `AppLocalization`):**
  - Added a subtle bottom fade and tappable downward arrow indicator in `OpenSourceCreditsDialog` whenever more credit cards remain below the viewport, smoothly scrolling down on tap and hiding automatically at the bottom.
  - Cleaned up the `Balbal-v2-Manas` section header in both Turkish and English by removing the `(İsteğe Bağlı Model)` / `(Optional Model)` parenthetical.

## v2.4.17
- **New Terracotta Editorial Pencil App Icon (Adaptive + Legacy Densities):**
  - Replaced the launcher icon with the new high-contrast warm terracotta-orange editorial pencil artwork without modifying any original textures or inner background, framed cleanly for Android's `108dp` Adaptive Icon standard (`drawable-nodpi/ic_launcher_editorial_pencil.png` + matching terracotta `ic_launcher_background.xml`) and regenerated all 10 `mipmap-mdpi` through `mipmap-xxxhdpi` square and circular assets for crisp legibility even at small launcher icon sizes.
- **Technical Documentation Sync:**
  - Updated `CHANGELOG.md`, `docs/turbo-mediacodec.md`, `docs/ffmpeg-engine.md`, `docs/ai-subtitle-pipeline.md`, `docs/ui-and-build.md`, and `docs/architecture.md` with all MediaCodec anti-pixelation, Audio-First lossless AAC extraction, fast pure-YUV FFmpeg `eq`, direct loaded-subtitle Hy-MT3 translation, and release-automation findings.

## v2.4.16
- **Zero MediaCodec Double-Encode via Lossless Audio-First AAC Extract (`DirectMediaCodecTranscoder` & `Media3TurboEngine`):**
  - Added lossless `extractAudioCopyToM4a` (~15–60 ms, zero re-encoding) so Media3 Transformer runs strictly **video-only** (`setRemoveAudio(true)`) on both audio-reencode and audio pass-through paths (including `"Convert Audio Only"` HEVC recovery), permanently eliminating fallback-triggered double video encodes and tightening the 1-pass HW VBR safety margin to `0.892`.
- **Continuous Live MB Telemetry (`EncodingForegroundService`):**
  - Added `sampleLiveTurboSizeKb` summing active Audio-First split files (`video_only_*.mp4` + `audio_first_*.m4a`) before the final mux so live output MB never disappears during Turbo encoding.
- **Live Target-Size Bitrate Header (`ModeConfigScreen`):**
  - Updated `TwoPassTargetSummaryCard` to reflect live video bitrate, audio bitrate, resolution, FPS, and sharpness recalculations immediately as settings change before starting an encode.
- **Clean Hardware-Only Accelerator Badges (`CpuTopology`):**
  - Removed plain AI model names (`Silero VAD`, `Silero + Smart-Turn v3`, translation-phase `ONNX INT8`) from `ActivePerformanceStamps` so processing pills show strictly hardware/runtime accelerators.
- **Direct Hy-MT3 Loaded-Subtitle Translation & Studio UX (`RemoteAiSubtitleService`, `AiSubtitleStudioCard`, `SubtitleStudioSection`):**
  - Enabled direct Stage-3 Hy-MT3 translation of already-loaded external/embedded subtitles using the exact existing `prefill_128` batching, overlap context, and zero-leak validator without altering MT3 optimization settings; dimmed the Input Language row with a loaded-subtitle banner when translating a loaded subtitle, moved `"Otomatik Eklendi"` / `"Auto-Added"` next to the `"Subtitle Source"` header, and placed `"Save Subtitle"` beside `"Select File"`.

## v2.4.15
- **Icon & Documentation Refinements:**
  - Refined the launcher play-triangle outline 1 notch thinner across adaptive and legacy mipmaps, added `(Taner Sener)` attribution for `ffmpeg-kit-next` in `README.md` and `THIRD_PARTY_LICENSES.md`, and switched `README.md` to permanent `releases/latest/download/Editerya.apk` + dynamic Shields.io release badge.

## v2.4.14
- **MediaCodec Anti-Pixelation Overhaul (`DirectMediaCodecTranscoder`, `Media3TurboEngine`, `FfmpegMath`):**
  - Removed `KEY_OPERATING_RATE` VPU throttling (which forced low-quality macroblocking presets on Qualcomm C2 / Venus), enforced explicit `BITRATE_MODE_VBR` with graceful `VBR -> default` fallback, added GPU OES box-filter downscaling (`uDownscaleStep`) and bitrate-adaptive IGN dithering (`uDitherStrength`), and sharpened BPP crispness floors (`0.023` for 1080p, `0.014` for 720p, `0.026` for `>35 fps`).

## v2.4.13
- **10-Tier Anti-Overshoot, Live Bitrate Sync & Fast Pure-YUV FFmpeg `eq` (`FfmpegMath`, `HdrSdrColorScience`, `Media3TurboEngine`):**
  - Expanded target-size rate planning to 10 anti-overshoot tiers with automatic bitrate/resolution/FPS recalculation on setting changes across both FFmpeg and MediaCodec.
  - Replaced slow software FFmpeg `zscale`/`lut3d`/`tonemap` 10-bit → 8-bit RGB pipelines with ultra-fast pure-YUV `eq` 1D LUT presets (`HdrSdrColorScience.buildFastFfmpegHdrEqFilter`) while keeping MediaCodec's Studio ITU-R BT.2390-9 OpenGL ES 3.0 shader intact.

## v2.4.12
- **New Editorial Amber Pencil App Icon (Full-Bleed Adaptive + Legacy Densities):**
  - Updated the launcher icon to the new warm golden-amber pencil artwork with untouched visual design, cleanly framed for Android's `108dp` Adaptive Icon standard (`drawable-nodpi/ic_launcher_editorial_pencil.png` at `512×512`, `0dp` foreground inset, matching `#FEC035 → #F28F17 → #E65D00` gradient background) and regenerated all 10 `mipmap-mdpi` through `mipmap-xxxhdpi` square and circular assets for crisp, vivid rendering on both square/squircle and circular launchers.
- **Refined Stage 3 Waiting Box Copy (`%1` & `%2`):**
  - Shortened and simplified the Stage 3 translation waiting placeholder (`aiSubFeedWaitingPlaceholder`, TR & EN) to explicitly mention `%1` and `%2` separately while keeping GPU loading context clear.

## v2.4.11
- **Hy-MT3-1.8B Zero-Leak Translation & Context/Performance Optimization:**
  - Permanently eliminated translated prompt/instruction leaks (such as `[Arka Plan Bilgileri] [Lütfen metni aşağıdaki arka plan bilgilerini dikkate alarak Türkçe'ye çevirin]`) from Stage 3 subtitle outputs and live previews by removing runtime `[Background Information]` single-line prompts and untrained `Style`/`Personalization` hybrid headers, and hardening `parseGemmaTranslationResponse`, `parseHyMt3BatchResponse`, and `isSuspectedPromptOrContextLeak` with 4-layer multilingual + language-agnostic bracket, numbered-task, custom-prompt echo, CJK-weighted expansion, and repetition-loop filtering plus a strict zero-leak fallback guarantee.
  - Added script-aware Hunyuan 120k BPE token estimation (`estimateHyMt3Tokens`, `HY_MT3_PREFILL_128_SAFE_TOKENS = 122`) so multi-cue batches stay strictly inside LiteRT-LM's fast `prefill_128` bucket across Latin, Turkish/EU, Arabic/Cyrillic, and CJK/Japanese/Korean scripts instead of silently spilling into `prefill_1024`.
  - Added selective 1-cue Delimiters overlap context anchoring (`planHyMt3ExecutionBatches` / `HyMt3PlannedBatch`) for solo trailing cues and mid-sentence batch boundaries (preserving cross-batch pronoun & clause continuity inside Tencent's official `|||` Delimiters template without `[Background Information]` headers or wasted decode tokens on clean sentence boundaries), safe stray edge-delimiter recovery, targeted `RepetitionPenaltyConfig(1.05f, windowSize = 64)` retry recovery on greedy repetition loops, and right-sized `EngineConfig.maxNumTokens = 1280`.
- **Stage-3-Only 1% Translation Waiting Card:**
  - Gated `AiLiveFeedEmptyCard` (`"%1 görünüyorsa sorun etmeyin..."`) in `AiSubtitleProcessingScreen` strictly to Stage 3 (`AiSubtitleStage.TRANSLATING`) when `previewGroups` is empty so it never appears during Stage 1 (VAD/audio extraction) or Stage 2 (ASR transcription).

## v2.4.10
- **Third-Party License Compliance & In-App Attribution (`Balbal-v2-Manas`):**
  - Corrected `Balbal-v2-Manas` (`erayyapagci/balbal-v2-manas`) licensing across `README.md` and `THIRD_PARTY_LICENSES.md` from `Apache 2.0 / MIT` to **balbal Community License 1.1** for optional user-downloaded model weights (code at `github.com/erayyap/balbal`: Apache 2.0), preserving the required visible attribution (`Speech recognition by balbal-v2-manas (Eray Yapağcı)` · `Powered by balbal`) and base-model notice (`NVIDIA stt_en_fastconformer_ctc_large`, CC BY 4.0).
  - Clarified that no AI model weights are bundled inside the GPL-3.0 APK (models are downloaded optionally on-demand into private app storage) and added dedicated **Offline AI Speech & Translation** and **Balbal-v2-Manas** attribution cards to the in-app Open-Source Credits dialog (`MainActivity.kt` / `AppLocalization.kt`).
- **README Clarity & Build from Source Guide:**
  - Clarified the translation language count across `README.md`: **37 spoken ASR inputs** and **45 curated target languages in-app**, powered by the **102-language Tencent Hy-MT3-1.8B** model.
  - Added a complete **Build from Source & Release Verification** guide to `README.md` (and updated `CONTRIBUTING.md`) detailing prerequisites (JDK 21, Android SDK 36, Gradle 9.3.1), downloading Sherpa-ONNX v2.0.3 AAR, local Debug/unit-test builds, and compiling the custom `FFmpeg 9.0.x` ARM64-O3 SIMD AAR via Nix (`scripts/build_optimized_ffmpegkit_arm64.sh`).
- **Transparent CI Release Verification (SHA-256 + Sigstore SLSA Provenance):**
  - Updated `.github/workflows/build-apk.yml` to verify v2/v3 APK signatures via `apksigner verify --print-certs`, publish `Editerya.apk.sha256` alongside every Release APK, embed APK SHA-256, signing certificate SHA-256, source commit, and Actions run URL in the Release notes, and generate cryptographic Sigstore SLSA build provenance attestations via `actions/attest-build-provenance@v4` (`gh attestation verify`). Documented verification steps in `README.md`, `SECURITY.md`, and `docs/ui-and-build.md`.

## v2.4.9
- **MediaCodec Hardware Turbo `ERROR_CODE_FAILED_RUNTIME_CHECK` Fix & Audio-First Architecture:**
  - Permanently fixed Media3 1.11.1's `AudioSampleExporter.queueEndOfStreamToEncoder()` `NullPointerException` (`ERROR_CODE_FAILED_RUNTIME_CHECK — Unexpected runtime error`) that crashed Discord / target-size and audio-reencode jobs at 99–100% even on standard H.264 + AAC videos.
  - Introduced an **Audio-First** phase in `Media3TurboEngine` + `DirectMediaCodecTranscoder`: audio re-encoding runs **first at 0%** (~0.3–1.2 s) and pass-through AAC is verified upfront (~15 ms), so incompatible audio fails immediately at 0% instead of after encoding the entire video; Media3 Transformer runs strictly video-only (`setRemoveAudio(true)`) and merges audio losslessly (~50–150 ms) via `muxVideoAndAudioFiles`, never entering `AudioSampleExporter`.
  - Marked `ERROR_CODE_FAILED_RUNTIME_CHECK` recoverable across tiers, surfaced underlying exception causes in error reports (`formatExportExceptionDetail`), and normalized timestamps (`aresample=async=1:first_pts=0`) in `AUDIO_ONLY_AAC`.
- **Studio 10-Bit → 8-Bit Color Contrast & Saturation Fidelity (Both MediaCodec & FFmpeg):**
  - Shared pure-Kotlin **ITU-R BT.2390-9** color science (`HdrSdrColorScience`) anchored at **203-nit ITU-R BT.2408** diffuse white with soft hue-preserving BT.2020 → BT.709 gamut compression, Stevens/Hunt perceptual contrast & saturation, and exact BT.709 OETF.
  - **MediaCodec:** Routed 10-bit HDR / HLG / Wide-Gamut BT.2020 SDR / 10-bit SDR → 8-bit outputs (non-Hardsub) directly to `DirectMediaCodecTranscoder`'s custom **OpenGL ES 3.0 Studio BT.2390-9 GPU shader** (replacing Media3's `sdrMaxLuminance = 500.0` green-channel dimming shader, while keeping 8-bit SDR at 0% overhead), added `Media3HdrSdrRestoreGlEffect` before `OverlayEffect` on HDR Hardsub jobs, and round-tripped `colorRange`, `hdrMasterDisplay`, and `hdrMaxCll` across `:turbo` IPC.
  - **FFmpeg:** Replaced FFmpeg 9's unreliable `-h filter=zscale` stdout check with real ~15 ms 1-frame 10-bit PQ null probes for both `zscale` and `lut3d`, added a primary 65×65×65 Adobe `.cube` tetrahedral `lut3d` pipeline matching MediaCodec pixel-for-pixel, upgraded the fallback/preview filter to `npl=203` + BT.2020-space calibrated `tonemap=mobius:param=0.50:desat=0:peak=…` + Floyd-Steinberg `d=error_diffusion` + perceptual `eq`, and folded numeric downscaling directly into `zscale=w=…:h=…:f=spline36:`.
- **AI Translation Style Transparency, Stage 3 1%-Stuck Fix & Reassuring Placeholder:**
  - Selecting `Resmi` (`FORMAL`) or `Argo Açık` (`STREET_SLANG`) now displays its exact Hy-MT3 style prompt directly inside the editable prompt box (`Varsayılan` clears it), while routing unmodified presets cleanly through Hy-MT3's compact Style template without double-injection.
  - Eliminated Stage 3's long 1% stall with custom prompts via `prefill_128`-safe custom-prompt batch sizing (`planHyMt3TranslationBatchesForPrompt`), an adaptive 2-miss batch circuit breaker, immediate post-load Stage 3 progress (`2%`), and per-line fallback progress updates.
  - Prepended a clear `%1` reassurance notice at the start of `aiSubFeedWaitingPlaceholder` explaining that the model is loading into memory and translating the first sentence group.
- **120Hz Infinite Subtitle Ribbon Top Second Timestamps:**
  - Added zero-allocation monospace per-second timestamps (`0:00`, `0:01`, `1:05`, `1:01:01`) along the top `26.dp` Canvas ruler of `InfiniteHorizontalSubtitleRibbon` using a `remember`-cached `Paint` + reusable `CharArray(16)`, preserving 120Hz smoothness and exact `132.dp` layout geometry.

## v2.4.8
- **Clean `com.editerya` Package, Namespace & JNI Migration:** Migrated all Kotlin source/test packages, Android `namespace`, ProGuard keep rule, internal service `ACTION_*` constants, and all 11 native C JNI symbols (`Java_com_editerya_service_NativeCpuAffinity_*`) cleanly from legacy `com.example` to `com.editerya` while keeping `applicationId = "com.editerya"`, DataStore storage, FileProvider authorities, and permanent APK signing 100% upgrade-compatible.
- **Expandable Subtitle Font Picker + Arabic & Asian Script Support:**
  - Preserved the clean 3-card subtitle font row (`Roboto`, `Montserrat`, `PT Serif`) and added a sleek expandable downward-chevron toggle revealing 6 additional curated static bold fonts (`Poppins`, `Barlow Condensed`, `Ubuntu`, `IBM Plex Sans Arabic`, `Kanit`, `IBM Plex Mono`).
  - Added Android system font directory fallback (`/system/fonts`, `/product/fonts`) after bundled fonts in FFmpeg `libass` fontconfig registration so Arabic (RTL), Persian, Chinese, Japanese, Korean, Hindi, Thai, and Hebrew render cleanly across Live Preview, MediaCodec Hardsub, and FFmpeg `libass` Hardsub with zero APK bloat.
- **Refined App Icon & README Header:** Removed the curved stroke drawn under the pencil in `ic_launcher_editorial_pencil.png` and all legacy mipmap densities while preserving the filmstrip and pencil pixel-for-pixel, and updated the README title to single-line `Editerya Media Editor & Compressor`.

## v2.4.7
- **Automatic 10-Bit → 8-Bit Color Preservation (FFmpeg + MediaCodec Sweet Spot):**
  - **MediaCodec Hardware Turbo:** Routed all HDR → 8-bit SDR encodes unconditionally to Media3's zero-copy **OpenGL ES 3.0 GPU tone-mapping shader** (`HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL`), bypassing Qualcomm/OEM decoder `KEY_COLOR_TRANSFER_REQUEST` washout (~0–5% GPU overhead, 0% on SDR), and stamped explicit BT.709 SDR color tags across every tier (`DirectMediaCodecTranscoder` + `CleanHardwareEncoderFactory`).
  - **FFmpeg Engine:** Automatically enables vibrant, high-efficiency 10-bit → 8-bit color handling without prompting:
    - **HDR10 / HLG / Dolby Vision / BT.2020 → 8-bit:** Slice-threaded (`-filter_threads 0`) `zscale` + BT.709 primary mapping before **`tonemap=tonemap=mobius:desat=0`** (1:1 vivid SDR midtones instead of Hable's darker midtone roll-off) + fast ARM64 NEON ordered Bayer dithering (`d=ordered`) + complete BT.709 VUI tags (runs after downscaling for 4×–9× fewer pixels). Added Dolby Vision side-data and lightweight `MediaExtractor` colorimetry fallback when MKV/MP4 container headers omit `color_transfer`.
    - **10-bit Wide-Gamut SDR (`bt2020` + SDR transfer) → 8-bit:** Gamut-only BT.2020 → BT.709 mapping with `d=ordered` and zero HDR luminance compression.
    - **10-bit Standard SDR → 8-bit:** Ultra-fast `zscale=d=ordered,format=yuv420p` (<1.5% CPU) + complete BT.709 VUI tags (`primaries` + `trc` + `colorspace` + `range`) so players never fall back to BT.601 or banded bit-truncation.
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
