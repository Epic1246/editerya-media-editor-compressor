# Third-Party Licenses & Attribution

Editerya Media Studio builds on the work of the open-source media, speech, and machine-learning communities:

## Media & Video Processing
- **FFmpeg** (`https://ffmpeg.org`) — GPLv3 (compiled with GPL components)
- **arthenica/ffmpeg-kit-next** (`https://github.com/arthenica/ffmpeg-kit-next`) — LGPLv3 / GPLv3
- **x264** (`https://www.videolan.org/developers/x264.html`) — GPLv2+
- **x265** (`https://www.videolan.org/developers/x265.html`) — GPLv2+
- **libass** (`https://github.com/libass/libass`) — ISC License
- **zimg (`libzimg`)** (`https://github.com/sekrit-twc/zimg`) — WTFPL
- **libplacebo (`v7.360.1`)** (`https://github.com/haasn/libplacebo`) — LGPL-2.1-or-later
- **glslang (`15.4.0`)** (`https://github.com/KhronosGroup/glslang`) — BSD-3-Clause / Apache License 2.0
- **Vulkan-Headers** (`https://github.com/KhronosGroup/Vulkan-Headers`) — Apache License 2.0 / MIT License
- **LAME (`libmp3lame`)** — LGPLv2+

## Android & UI
- **AndroidX, Jetpack Compose & Material 3** — Apache License 2.0
- **AndroidX Media3 (Transformer & ExoPlayer)** — Apache License 2.0
- **Kotlin & Kotlinx Coroutines** — Apache License 2.0
- **Fonts:** Roboto (Apache 2.0), Ubuntu (Ubuntu Font License 1.0), Montserrat, PT Serif, Poppins, Barlow Condensed, IBM Plex Sans Arabic, Kanit, IBM Plex Mono, Playfair Display, Space Grotesk, Plus Jakarta Sans, JetBrains Mono — SIL Open Font License 1.1

## Offline Speech & Translation

> **Note on Optional AI Model Downloads:** Editerya does **not** bundle any AI model weights inside the GPL-3.0 APK. The inference runtimes (`Sherpa-ONNX`, `ONNX Runtime`, `LiteRT-LM`) are linked open-source libraries, while the model weight files listed below are downloaded optionally on-demand by the user into private app storage and remain governed by their respective upstream licenses.

- **Sherpa-ONNX** (`https://github.com/k2-fsa/sherpa-onnx`) — Apache License 2.0
- **ONNX Runtime** (`https://github.com/microsoft/onnxruntime`) — MIT License
- **Google LiteRT-LM** (`https://github.com/google-ai-edge/LiteRT-LM`) — Apache License 2.0
- **Silero VAD** (`https://github.com/snakers4/silero-vad`) — MIT License (optional user download)
- **Pipecat Smart-Turn v3.2** (`https://github.com/pipecat-ai/smart-turn`) — BSD-2-Clause License (optional user download)
- **Parakeet Ultra 0.6B (`moondream/parakeet-ultra`)** — CC BY 4.0 (optional user download)
- **Qwen3-ASR 0.6B** — Apache License 2.0 (optional user download)
- **Balbal-v2-Manas (`erayyapagci/balbal-v2-manas`)** — **balbal Community License 1.1** (model weights, tokenizer, and language model — optional user download; training/inference code at `https://github.com/erayyap/balbal` is **Apache License 2.0**):
  - **License summary:** Free for research, any non-commercial use (personal, educational, evaluation), and qualifying small businesses (under USD 1M annual revenue, fewer than 25 people, and under USD 250k outside funding). Larger commercial deployments require a separate commercial license from the model author.
  - **Attribution:** Speech recognition by balbal-v2-manas (Eray Yapağcı) — [Powered by balbal](https://github.com/erayyap/balbal).
  - **Base model notice:** The encoder was initialized from NVIDIA's `stt_en_fastconformer_ctc_large` (**CC BY 4.0**).
- **Tencent Hy-MT3-1.8B (`tencent/Hy-MT3-1.8B` / `litert-community/Hy-MT3-1.8B`)** — Apache License 2.0 (102-language model, 45 curated target languages exposed in-app; optional user download)
