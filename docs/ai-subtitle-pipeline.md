# Offline AI Subtitle & Translation Pipeline

## Pipeline Overview

Offline speech-to-subtitle generation and translation execute inside the isolated `:encoder` process (`RemoteAiSubtitleService`, `android:process=":encoder"`), sharing full CPU core access and keeping large ONNX/LiteRT allocations completely out of the UI process heap.

### Stage 1 — Audio Extraction & Speech Segmentation
- Extracts 16 kHz mono PCM from the selected media via zero-copy `ffkitsaf:`.
- Segments speech regions using **`silero_vad.onnx`** and turn-boundary detection via **`smart-turn-v3.2-cpu.onnx`** (`onnxruntime-android`).

### Stage 2 — 3-Specialist ASR Routing & Multi-Window Auto-LID (`Sherpa-ONNX v2.0.3`)
`AiSubtitlePlanner` selects the optimal local ASR specialist based on the chosen spoken language (`AiLanguageCatalog`, 37 spoken / 45 target languages), presented in the workflow diagram top-to-bottom as:
1. **European Multilingual Specialist:** `parakeet-ultra-*` (`Parakeet Ultra 0.6B TDT INT8` · EN + 24 EU)
2. **Asian & MENA Specialist:** `qwen3-asr-*` (`Qwen3-ASR 0.6B INT8` · 11 languages, using in-RAM PCM slicing)
3. **Turkish Specialist:** `balbal-manas-*` (`Balbal-v2-Manas` · 40 ms CTC)

- **Multi-Window Auto-LID & Qwen3-First Auto-ASR:** When `Auto` spoken language is selected, stratified multi-window speech probes run through `Qwen3-ASR 0.6B` first to detect the dominant language reliably across the full timeline before routing to the highest-accuracy specialist (`Balbal-v2-Manas` for Turkish, `Parakeet Ultra 0.6B` for European languages, or keeping `Qwen3-ASR 0.6B` for Asian/MENA speech).
- **Direct Subtitle Translation (Skip Stage 1/2):** When the user has already loaded an external `.srt`/`.ass`/`.vtt` or extracted an embedded subtitle track, Editerya can translate those cues directly through Stage 3 (`Hy-MT3`) without re-running VAD or ASR.

After ASR completes, the ONNX recognizer is explicitly released before loading the translation model so peak RAM stays well within mobile memory budgets.

### Stage 3 — On-Device Translation (`Hy-MT3-1.8B_int8.litertlm`)
- Powered by **LiteRT-LM** (`Hy-MT3-1.8B_int8.litertlm`), targeting `prefill_128` / `prefill_1024` signatures.
- **Script-Aware `prefill_128` Batching:** `AiSubtitlePlanner.planHyMt3TranslationBatches` packs consecutive subtitle cues within script-aware token/character budgets (`<= 6000 ms` gap; lines containing `|||` isolated) with selective 1-cue overlap anchoring so each batch fits a single `prefill_128` pass cleanly.
- **Prompt, Style Sync & Decoding Rules:** Default system prompt is strictly empty (`""`), `prefillPrefaceOnInit = false` (`messages[0] = user`), AI style presets synchronize cleanly with the prompt template, greedy decoding (`topK = 1`, `temperature = 0.0`), `maxNumTokens = 1536`, with a 4-thread CPU backend fallback if GPU/OpenCL initialization fails.
- **Validation, Prompt-Leak & Repetition-Loop Guards:** `parseHyMt3BatchResponse` verifies delimiter count, empty/noise lines, multilingual prompt-echo/leakage, repetition loops, and length inflation; any mismatch falls back cleanly to single-line contextual translation with leak stripping.
- **UI Telemetry & Stage 3 GPU Loading Card:** Progress deltas are batched per completed group (never per token) to avoid Binder IPC and Compose recomposition churn. While Stage 3 initializes `Hy-MT3` into GPU memory, a Stage-3-only informational waiting card reassures the user so initialization never appears stuck at 1%.

## Private App-Directory Storage & Parallel Downloads (`AiModelManager.kt` & `AiModelDownloadService.kt`)

- None of the 16 model files (`silero_vad.onnx`, `smart-turn-v3.2-cpu.onnx`, `balbal-manas-*`, `parakeet-ultra-*`, `qwen3-asr-*`, `Hy-MT3-1.8B_int8.litertlm`) are bundled in the APK or committed to git.
- All models download directly into **zero-permission private app storage** (`filesDir/ai_models/`, excluded from Android Auto Backup), giving `:encoder` direct POSIX read access and ensuring Android removes them automatically if the user uninstalls the app.
- **`AiModelDownloadService`** (`foregroundServiceType="dataSync"`, `stopWithTask="false"`) downloads all missing models of the full 16-file offline suite **simultaneously in parallel** (up to 6 concurrent HTTP streams with per-file `HTTP Range` resume, 3-attempt transient retry, sliding `PARTIAL_WAKE_LOCK`, and live notification progress + cancel action). Starting a download automatically scrolls the studio card to the live download progress bar.

## Auto Subtitles Studio UX (`AiSubtitleStudioCard.kt` & `SubtitleStudioSection.kt`)

- **Default Target:** Both Turkish and English app locales default output translation to **English** (`TO_ENGLISH`).
- **Unified No-Translation & Pinned 2nd Language Chips:**
  - **Input row (TR & EN):** `Auto` | `English` | `<Pinned 2nd Lang + inline edit icon>` | `Other ▾`.
  - **Output row (TR & EN):** `No Translation` (`Çeviri Yok`, always full opacity when active while translation targets gently dim via draw-phase `graphicsLayer`) | `English` | `<Pinned 2nd Lang + inline edit icon>` | `Other ▾`.
  - Before the user customizes the 2nd quick language, Turkish UI defaults to **Turkish (`tr`)** and English UI defaults to **German (`de`)**; once customized via the inline edit icon, the selection persists across restarts in `PreferencesRepository` (`ai_pinned_secondary_lang_v1`).
- **Session History, Ribbon Timestamps & Pinned Actions:**
  - `GeneratedSubtitleSessionCache` stores per-video generated/translated subtitle tracks in memory so users can switch back and forth between prior runs without re-generating.
  - Subtitle Studio features a 120Hz draw-phase ribbon timestamp ruler, pinned AI subtitle action buttons above Start Encode, and a Start Encode guard preventing accidental launch before a subtitle track is loaded.
