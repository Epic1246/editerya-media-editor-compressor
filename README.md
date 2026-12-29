<div align="center">

<h2>Editerya Media Editor &amp; Compressor</h2>

**Desktop-grade video compression, 10-bit HDR editing, and 100% offline subtitles — built natively for Android.**

[![v2.4.10](https://img.shields.io/badge/v2.4.10-2E7D32?style=flat-square)](https://github.com/Epic1246/editerya-media-editor-compressor/releases/tag/v2.4.10)
[![Android 7.0+](https://img.shields.io/badge/Android-7.0%2B-3DDC84?style=flat-square&logo=android&logoColor=white)](https://github.com/Epic1246/editerya-media-editor-compressor/releases/tag/v2.4.10)
[![GPL-3.0](https://img.shields.io/badge/License-GPLv3-1E293B?style=flat-square)](LICENSE)

<p>
  <a href="#why-editerya">
    <img src="https://img.shields.io/badge/ZERO_PERMISSIONS-100%25_OFFLINE_%C2%B7_NO_ADS_%C2%B7_NO_TRACKING-0D9488?style=for-the-badge&labelColor=0F172A&logo=adguard&logoColor=2DD4BF" alt="Zero Permissions · 100% Offline · No Ads · No Tracking" height="36" />
  </a>
</p>

<a href="https://github.com/Epic1246/editerya-media-editor-compressor/releases/download/v2.4.10/Editerya.apk">
  <img src="https://img.shields.io/badge/DOWNLOAD_APK_(v2.4.10)-Android_Release-2E7D32?style=for-the-badge&logo=android&logoColor=white" alt="Download APK v2.4.10" height="64" />
</a>

<br/>
<br/>

<sub>
  <a href="https://github.com/Epic1246/editerya-media-editor-compressor/releases/tag/v2.4.10">Release v2.4.10 (Signed APK &amp; Source Code ZIP)</a>
  &nbsp;·&nbsp;
  <a href="https://github.com/Epic1246/editerya-media-editor-compressor/releases">All Releases &amp; Beta Builds</a>
</sub>

</div>

---

## Screenshots

<p align="center">
  <a href="https://raw.githubusercontent.com/Epic1246/editerya-media-editor-compressor/main/docs/screenshots/studio-workspace.jpg"><img src="docs/screenshots/studio-workspace.jpg" width="32%" alt="Studio Workspace — Desktop-Grade Media Studio" /></a>
  <a href="https://raw.githubusercontent.com/Epic1246/editerya-media-editor-compressor/main/docs/screenshots/precision-trimming.jpg"><img src="docs/screenshots/precision-trimming.jpg" width="32%" alt="Precision Trimming — Frame-Accurate 10-Bit Cut" /></a>
  <a href="https://raw.githubusercontent.com/Epic1246/editerya-media-editor-compressor/main/docs/screenshots/adaptive-2pass-abr.jpg"><img src="docs/screenshots/adaptive-2pass-abr.jpg" width="32%" alt="Adaptive 2-Pass ABR — Exact File Sizes, First Try" /></a>
</p>

<p align="center">
  <sub>Click any screenshot to open full resolution and zoom.</sub>
</p>

---

## Why Editerya?

🛡️ **Zero permissions & 100% offline privacy** — No gallery, storage, or account permissions required; every compression, 10-bit HDR trim, and AI subtitle runs locally on-device with zero cloud uploads, zero ads, and zero tracking (optional offline AI models download straight into private app storage and clean up automatically on uninstall).<br/>
✅ **Exact file sizes, first try** — Hit Discord (`20 MB`), WhatsApp (`100 MB`), Gmail (`25 MB`), or custom MB targets with adaptive `slow` 2-pass ABR, synchronized live FFmpeg/MediaCodec bitrate & MB telemetry, automatic multichannel AAC stereo clarity downmix at compact bitrates, and a smart BPP resolution advisor.<br/>
✅ **Zero-copy input & 12 media modes** — Process 50 GB+ 4K MKV movies directly via SAF without duplicating gigabytes to cache across target-size compression, lossless/precise trimming, format remuxing, audio-only/video-only/CRF modes, audio extraction, softsub/hardsub burning, and custom FFmpeg/FFprobe commands.<br/>
✅ **Intact 10-bit SDR, wide-gamut & HDR color** — Both FFmpeg (`setparams` + MP4 `colr` + VUI/SEI) and Hardware MediaCodec (10-bit EGL `RGBA1010102` / `ABGR2101010`) preserve original 10-bit color tones across 4K and downscaled HEVC Main 10 encodes, or cleanly tone-map explicit HDR to 8-bit SDR.<br/>
✅ **Multi-x Hardware Turbo & instant silent preview** — Dedicated Direct 10-bit EGL MediaCodec & Media3 surface pipeline with ultrawide resolution badges, an H.264 low-BPP hardware limit advisor, instant FFmpeg fallback, and a 3-tier silent background preview engine (keeping 4K HEVC video on hardware ExoPlayer even when only surround audio needs live AAC preview transcoding).<br/>
✅ **100% Offline Auto Subtitles & multilingual typography** — Speech segmentation, multi-window Auto-LID with 37-language ASR, direct translation of loaded/embedded subtitles, per-video session history, 45 curated target languages in-app (powered by the 102-language Tencent Hy-MT3-1.8B model), and 9 bundled bold subtitle fonts with full RTL Arabic, CJK, Hindi, and Thai rendering via Android system font fallback.<br/>
✅ **Raw FFmpeg & FFprobe power** — Run custom multi-step commands and filtergraphs straight on your phone.<br/>
✅ **Cream & Cello editorial UI** — Warm, crisp 120Hz Jetpack Compose studio with full English & Turkish support.

---

## Tech Highlights

- **Engine:** `FFmpeg 9.0.2` (`ffmpeg-kit-next`) · `NDK r30 Clang 21` · `-O3` · `LTO-O3` · `Zero-PLT` · `16 KB ELF`
- **ARM64 SIMD:** Runtime `NEON` · `DotProd` · `I8MM` · `10-bit libx265` (`Main 10` / `hvc1`) · `libass` · `libzimg`
- **Isolation:** Headless `:encoder` & `:turbo` processes · Full-core affinity · `256 KB` buffered `ffkitsaf:` · `Scudo` tuning
- **Hardware:** `DirectMediaCodec` (`RGBA1010102` / `ABGR2101010` 10-bit EGL) · `Media3 Transformer` · H.264 BPP limit advisor
- **Offline AI:** `Silero VAD` · `Smart-Turn v3.2` · `Qwen3-ASR 0.6B` (Auto-LID) · `Parakeet Ultra 0.6B` · `Balbal-v2-Manas` · `Hy-MT3-1.8B INT8` (`LiteRT-LM`, `prefill_128` batching)
- **Background:** `mediaProcessing` & `dataSync` foreground services · Parallel `HTTP Range` resume · Sliding `PARTIAL_WAKE_LOCK`
- **UI & Packaging:** `Jetpack Compose` · `120Hz` draw-phase animations · Bilingual (`EN` / `TR`) · R8 `arm64-v8a` · Permanent signed `com.editerya`

---

## Documentation

- [Architecture Overview](docs/architecture.md) · [FFmpeg Engine & Color Pipeline](docs/ffmpeg-engine.md) · [Hardware MediaCodec Turbo](docs/turbo-mediacodec.md)
- [Offline AI Subtitle Pipeline](docs/ai-subtitle-pipeline.md) · [UI Guardrails & Build System](docs/ui-and-build.md) · [Changelog](CHANGELOG.md) · [Security Policy](SECURITY.md) · [Contributing](CONTRIBUTING.md)

---

<a id="build-from-source--release-verification"></a>
<details>
<summary><strong>Build from Source &amp; Release Verification</strong></summary>

### 1. Verify Official Releases (SHA-256 & Sigstore SLSA Provenance)

Every official `Editerya.apk` is compiled transparently on public GitHub Actions ([`.github/workflows/build-apk.yml`](.github/workflows/build-apk.yml)) straight from this repository (`main` publishes stable **Latest** releases such as `v2.4.10`; `main-test` publishes **Beta** prereleases) and is released alongside `Editerya.apk.sha256`, the permanent `com.editerya` Android signing certificate SHA-256 fingerprint (`707260dfdff21ecd05b4c50f6f50e1c0f427f4736838560fe4c101d3e2db175f`), and a Sigstore SLSA build provenance attestation (`actions/attest-build-provenance`). See [SECURITY.md](SECURITY.md) for full verification details.

```bash
# 1. Verify file integrity against the published SHA-256 checksum
sha256sum -c Editerya.apk.sha256

# 2. Cryptographically verify the APK was built by this repository's GitHub Actions workflow
gh attestation verify Editerya.apk -R Epic1246/editerya-media-editor-compressor

# 3. Inspect the Android v2/v3 signing certificate digest (expected: 707260dfdff21ecd05b4c50f6f50e1c0f427f4736838560fe4c101d3e2db175f)
apksigner verify --print-certs Editerya.apk
```

### 2. Fast Local Debug Build & Unit Tests

**Prerequisites:** JDK 21, Android SDK 36.1 (`compileSdk 36.1`, `minSdk 24`, `targetSdk 36`, CMake 3.22.1+ & NDK), and Gradle 9.3.1 (`gradle` on `PATH`, or Android Studio — `gradle-wrapper.jar` is intentionally omitted from git).

```bash
# 1. Download the required Sherpa-ONNX v2.0.3 static-link AAR (gitignored)
mkdir -p app/libs
curl -fSL "https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.3/sherpa-onnx-static-link-onnxruntime-2.0.3.aar" \
  -o app/libs/sherpa-onnx-static-link-onnxruntime-2.0.3.aar

# 2. Generate a local debug keystore (gitignored)
keytool -genkeypair -v -keystore debug.keystore -storepass android -keypass android \
  -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
  -dname "CN=Android Debug,O=Android,C=US"

# 3. Run unit tests & build a Debug APK (automatically uses Maven FFmpegKit fallback locally)
gradle testDebugUnitTest
gradle assembleDebug
```

### 3. Compile Custom FFmpeg 9 (`ffmpeg-kit-next` ARM64-O3) & Release APK

Official releases replace the Maven fallback with a custom `arm64-v8a` Full-GPL AAR (`FFmpeg 9.0.2`, `-O3`, `LTO-O3`, runtime `NEON + DotProd + I8MM`, 10-bit `libx265`, `libass`, `libzimg`, 16 KB ELF) built via Nix from [`arthenica/ffmpeg-kit-next`](https://github.com/arthenica/ffmpeg-kit-next) using [`scripts/build_optimized_ffmpegkit_arm64.sh`](scripts/build_optimized_ffmpegkit_arm64.sh) and [`scripts/patch_ffmpegkit_arm64_simd.py`](scripts/patch_ffmpegkit_arm64_simd.py):

```bash
# Requires Linux + Nix (e.g. Determinate Nix) and Android NDK
bash scripts/build_optimized_ffmpegkit_arm64.sh
# Produces:
#   app/libs/ffmpeg-kit-custom-arm64-gpl.aar
#   app/libs/ffmpeg-kit-custom-arm64-gpl.aar.info.txt

# Build the R8-optimized arm64-v8a Release APK (strictly requires the custom AAR)
KEYSTORE_PATH=/path/to/your-release.jks STORE_PASSWORD=... KEY_PASSWORD=... \
  gradle assembleRelease -PrequireCustomFfmpeg=true --no-configuration-cache
```

> **Local Signing & Shared AAR Convenience:** Instead of passing environment variables on every build, you can store `EDITERYA_KEYSTORE_PATH`, `EDITERYA_STORE_PASSWORD`, `EDITERYA_KEY_PASSWORD`, and `EDITERYA_FFMPEG_AAR_DIR` (defaults to `~/.android/libs`) in `~/.gradle/gradle.properties`.
>
> **Note on APK Signatures:** Official releases are signed in CI with the maintainer's private permanent upload key (`com.editerya`) so users receive seamless in-place upgrades. Self-built APKs are signed with your own keystore (so their outer APK hash will differ); to cryptographically verify an official release binary against the public source and CI workflow, use `gh attestation verify` above (Sigstore SLSA provenance runs on public repository releases and is skipped automatically on private repos).

</details>

---

## Licenses & Open-Source Attribution

Editerya is distributed under **GNU GPL-3.0-or-later** (`SPDX-License-Identifier: GPL-3.0-or-later`) due to bundled GPL encoders (`libx264`, `libx265`). **AI model weights are not bundled in the APK** — they are downloaded optionally on-demand by the user into private app storage and remain governed by their respective upstream licenses. See [LICENSE](LICENSE) and [THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md) for full notices.

| Component | Purpose | License |
| :--- | :--- | :--- |
| **FFmpeg & `ffmpeg-kit-next`** | Core transcoding, muxing, `ffprobe`, `libass`, `libzimg` | LGPL / GPLv3 |
| **`libx264` & `libx265`** | H.264 & 10-bit HEVC software encoders | GPLv2+ |
| **AndroidX Media3 & Jetpack Compose** | Hardware Transformer, ExoPlayer, 120Hz UI | Apache 2.0 |
| **Sherpa-ONNX & ONNX Runtime** | On-device ASR & VAD inference runtimes | Apache 2.0 / MIT |
| **Silero VAD & Smart-Turn v3.2** | Voice activity & natural turn segmentation *(optional download)* | MIT / BSD-2 |
| **Parakeet Ultra 0.6B** | English + 24 European languages ASR *(optional download)* | CC BY 4.0 |
| **Qwen3-ASR 0.6B** | Asian & MENA specialist ASR *(optional download)* | Apache 2.0 |
| **Balbal-v2-Manas (Eray Yapağcı)** | Turkish specialist ASR *(optional download)* | **balbal Community License 1.1** *(code: Apache 2.0; base encoder: NVIDIA CC BY 4.0)* |
| **Tencent Hy-MT3-1.8B & LiteRT-LM** | Offline contextual translation (45 curated target languages in-app; 102-language model) *(optional download)* | Apache 2.0 |

> **Balbal-v2-Manas Attribution:** Speech recognition by **balbal-v2-manas (Eray Yapağcı)** — [Powered by balbal](https://github.com/erayyap/balbal). Model weights, tokenizer, and language model are subject to the **balbal Community License 1.1** (free for research, non-commercial use, and qualifying small businesses under USD 1M annual revenue / <25 people / <USD 250k outside funding; larger commercial use requires a separate license). The encoder was initialized from NVIDIA's `stt_en_fastconformer_ctc_large` (**CC BY 4.0**).

