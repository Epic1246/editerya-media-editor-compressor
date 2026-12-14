# FFmpeg Engine & Media Rules

## Custom ARM64 Native Build (`arthenica/ffmpeg-kit-next`)

Release APKs ship exclusively with a single custom-compiled `arm64-v8a` FFmpegKit Next AAR (`FFmpeg 9.0.x`, 16 KB ELF page-aligned) built via `scripts/build_optimized_ffmpegkit_arm64.sh` and `scripts/patch_ffmpegkit_arm64_simd.py`:

- **Compiler & Linker:** Android NDK r30 Clang 21, `-O3`, `-Wl,--lto-O3`, `-Wl,-Bsymbolic-functions` (Zero-PLT), runtime-dispatched ARMv8 `NEON + DotProd + I8MM`.
- **Bundled Libraries:** GPL `libx264`, 8-bit + 10-bit Main10 `libx265`, `libmp3lame`, `libass` (hardsub rendering), `libopus`, `libvorbis`, `libvpx`, `dav1d`, `libwebp`, and `libzimg` (`zscale` for HDR-to-SDR tone-mapping).
- **I/O & Allocator Tuning:** Patched `256 KB` `ffkitsaf:` SAF read buffer and Bionic/Scudo `mallopt(M_DECAY_TIME, 1)` during encoding (reset + `M_PURGE` on teardown).
- **FFmpegKit Kotlin API Rule:** `arthenica/ffmpeg-kit-next` compiles Java/Kotlin session models with non-public backing fields, so all call sites must invoke explicit getters (`getReturnCode()`, `getSessionId()`, `getMediaInformation()`, `getStreams()`, `getAllProperties()`, `getAllLogsAsString()`, `getOutput()`, `getType()`, `getCodec()`, `getWidth()`, `getHeight()`, `getDuration()`, `getSize()`, `getBitrate()`).

## Normalized Execution Pool & Scheduling

- Software FFmpeg commands execute on a dedicated `fflab-ffmpeg-exec-*` executor inside `FfmpegEngine.executeStep` whose `beforeExecute` hook resets `nice=0` and unlocks all physical cores (`0..N-1`) before `nativeFFmpegExecute` invokes `av_cpu_count()` / `x264_cpu_num_processors()`.
- `CpuPerformanceBooster` keeps software FFmpeg scheduling neutral (`nice=0`, ADPF disabled, no little-core exclusion) with early discovery pulses (`0ms`, `650ms`, `1800ms`, `4500ms`) and a lightweight 5-second single-syscall check (`needsComputeNormalization`) to recover any OEM-applied throttling.
- `[BenchDiag]` snapshots run only when `-benchmark` or `-benchmark_all` is explicitly requested in Custom Command mode (`0 ms` overhead on normal jobs).

## Encoding Invariants (`FfmpegMath.kt`)

### 1. Adaptive 2-Pass ABR & VFR Ratecontrol
- Target-size modes (`DISCORD_20MB`, `WHATSAPP_100MB`, `GMAIL_25MB`, `CUSTOM_SIZE`) reserve a container overhead factor and split remaining bitrate across video and AAC audio with stress-tier resolution/audio clamping.
- When `FpsOption.ORIGINAL` is selected, both Pass 1 (`/dev/null`) and Pass 2 use `-fps_mode vfr` so frame counts and 2-pass stats indices match exactly.
- For VFR inputs where `r_frame_rate` diverges >3% from average playback FPS (`MediaInfo.hasVfrRateMismatch`), `libx265` 2-Pass appends `:fps=<avg>` to `-x265-params` so ratecontrol matches real playback duration.

### 2. Aspect-Ratio & Anamorphic SAR Scaling (`buildScaleFilter`)
- 4-way symmetric scaling prevents both portrait and ultrawide (e.g. `3840x1600`) pixel-count overflows while guaranteeing even dimensions (`-2` or `scale=trunc(iw/2)*2:trunc(ih/2)*2`).
- Anamorphic inputs (`SAR != 1:1`, >2% deviation) normalize to square pixels (`scale=<outW>:<outH>,setsar=1`).

