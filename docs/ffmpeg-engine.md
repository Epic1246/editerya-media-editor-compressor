# FFmpeg Engine & Media Rules

## Custom ARM64 Native Build (`arthenica/ffmpeg-kit-next`)

Release APKs ship exclusively with a single custom-compiled `arm64-v8a` FFmpegKit Next AAR (`FFmpeg 9.0.2`, 16 KB ELF page-aligned) built via `scripts/build_optimized_ffmpegkit_arm64.sh` and `scripts/patch_ffmpegkit_arm64_simd.py`:

- **Compiler & Linker:** Android NDK r30 Clang 21, `-O3`, `-Wl,--lto-O3`, `-Wl,-Bsymbolic-functions` (Zero-PLT), runtime-dispatched ARMv8 `NEON + DotProd + I8MM`.
- **Bundled Libraries:** GPL `libx264`, 8-bit + 10-bit Main10 `libx265`, `libmp3lame`, `libass` (hardsub rendering), `libopus`, `libvorbis`, `libvpx`, `dav1d`, `libwebp`, and `libzimg` (`zscale` for HDR-to-SDR tone-mapping).
- **I/O & Allocator Tuning:** Patched `256 KB` `ffkitsaf:` SAF read buffer and Bionic/Scudo `mallopt(M_DECAY_TIME, 1)` during encoding (reset + `M_PURGE` on teardown).
- **FFmpegKit Kotlin API Rule:** `arthenica/ffmpeg-kit-next` compiles Java/Kotlin session models with non-public backing fields, so all call sites must invoke explicit getters (`getReturnCode()`, `getSessionId()`, `getMediaInformation()`, `getStreams()`, `getAllProperties()`, `getAllLogsAsString()`, `getOutput()`, `getType()`, `getCodec()`, `getWidth()`, `getHeight()`, `getDuration()`, `getSize()`, `getBitrate()`).

## Normalized Execution Pool & Scheduling

- Software FFmpeg commands execute on a dedicated `fflab-ffmpeg-exec-*` executor inside `FfmpegEngine.executeStep` whose `beforeExecute` hook resets `nice=0` and unlocks all physical cores (`0..N-1`) before `nativeFFmpegExecute` invokes `av_cpu_count()` / `x264_cpu_num_processors()`.
- `CpuPerformanceBooster` keeps software FFmpeg scheduling neutral (`nice=0`, ADPF disabled, no little-core exclusion) with early discovery pulses (`0ms`, `650ms`, `1800ms`, `4500ms`) and a lightweight 5-second single-syscall check (`needsComputeNormalization`) to recover any OEM-applied throttling.
- `[BenchDiag]` snapshots run only when `-benchmark` or `-benchmark_all` is explicitly requested in Custom Command mode (`0 ms` overhead on normal jobs).

## Encoding Invariants (`FfmpegMath.kt`)

### 1. Adaptive 2-Pass ABR, Multichannel AAC Clarity & VFR Ratecontrol
- Target-size modes (`DISCORD_20MB`, `WHATSAPP_100MB`, `GMAIL_25MB`, `CUSTOM_SIZE`) default to the `slow` encoder preset, reserve a container overhead factor, and split remaining bitrate across video and AAC audio with synchronized live FFmpeg + inline MediaCodec bitrate readouts, a strict `<700 kbps` guard, and a smart BPP resolution advisor.
- **Multichannel AAC Downmix (`resolveSafeAacTargetChannels`):** Whenever a surround source (`>2ch`, e.g. 5.1/7.1) is encoded to AAC at compact bitrates (`<= 192 kbps`, including 96k target-size audio), FFmpeg automatically emits `-ac 2` stereo downmix (with a `MediaExtractor` channel-count fallback in `FfmpegEngine` when container headers omit `channels`) so per-channel audio clarity never collapses.
- When `FpsOption.ORIGINAL` is selected, both Pass 1 (`/dev/null`) and Pass 2 use `-fps_mode vfr` so frame counts and 2-pass stats indices match exactly.
- For VFR inputs where `r_frame_rate` diverges >3% from average playback FPS (`MediaInfo.hasVfrRateMismatch`), `libx265` 2-Pass appends `:fps=<avg>` to `-x265-params` so ratecontrol matches real playback duration.

