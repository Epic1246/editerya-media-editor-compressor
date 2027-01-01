<div align="center">

<img src="app/src/main/res/mipmap-xxxhdpi/ic_launcher.png" width="72" height="72" alt="Editerya Media Editor &amp; Compressor icon" />

<h2>Editerya Media Editor &amp; Compressor</h2>

**Desktop-grade video compression, 10-bit HDR editing, and 100% offline subtitles — built natively for Android.**

[![v2.4.12](https://img.shields.io/badge/v2.4.12-2E7D32?style=flat-square)](https://github.com/Epic1246/editerya-media-editor-compressor/releases/tag/v2.4.12)
[![Android 7.0+](https://img.shields.io/badge/Android-7.0%2B-3DDC84?style=flat-square&logo=android&logoColor=white)](https://github.com/Epic1246/editerya-media-editor-compressor/releases/tag/v2.4.12)
[![GPL-3.0](https://img.shields.io/badge/License-GPLv3-1E293B?style=flat-square)](LICENSE)

<p>
  <a href="#why-editerya">
    <img src="https://img.shields.io/badge/ZERO_PERMISSIONS-100%25_OFFLINE_%C2%B7_NO_ADS_%C2%B7_NO_TRACKING-0D9488?style=for-the-badge&labelColor=0F172A&logo=adguard&logoColor=2DD4BF" alt="Zero Permissions · 100% Offline · No Ads · No Tracking" height="36" />
  </a>
</p>

<a href="https://github.com/Epic1246/editerya-media-editor-compressor/releases/download/v2.4.12/Editerya.apk">
  <img src="https://img.shields.io/badge/DOWNLOAD_APK_(v2.4.12)-Android_Release-2E7D32?style=for-the-badge&logo=android&logoColor=white" alt="Download APK v2.4.12" height="64" />
</a>

<br/>
<br/>

<sub>
  <a href="https://github.com/Epic1246/editerya-media-editor-compressor/releases/tag/v2.4.12">Release v2.4.12 (Signed APK &amp; Source Code ZIP)</a>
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
✅ **Exact file sizes, first try** — Hit Discord (`20 MB`), WhatsApp (`100 MB`), Gmail (`25 MB`), or custom MB targets with adaptive 2-pass ABR.<br/>
✅ **Zero-copy input** — Process 50 GB+ 4K MKV movies directly via SAF without duplicating gigabytes to cache.<br/>
✅ **Intact 10-bit HDR & wide-gamut color** — Frame-accurate HEVC Main 10 trims keep HDR10 metadata and multi-track subtitles with exact clip duration, or cleanly convert HDR and wide-gamut SDR to 8-bit BT.709 via Vulkan `libplacebo` (with automatic CPU `zscale` fallback) in FFmpeg and zero-copy OpenGL ES 3.0 BT.2390 (BT.1886) / BT.2020→BT.709 shaders in MediaCodec Turbo.<br/>
✅ **Multi-x Hardware Turbo** — Dedicated MediaCodec / Media3 zero-copy EGL surface pipeline (10-bit `RGBA1010102` + 8-bit GLSL ES 3.0 BT.2390/BT.1886 & BT.2020→BT.709 shaders for H.264 / `hevc8`) with instant FFmpeg fallback.<br/>
✅ **100% Offline Auto Subtitles** — Speech segmentation, 37-language ASR, and 45 curated target languages in-app (powered by the 102-language Tencent Hy-MT3-1.8B model) running completely on your phone.<br/>
✅ **Raw FFmpeg & FFprobe power** — Run custom multi-step commands and filtergraphs straight on your phone.<br/>
✅ **Cream & Cello editorial UI** — Warm, crisp 120Hz Jetpack Compose studio with full English & Turkish support.

---

## Tech Highlights

- **Engine:** `FFmpeg 9.0.2` (`ffmpeg-kit-next`) · `NDK r30 Clang 21` · `-O3` · `LTO-O3` · `Zero-PLT` · `16 KB ELF`
- **ARM64 SIMD & GPU Color:** Runtime `NEON` · `DotProd` · `I8MM` · `10-bit libx265` (`Main 10` / `hvc1`) · `libass` · `Vulkan` `libplacebo` (`glslang`) · `libzimg`
- **Isolation:** Headless `:encoder` & `:turbo` processes · Full-core affinity · `256 KB` buffered `ffkitsaf:` · `Scudo` tuning
- **Hardware:** `DirectMediaCodec` (`RGBA1010102` / `ABGR2101010` 10-bit EGL · GLSL ES 3.0 BT.2390/BT.1886 & BT.2020→BT.709 8-bit shaders) · `Media3 Transformer` · H.264 BPP limit advisor
- **Offline AI:** `Silero VAD` · `Smart-Turn v3.2` · `Qwen3-ASR 0.6B` (Auto-LID) · `Parakeet Ultra 0.6B` · `Balbal-v2-Manas` · `Hy-MT3-1.8B INT8` (`LiteRT-LM`, `prefill_128` batching)
- **Background:** `mediaProcessing` & `dataSync` foreground services · Parallel `HTTP Range` resume · Sliding `PARTIAL_WAKE_LOCK`
- **UI & Packaging:** `Jetpack Compose` · `120Hz` draw-phase animations · Bilingual (`EN` / `TR`) · R8 `arm64-v8a` · Permanent signed `com.editerya`

---

## Licenses & Open-Source Attribution

Editerya is distributed under **GNU GPL-3.0-or-later** (`SPDX-License-Identifier: GPL-3.0-or-later`) due to bundled GPL encoders (`libx264`, `libx265`). **AI model weights are not bundled in the APK** — they are downloaded optionally on-demand by the user into private app storage and remain governed by their respective upstream licenses. See [LICENSE](LICENSE) and [THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md) for full notices.

| Component | Purpose | License |
| :--- | :--- | :--- |
| **FFmpeg & `ffmpeg-kit-next`** | Core transcoding, muxing, `ffprobe`, `libass`, `libzimg` | LGPL / GPLv3 |
| **`libx264` & `libx265`** | H.264 & 10-bit HEVC software encoders | GPLv2+ |
| **`libplacebo`, `glslang` & `Vulkan-Headers`** | Vulkan GPU HDR→SDR tone-mapping & wide-gamut SDR compression | LGPL-2.1+ / BSD-3 / Apache 2.0 / MIT |
| **AndroidX Media3 & Jetpack Compose** | Hardware Transformer, ExoPlayer, 120Hz UI | Apache 2.0 |
| **Sherpa-ONNX & ONNX Runtime** | On-device ASR & VAD inference runtimes | Apache 2.0 / MIT |
| **Silero VAD & Smart-Turn v3.2** | Voice activity & natural turn segmentation *(optional download)* | MIT / BSD-2 |
| **Parakeet Ultra 0.6B** | English + 24 European languages ASR *(optional download)* | CC BY 4.0 |
| **Qwen3-ASR 0.6B** | Asian & MENA specialist ASR *(optional download)* | Apache 2.0 |
| **Balbal-v2-Manas (Eray Yapağcı)** | Turkish specialist ASR *(optional download)* | **balbal Community License 1.1** *(code: Apache 2.0; base encoder: NVIDIA CC BY 4.0)* |
| **Tencent Hy-MT3-1.8B & LiteRT-LM** | Offline contextual translation (45 curated target languages in-app; 102-language model) *(optional download)* | Apache 2.0 |

> **Balbal-v2-Manas Attribution:** Speech recognition by **balbal-v2-manas (Eray Yapağcı)** — [Powered by balbal](https://github.com/erayyap/balbal). Model weights, tokenizer, and language model are subject to the **balbal Community License 1.1** (free for research, non-commercial use, and qualifying small businesses under USD 1M annual revenue / <25 people / <USD 250k outside funding; larger commercial use requires a separate license). The encoder was initialized from NVIDIA's `stt_en_fastconformer_ctc_large` (**CC BY 4.0**).
