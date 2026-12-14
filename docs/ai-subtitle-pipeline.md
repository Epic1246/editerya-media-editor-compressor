# Offline AI Subtitle & Translation Pipeline

## Pipeline Overview

Offline speech-to-subtitle generation and translation execute inside the isolated `:encoder` process (`RemoteAiSubtitleService`, `android:process=":encoder"`), sharing full CPU core access and keeping large ONNX/LiteRT allocations completely out of the UI process heap.

### Stage 1 — Audio Extraction & Speech Segmentation
- Extracts 16 kHz mono PCM from the selected media via zero-copy `ffkitsaf:`.
- Segments speech regions using **`silero_vad.onnx`** and turn-boundary detection via **`smart-turn-v3.2-cpu.onnx`** (`onnxruntime-android`).

### Stage 2 — 3-Specialist ASR Routing (`Sherpa-ONNX v2.0.3`)
`AiSubtitlePlanner` selects the optimal local ASR specialist based on the chosen spoken language (`AiLanguageCatalog`, 37 spoken / 45 target languages), presented in the workflow diagram top-to-bottom as:
1. **European Multilingual Specialist:** `parakeet-ultra-*` (`Parakeet Ultra 0.6B TDT INT8` · EN + 24 EU)
2. **Asian & MENA Specialist:** `qwen3-asr-*` (`Qwen3-ASR 0.6B INT8` · 11 languages, using in-RAM PCM slicing)
3. **Turkish Specialist:** `balbal-manas-*` (`Balbal-v2-Manas` · 40 ms CTC)

After ASR completes, the ONNX recognizer is explicitly released before loading the translation model so peak RAM stays well within mobile memory budgets.

### Stage 3 — On-Device Translation (`Hy-MT3-1.8B_int8.litertlm`)
- Powered by **LiteRT-LM** (`Hy-MT3-1.8B_int8.litertlm`), targeting `prefill_128` / `prefill_1024` signatures (greedy non-thinking translation model — no `<think>` chain-of-thought phase).
- **Prompt-Aware Batching:** `AiSubtitlePlanner.planHyMt3TranslationBatchesForPrompt` packs 1–4 consecutive subtitle cues (`<= 280` chars, `<= 6000 ms` gap; lines containing `|||` are isolated) for Default / Formal / Street Slang presets, and dynamically shrinks batches (`<= 2` cues for short custom instructions, solo `1`-cue batches when custom instructions exceed 100 chars) so prompts stay inside LiteRT-LM's fast `prefill_128` bucket instead of spilling into the ~8×-slower `prefill_1024` signature.
- **Prompt & Decoding Rules:** Default system prompt is strictly empty (`""`), `prefillPrefaceOnInit = false` (`messages[0] = user`), greedy decoding (`topK = 1`, `temperature = 0.0`), `maxNumTokens = 1536`, with a 4-thread CPU backend fallback if GPU/OpenCL initialization fails. Selecting `Formal` (`Resmi`) or `Street Slang` (`Argo Açık`) displays its exact English Hy-MT3 style prompt (`presetPromptForStyle`) in the editable prompt field below (`Varsayılan` clears it back to `""`), while `resolveEffectiveStyleAndCustomPrompt` routes unmodified presets directly to Hy-MT3's compact official Style template with zero double-injection.
- **Validation, Circuit Breaker & Smooth Stage 3 Feedback:** `parseHyMt3BatchResponse` verifies delimiter count, empty/noise lines, prompt echo, and length inflation; any mismatch falls back cleanly to single-line contextual translation with per-line progress updates, and an adaptive circuit breaker switches remaining custom-prompt batches straight to single-line mode after 2 consecutive delimiter mismatches. Stage 3 emits an immediate post-load progress update (`2%`) before Batch 1 finishes, paired with a reassuring `%1` loading explanation in the waiting placeholder.

## Private App-Directory Storage & Parallel Downloads (`AiModelManager.kt` & `AiModelDownloadService.kt`)

- None of the 16 model files (`silero_vad.onnx`, `smart-turn-v3.2-cpu.onnx`, `balbal-manas-*`, `parakeet-ultra-*`, `qwen3-asr-*`, `Hy-MT3-1.8B_int8.litertlm`) are bundled in the APK or committed to git.
- All models download directly into **zero-permission private app storage** (`filesDir/ai_models/`, excluded from Android Auto Backup), giving `:encoder` direct POSIX read access and ensuring Android removes them automatically if the user uninstalls the app.
- **`AiModelDownloadService`** (`foregroundServiceType="dataSync"`, `stopWithTask="false"`) downloads all missing models of the full 16-file offline suite **simultaneously in parallel** (up to 6 concurrent HTTP streams with per-file `HTTP Range` resume, 3-attempt transient retry, sliding `PARTIAL_WAKE_LOCK`, and live notification progress + cancel action).

## Auto Subtitles Studio UX (`AiSubtitleStudioCard.kt`)

- **Default Target:** Both Turkish and English app locales default output translation to **English** (`TO_ENGLISH`).
- **Unified No-Translation & Pinned 2nd Language Chips:**
  - **Input row (TR & EN):** `Auto` | `English` | `<Pinned 2nd Lang + inline edit icon>` | `Other ▾`.
  - **Output row (TR & EN):** `No Translation` (`Çeviri Yok`, always full opacity when active while translation targets gently dim via draw-phase `graphicsLayer`) | `English` | `<Pinned 2nd Lang + inline edit icon>` | `Other ▾`.
  - Before the user customizes the 2nd quick language, Turkish UI defaults to **Turkish (`tr`)** and English UI defaults to **German (`de`)**; once customized via the inline edit icon, the selection persists across restarts in `PreferencesRepository` (`ai_pinned_secondary_lang_v1`).
