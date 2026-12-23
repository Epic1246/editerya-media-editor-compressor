# FFmpeg Engine & Media Rules

## Custom ARM64 Native Build (`arthenica/ffmpeg-kit-next`)

Release APKs ship exclusively with a single custom-compiled `arm64-v8a` FFmpegKit Next AAR (`FFmpeg 9.0.x`, 16 KB ELF page-aligned) built via `scripts/build_optimized_ffmpegkit_arm64.sh` and `scripts/patch_ffmpegkit_arm64_simd.py`:

- **Compiler & Linker:** Android NDK r30 Clang 21, `-O3`, `-Wl,--lto-O3`, `-Wl,-Bsymbolic-functions` (Zero-PLT), runtime-dispatched ARMv8 `NEON + DotProd + I8MM`.
- **Bundled Libraries:** GPL `libx264`, 8-bit + 10-bit Main10 `libx265`, `libmp3lame`, `libass` (hardsub rendering), `libopus`, `libvorbis`, `libvpx`, `dav1d`, `libwebp`, and `libzimg` (`zscale` available for custom commands/filters).
- **I/O & Allocator Tuning:** Patched `256 KB` `ffkitsaf:` SAF read buffer and Bionic/Scudo `mallopt(M_DECAY_TIME, 1)` during encoding (reset + `M_PURGE` on teardown).
- **FFmpegKit Kotlin API Rule:** `arthenica/ffmpeg-kit-next` compiles Java/Kotlin session models with non-public backing fields, so all call sites must invoke explicit getters (`getReturnCode()`, `getSessionId()`, `getMediaInformation()`, `getStreams()`, `getAllProperties()`, `getAllLogsAsString()`, `getOutput()`, `getType()`, `getCodec()`, `getWidth()`, `getHeight()`, `getDuration()`, `getSize()`, `getBitrate()`).

## Normalized Execution Pool & Scheduling

- Software FFmpeg commands execute on a dedicated `fflab-ffmpeg-exec-*` executor inside `FfmpegEngine.executeStep` whose `beforeExecute` hook resets `nice=0` and unlocks all physical cores (`0..N-1`) before `nativeFFmpegExecute` invokes `av_cpu_count()` / `x264_cpu_num_processors()`.
- `CpuPerformanceBooster` keeps software FFmpeg scheduling neutral (`nice=0`, ADPF disabled, no little-core exclusion) with early discovery pulses (`0ms`, `650ms`, `1800ms`, `4500ms`) and a lightweight 5-second single-syscall check (`needsComputeNormalization`) to recover any OEM-applied throttling.
- `[BenchDiag]` snapshots run only when `-benchmark` or `-benchmark_all` is explicitly requested in Custom Command mode (`0 ms` overhead on normal jobs).

## Encoding Invariants (`FfmpegMath.kt`)

### 1. Adaptive 2-Pass ABR, 10-Tier Anti-Overshoot & VFR Ratecontrol
- Target-size modes (`DISCORD_20MB`, `WHATSAPP_100MB`, `GMAIL_25MB`, `CUSTOM_SIZE`) reserve a container overhead factor, default to and star **`PresetOption.SLOW`** (`slow`) while CRF modes stay on `PresetOption.FAST`, and split remaining bitrate across video and AAC audio using a **10-tier anti-overshoot** budget model (`computeTargetSizePlan`).
- **Smart Resolution-First & High-FPS-Preserving Advisor (`recommendTargetSizeFpsAndResolution`):** Proactively pre-selects `1080p` on `> 1080p` sources (4K / 1440p) whenever original-resolution effective BPP drops below `0.036` (with H.265 `1.35×` efficiency weighting), `720p` below `0.022` BPP, and `480p` below `0.015` BPP; for high-FPS sources (`> 30.5 FPS`), solves tightness via resolution scaling first and recommends `30 FPS` only as a last resort under extreme starvation (`< 500 kbps` or `< 0.014` BPP). Any axis manually touched by the user is strictly preserved.
- When `FpsOption.ORIGINAL` is selected, both Pass 1 (`/dev/null`) and Pass 2 use `-fps_mode vfr` so frame counts and 2-pass stats indices match exactly.
- For VFR inputs where `r_frame_rate` diverges >3% from average playback FPS (`MediaInfo.hasVfrRateMismatch`), `libx265` 2-Pass appends `:fps=<avg>` to `-x265-params` so ratecontrol matches real playback duration.

