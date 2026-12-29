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

🛡️ **Zero permissions, 100% offline** — No gallery, storage, or account access needed. Every edit, encode, and AI subtitle runs locally with zero cloud uploads, ads, or tracking—optional AI models live in private storage and clean up on uninstall.<br/>
✅ **Exact file sizes, first try** — Nail Discord (`20 MB`), WhatsApp (`100 MB`), Gmail (`25 MB`), or custom limits using adaptive `2-Pass` compression, live bitrate/MB telemetry, auto-stereo clarity downmix, and a smart `BPP` resolution advisor.<br/>
✅ **Zero-copy input & 12 media modes** — Edit 50 GB+ 4K MKVs straight through `SAF` without duplicating files to cache. Covers target-size, `CRF`, lossless/precise trim, remux, audio/video-only, extraction, softsub/hardsub burning, and custom `FFmpeg`.<br/>
✅ **True 10-bit & HDR color** — Keeps original `10-bit` SDR, wide-gamut, and `HDR` tones intact across 4K and downscaled `HEVC` encodes—via both `FFmpeg` and hardware `EGL`—or cleanly `Tone-Maps` HDR to 8-bit SDR.<br/>
✅ **Hardware Turbo & instant preview** — Multi-x `MediaCodec` & `Media3` acceleration with ultrawide support, H.264 quality guardrails, instant `FFmpeg` fallback, and smooth 4K `ExoPlayer` previews even on surround-sound files.<br/>
✅ **Offline AI Subtitles & global typography** — Automatic `Auto-LID` transcription in 37 languages, direct translation of loaded or embedded subs into 45 languages (with per-video history), and 9 bold fonts supporting `RTL` Arabic, CJK, Hindi, and Thai.<br/>
✅ **Raw FFmpeg & FFprobe power** — Run custom multi-step commands and `Filtergraphs` straight on your phone.<br/>
✅ **Cream & Cello editorial UI** — Warm, fluid `120Hz` Jetpack Compose studio with full English & Turkish support.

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