### 2. Aspect-Ratio, Ultrawide Badges, Anamorphic SAR & Color-Safe Scaling (`buildScaleFilter`)
- 4-way symmetric scaling prevents both portrait and ultrawide (e.g. `3840x1600`) pixel-count overflows while guaranteeing even dimensions (`-2` or `scale=trunc(iw/2)*2:trunc(ih/2)*2`).
- Ultrawide cinema dimensions are classified cleanly by long-edge resolution badges (`3840x1600` → `4K`, `2560x1080` → `2K`, etc.).
- Anamorphic inputs (`SAR != 1:1`, >2% deviation) normalize to square pixels (`scale=<outW>:<outH>,setsar=1`).
- Whenever `scale=...` executes without HDR-to-SDR tone-mapping and a valid color space/range is resolved from `ColorAndHdrPlan`, `buildScaleFilter` explicitly pins `in_color_matrix=<m>:out_color_matrix=<m>:in_range=<r>:out_range=<r>` (`bt709` → `bt709`, `bt470bg`/`smpte170m` → `bt601`, `bt2020nc`/`bt2020c` → `bt2020`; `tv`/`pc`) so `swscale` never shifts YUV matrix or luma range during downscaling.

### 3. Closed-GOP `libx265`, 10-Bit SDR/Wide-Gamut/HDR Colorimetry (`setparams`), and 8-Bit HDR Tone-Mapping
- Every `libx265` encode emits `-profile:v main10` (`BIT_10`) or `-profile:v main` (`BIT_8`) and `open-gop=0:repeat-headers=1` in `-x265-params` (0% speed penalty; ensures Android `MediaCodec` hardware decoders initialize and seek reliably).
- **Deep 10-Bit Color & SEI Probing (`FfmpegEngine.probeMedia`):** Extracts stream-level `color_primaries`, `color_transfer`, `color_space`, `color_range`, and `side_data_list` (`Mastering display metadata` → `master-display=...`, `Content light level metadata` → `max-cll=...`, Dolby Vision `dv_bl_signal_compatibility_id`, HDR10+ `SMPTE2094-40`, HDR Vivid CUVA). When a 10-bit/12-bit source reports any `unknown`/missing color field at the stream header, `probeMedia` runs a fast single-frame `ffprobe -show_frames` fallback (capturing frame-0 HLG SEI and dynamic/static side data) followed by an Android `MediaExtractor` fallback (unwrapping AOSP extended `KEY_COLOR_STANDARD` values such as `0x10007`).
- **Complete VUI + `setparams` MP4 `colr` Tagging (FFmpeg 9.0.2 Trac #11238 / #11309 Fix):** Because FFmpeg `9.0.2` overwrites `enc_ctx->color_primaries` and `enc_ctx->color_trc` from untagged AVFrames inside `enc_open()` (which would otherwise cause `movenc.c` to omit the MP4 `colr` `nclx` box), `FfmpegMath.buildColorAndHdrPlan` emits a zero-cost metadata-only `setparams=color_primaries=...:color_trc=...:colorspace=...:range=...` filter across all 6 video encode paths (placed after `scale` and before `ass` in Hardsub) alongside matching CLI `-color_*` flags and `-x265-params` (`colorprim=`, `transfer=`, `colormatrix=`, `range=`).
- **Partial Tag Completion & AOSP 4K Wide-Gamut Preservation:**
  - **4K 10-bit/12-bit partial BT.709 targeting `BIT_10`:** When `MediaInfo.isUhd4kOrLarger` (`width >= 3840 || height >= 3840 || width*height >= 3840*1634`) is true and the source carries `color_space=bt709` with `unknown`/missing primaries and transfer, `buildColorAndHdrPlan` resolves `color_primaries=bt2020`, `color_trc=bt709`, `colorspace=bt709`, `color_range=tv` (matching AOSP `ColorUtils::setDefaultCodecColorAspectsIfNeeded` / `HAL_DATASPACE_STANDARD_BT2020` so both 4K and downscaled 1080p/720p outputs preserve the exact original Android playback gamut).
  - **Standard partial SDR tuples (`< 4K`, explicit `bt709` primaries, or `BIT_8` targets):** Completes missing `bt709` / `smpte170m` / `bt470bg` partners and defaults missing range to `tv`/`limited`; never fabricates tags or `setparams` when all three colorimetry fields are `unknown`/null.
  - **10-bit HDR (`BIT_10`) outputs:** Completes any missing BT.2020/limited tags on explicit PQ (`smpte2084`) or HLG (`arib-std-b67`) streams and preserves HDR10 SEI (`hdr10=1:hdr10-opt=1`, `master-display`, `max-cll`) or HLG (`atc-sei=18`) at 0% speed cost.
- **8-bit explicit HDR (`BIT_8`) outputs:** When an explicit HDR transfer source (`smpte2084` / `arib-std-b67`) is encoded to 8-bit (`BIT_8`) and `zscale` is available, `FfmpegMath` appends `zscale` + `tonemap=tonemap=hable:desat=0` → `zscale=p=bt709:t=bt709:m=bt709:r=tv,format=yuv420p` **after** downscaling and **before** hardsub rendering (with `zscale` natively stamping all 4 AVFrame color properties for MP4 `colr`).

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