### 2. Aspect-Ratio & Anamorphic SAR Scaling (`buildScaleFilter`)
- 4-way symmetric scaling prevents both portrait and ultrawide (e.g. `3840x1600`) pixel-count overflows while guaranteeing even dimensions (`-2` or `scale=trunc(iw/2)*2:trunc(ih/2)*2`).
- Anamorphic inputs (`SAR != 1:1`, >2% deviation) normalize to square pixels (`scale=<outW>:<outH>,setsar=1`).

### 3. Closed-GOP `libx265`, 10-Bit HDR10/HLG Preservation & 3-Tier 8-Bit Color Pipeline
- Every `libx265` encode emits `-profile:v main10` (`BIT_10`) or `-profile:v main` (`BIT_8`) and `open-gop=0:repeat-headers=1` in `-x265-params` (0% speed penalty; ensures Android `MediaCodec` hardware decoders initialize and seek reliably).
- `FfmpegEngine.probeMedia` extracts `color_primaries`, `color_transfer`, `color_space`, `color_range`, HDR10 `side_data_list` (`Mastering display metadata`, `Content light level metadata`), and Dolby Vision (`dovi`) side-data; for 10/12-bit streams with omitted container headers (e.g. MKV HEVC re-encodes), it runs `MediaExtractor` + API 30+ `MediaMetadataRetriever` (without trusting untagged `COLOR_TRANSFER_SDR_VIDEO` defaults) followed by a fast single-frame FFprobe fallback (`probeVideoColorFromFirstFrame`, `-read_intervals %+#1 -show_frames` via a fresh zero-copy SAF token) to recover bitstream SPS VUI and SEI Mastering Display / MaxCLL / DoVi metadata.
- **Mode 3.0 — 10-Bit Output Preservation (`yuv420p10le`):** Preserves full source VUI colorimetry (`-color_primaries`, `-color_trc`, `-colorspace`, `-color_range`) and x265 SEI (`colorprim`, `transfer`, `colormatrix`, `range`, PQ `hdr10=1:hdr10-opt=1`, `master-display`, `max-cll`, or HLG `atc-sei=18`) with zero tone-mapping.
- **8-Bit Output Invariants (`yuv420p`):** 8-bit outputs **NEVER** stamp HDR metadata (`bt2020`/`smpte2084`/`hdr10=1`); they always tag BT.709 SDR Limited VUI (`-color_primaries bt709 -color_trc bt709 -colorspace bt709 -color_range tv`, `-x264-params colorprim=bt709:transfer=bt709:colormatrix=bt709`, `-x265-params ...:colorprim=bt709:transfer=bt709:colormatrix=bt709:range=limited`, preserving explicit `<720p` SD BT.601 on 8-bit SDR sources), and `EncodingForegroundService` emits a single one-shot `[Renk]` / `[Color]` terminal line reporting the active tier and detected source tags:
  - **Katman 0A (Non-HDR 10-bit BT.709 SDR):** Matrix/range-locked `scale` (`in_color_matrix=bt709:out_color_matrix=bt709:in_range=<tv|pc>:out_range=tv,format=yuv420p`) — no `eq` or tonemap.
  - **Katman 0B (Non-HDR 10-bit Wide-Gamut BT.2020 SDR):** Downscales first, then converts via SIMD YUV `colorspace=all=bt709:iall=bt2020:irange=<tv|pc>:range=tv:fast=1,format=yuv420p`, with automatic silent fallback to a `33³` Wide-Gamut SDR `.cube` LUT on runtime failure.
  - **Katman 1 (True HDR PQ/HLG → 8-Bit Hybrid GPU → Raw NV12 Pipe):** Lightweight decoder-only + headless OpenGL ES 3.0 component (`HybridGpuPipeFeeder`) running inside `:encoder` (while `Media3TurboEngine` remains in `:turbo`). Shares the exact `HdrSdrColorScience.STUDIO_HDR_TO_SDR_GLSL_FUNCTIONS` BT.2390-9 shader using valid ESSL 3.00 `#extension GL_EXT_YUV_target : require` (with `GL_OES_EGL_image_external_essl3` alt + OES fallback; `ditherStrength = 0.0f` for Target-Size and `< 8 Mbps`), packs BT.709 Limited NV12 on GPU into a `(W/4) × (H*3/2)` `RGBA8` FBO, and streams via double-buffered `GL_PIXEL_PACK_BUFFER` + deterministic `CfrPipePacer` into `ParcelFileDescriptor.createPipe()` (`-f rawvideo -pix_fmt nv12 -s WxH -r FPS -i pipe:<fd>`), supporting both 1-Pass CRF and 2-Pass ABR with audio/subtitles mapped from Input 1. Any decoder/EGL/pipe error falls back cleanly to Katman 2 (logging `[Renk] Katman 1 → Katman 2 33³ LUT`).
  - **Katman 2 (True HDR PQ/HLG → 8-Bit CPU Fallback):** Runs fast (~100–250ms) 8–12 keyframe 10-bit PQ 99.5th-percentile peak pre-scan (`HdrKeyframePeakAnalyzer`, clamped `[300..4000]` nits, rejecting `COLOR_TRANSFER_SDR_VIDEO` and API 31+ 8-bit `YUV_420_888` byte-buffer decoder outputs so SDR white can never poison `peakNits` to 4000 nits) whenever `hdrMaxCll` is missing/invalid or contradicts `hdrMasterDisplay` by >2.5×, then generates a cache-friendly `33×33×33` tetrahedral `.cube` LUT in `workDir` applied strictly **after** downscaling (`scale=...:in_color_matrix=bt2020nc:in_range=<tv|pc>,format=rgb48le,lut3d=file='...':interp=tetrahedral,scale=out_color_matrix=bt709:out_range=tv,format=yuv420p`). Hardsub `ass=...` always runs **after** `lut3d` and `format=yuv420p`.