### 3. Closed-GOP `libx265`, 10-Bit HDR10 VUI+SEI, and Automatic 10-Bit → 8-Bit Color Preservation
- Every `libx265` encode emits `-profile:v main10` (`BIT_10`) or `-profile:v main` (`BIT_8`) and `open-gop=0:repeat-headers=1` in `-x265-params` (0% speed penalty; ensures Android `MediaCodec` hardware decoders initialize and seek reliably).
- `FfmpegEngine.probeMedia` extracts `color_primaries`, `color_transfer`, `color_space`, `color_range`, HDR10 `side_data_list` (`Mastering display metadata` → `master-display=...`, `Content light level metadata` → `max-cll=...`), and Dolby Vision (`dovi`) side-data. Whenever a 10/12-bit source omits `color_transfer`/`color_primaries`/`color_space` in container headers, a lightweight ~3 ms `MediaExtractor` fallback (`probeVideoColorWithExtractor`) recovers bitstream colorimetry automatically.
- **10-bit HEVC (`BIT_10`) outputs:** Preserve valid container and x265 VUI color flags plus HDR10 SEI (`hdr10=1:hdr10-opt=1`, `master-display`, `max-cll`) or HLG (`atc-sei=18`) at 0% speed cost.
- **Automatic 10-bit/12-bit → 8-bit (`BIT_8`) Studio color accuracy (`HdrSdrColorScience` + `buildColorAndHdrPlan`, verified at runtime via real ~15 ms 1-frame 10-bit PQ null tests in `FfmpegEngine.probeEncoderCapabilities` rather than FFmpeg 9 `-h` stdout parsing, slice-threaded across all cores via `-filter_threads 0`, folding numeric resizes directly into `zscale=w=…:h=…:f=spline36:` in full 16-bit/float precision instead of pre-scaling in `swscale`, and always running before hardsub rendering):**
  - **10-bit HDR (`needsHdrToSdrTonemap` — PQ `smpte2084`, HLG `arib-std-b67`, Dolby Vision, Mastering Display / MaxCLL, or untagged 10-bit BT.2020):**
    - **Primary Studio 3D LUT Path (`lut3dSupportsHdrTonemap`):** Generates a 65×65×65 Adobe `.cube` 3D LUT in `workDir` (`HdrSdrColorScience.writeStudioHdrToSdrCubeLut` — exact ITU-R BT.2390-9 EETF anchored at 203-nit ITU-R BT.2408 diffuse white, soft hue-preserving BT.2020 → BT.709 gamut compression, Stevens/Hunt perceptual contrast & saturation, exact BT.709 OETF; matching MediaCodec pixel-for-pixel) and runs `zscale=[w=…:h=…:f=spline36:]min=…:rin=…:m=gbr:r=pc,format=gbrp16le,lut3d=file='…':interp=tetrahedral,zscale=pin=bt709:tin=bt709:min=gbr:rin=pc:p=bt709:t=bt709:m=bt709:r=tv:d=error_diffusion,format=yuv420p` + complete BT.709 VUI tags.
    - **Calibrated Mobius Fallback / Preview Path:** Runs `zscale=[w=…:h=…:f=spline36:]tin=…:min=…:pin=…:rin=…:t=linear:npl=203,format=gbrpf32le,tonemap=tonemap=mobius:param=0.50:desat=0:peak=<peak/203>,zscale=p=bt709:t=bt709:m=bt709:r=tv:d=error_diffusion,format=yuv420p,eq=contrast=1.06:saturation=1.12:gamma=0.97` (BT.2408 `npl=203`, tone-mapping in BT.2020 linear before BT.709 gamut conversion, calibrated `peak`, Floyd-Steinberg error-diffusion dithering).
  - **10-bit Wide-Gamut SDR (`isWideGamutSdr` — BT.2020 primaries/matrix with an explicit SDR transfer curve):** Performs linear BT.2020 → BT.709 gamut mapping + `d=error_diffusion` without HDR luminance compression.
  - **10-bit/12-bit Standard SDR → 8-bit SDR:** Applies Floyd-Steinberg error-diffusion dithering (`zscale=d=error_diffusion,format=yuv420p`) plus complete BT.709 VUI tags (`primaries` + `trc` + `colorspace` + `range`) so players never fall back to BT.601 or banded bit-truncation.
  - **8-bit SDR → 8-bit SDR:** Untouched zero-overhead pass-through.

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