### 3.5. Multichannel AAC Clarity & Bandwidth Guard (`resolveSafeAacTargetChannels`)
- FFmpeg's built-in `aac` encoder computes its automatic lowpass cutoff (`AAC_CUTOFF_FROM_BITRATE`) strictly from **per-channel bitrate** (`bit_rate / channels`). Leaving a 5.1 (`6ch`) source untouched at `96k` (`16 kbps/ch`) drops the lowpass cutoff to **~3.2 kHz** (severely muffled audio), whereas stereo `96k` (`48 kbps/ch`) keeps a crisp **15 kHz** bandwidth matching MediaCodec.
- Every FFmpeg AAC encoding path (`FfmpegMath.buildFfmpegSteps` for 2-Pass Target-Size, Trim Lossless/CRF+AAC, Audio-Only AAC, Video+Audio CRF, Extract Audio AAC; `EncodingForegroundService.rescueMissingTurboAudio`; and `Media3CompatibilityAdvisor.resolveSafeAudioConvertChannels`) shares `FfmpegMath.resolveSafeAacTargetChannels(sourceChannels, targetBitrateKbps)`:
  - `> 2ch` (5.1/7.1) at `<= 192k` → emits **`-ac 2`** (crisp stereo + ~3× faster AAC encoding).
  - `> 6ch` (7.1+) at `> 192k` → emits **`-ac 6`** (5.1 cap for Android player compatibility).
  - `5.1` at `>= 256k` and all mono/stereo inputs keep original channel layouts untouched.
- `FfmpegEngine.probeMedia` also falls back to `MediaExtractor` `KEY_CHANNEL_COUNT` whenever FFprobe omits `channels`, guaranteeing multichannel downmix triggers reliably.

### 4. Hardsub `libass` Fontconfig & Multilingual Script Support
- `FfmpegEngine.prepareSubtitleWorkFiles` extracts all 9 bundled static bold UTF-8 subtitle fonts (`app/src/main/assets/subtitle_fonts/`) into `workDir/fonts` and registers `resolveLibassFontDirectories(fontsDir)` with `FFmpegKitConfig.setFontDirectoryList`: `workDir/fonts` comes **first** (so the user's selected bundled font always takes precedence for Latin/Turkish/Cyrillic/Greek/Arabic/Hindi/Thai), followed by readable Android system font directories (`/system/fonts`, `/product/fonts`, `/system/font`).
- Because `libass` is compiled with `fontconfig`, `HarfBuzz`, and `FriBidi`, any missing glyphs (such as Chinese, Japanese, Korean, Arabic/Persian/Urdu on Latin fonts, Devanagari, Thai, or Hebrew) fall back cleanly character-by-character to the device's built-in Noto CJK / Noto Naskh Arabic fonts with proper RTL shaping and zero extra APK bloat.

### 5. Container Selection, Subtitle Preservation & Trimming
- `FfmpegMath.resolveSafeVideoOutputExtension` selects `.mkv` (with lossless `-map 0:s? -c:s copy` and `-map 0:t? -c:t copy` for ASS fonts) whenever:
  - Embedded subtitles are preserved from Matroska/WebM, contain ASS/bitmap tracks, or exceed 2 tracks (preventing `mov_text` encoder OOM crashes on multi-language MKV movies), OR
  - Non-MP4-native audio (`eac3`, `ac3`, `dts`, `truehd`, `opus`, `flac`, `vorbis`, `pcm_*`, `alac`) is copied from a non-ISO-BMFF container (preventing invalid MP4 audio tracks such as `track 1: codec frame size is not set`), OR
  - Non-MP4-native video is stream-copied from Matroska/WebM.
- ISO-BMFF outputs (`.mp4`, `.mov`, `.m4v`) emit `-tag:v hvc1` for HEVC, `-bsf:a aac_adtstoasc` when stream-copying TS/FLV AAC, `-movflags +faststart`, and `-c:s copy` when existing text tracks are already `mov_text`/`tx3g`.
- Lossless keyframe trims use `-noaccurate_seek` with an adaptive B-frame-safe seek offset (`computeSafeNoAccurateSeekSec`); precise CRF trims always map `0:V:0` + `0:a:0?`, add `-avoid_negative_ts make_zero` and `-max_muxing_queue_size 1024`, and apply `-af aresample=async=1:first_pts=0` when encoding AAC.

## Custom FFmpeg / FFprobe Parser (`CustomFfmpegParser.kt`)

- Supports single and chained (`&&`, `;`, multi-line) `ffmpeg` and `ffprobe` commands, stripping Markdown fences, shell prompts, redirections, comments, and trailing Unix pipe filters.
- Adapts desktop GPU codecs/filters (`*_nvenc`, `*_qsv`, `*_amf`, `*_vaapi`, `*_videotoolbox`, `av1_*`, `libfdk_aac`, `scale_cuda=`, `hwupload_cuda`) to Android GPL equivalents.
- Handles rarely used CLI features cleanly:
  - Read-only info queries (`ffmpeg -version`, `-filters`, `-codecs`, `-encoders`, `-h ...`, `ffprobe -version`) run with `isInfoQuery = true` without injecting `-y`, `-i`, `-stats`, or dummy outputs.
  - Input-format lookahead (`hasFollowingInputFlag`) preserves synthetic `-f lavfi` / `-f rawvideo` inputs even when flags (`-t`, `-pix_fmt`, `-s`, `-r`) appear between `-f` and `-i`, and recognizes standalone `-lavfi` source graphs.
  - Stdout text/hash muxers (`md5`, `framemd5`, `hash`, `framehash`, `crc`, `framecrc`, `ffmetadata`, `streamhash` targeting `-`) capture into a temporary `workDir` file and display cleanly in `CommandOutputCard`.
  - Multi-output `-f tee` specifications preserve `[opts]` prefixes and `|` separators while routing each branch path into `workDir`.
  - Sandbox-hostile relative paths in `-segment_list`, `-hls_segment_filename`, `-vstats_file`, `-dump_attachment:*`, `-x264-params`/`-x265-params` `stats=`, and filter parameters (`subtitles=`, `ass=`, `movie=`, `amovie=`, `stats_file=`, `result=`, `input=`) are rewritten into `workDir`; `/system/fonts` is lazily registered once per process only when `drawtext`/`subtitles=`/`ass=` is used.
