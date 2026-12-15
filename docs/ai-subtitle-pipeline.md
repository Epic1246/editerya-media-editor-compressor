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
- **Script-Aware `prefill_128` Batching & Conditional Overlap Context:** `AiSubtitlePlanner.planHyMt3ExecutionBatches` estimates Hunyuan 120k BPE tokens across Latin, extended Latin, Cyrillic/Arabic/Indic, and CJK scripts (`estimateHyMt3Tokens`) so every batch stays strictly inside LiteRT-LM's fast `prefill_128` ceiling (`<= 122` tokens): 1–4 cues (`<= 280` chars, `<= 6000 ms` gap; literal `|||` cues isolated) for Default / Formal / Street Slang presets, shrinking automatically for dense CJK/Arabic lines and custom instructions (`<= 2` cues for short custom prompts, solo `1`-cue batches above 100 chars). To preserve cross-batch pronoun & clause continuity **without** emitting leak-prone `[Background Information]` prompts, solo trailing cues and mid-sentence batch splits selectively prepend a 1-cue `|||` Delimiters overlap anchor (dropping translated index `0`) whenever the combined prompt still fits inside `prefill_128`.
- **Prompt & Decoding Rules:** Default system prompt is strictly empty (`""`), `prefillPrefaceOnInit = false` (`messages[0] = user`), single-turn fresh conversation per call, greedy decoding (`topK = 1`, `topP = 1.0`, `temperature = 0.0`), `maxNumTokens = 1280`, with a 4-thread CPU backend fallback if GPU/OpenCL initialization fails. Tencent's official `RepetitionPenaltyConfig(1.05f, windowSize = 64)` is engaged selectively on retries if a repetition loop is detected. Selecting `Formal` (`Resmi`) or `Street Slang` (`Argo Açık`) displays its exact English Hy-MT3 style prompt (`presetPromptForStyle`) in the editable prompt field below (`Varsayılan` clears it back to `""`), while `resolveEffectiveStyleAndCustomPrompt` routes unmodified presets directly to Hy-MT3's compact official Style template with zero double-injection.
- **4-Layer Zero-Leak Validation, Circuit Breaker & Stage-3-Only Waiting Card:** `parseHyMt3BatchResponse`, `parseGemmaTranslationResponse`, `isSuspectedPromptOrContextLeak`, and `isSuspectedRepetitionLoop` strip special tokens/thought tags, recover stray leading/trailing `|||` edges safely, and hard-reject raw or translated meta-headers (`[Arka Plan Bilgileri]`, `[Background Information]`, `[Kaynak Metin]`, `[Translation Tasks]`, etc.), prompt/instruction echoes, structural bracket/numbered-task leaks across all 45 target languages, CJK-weighted length bloat, and runaway repetition loops. Single-line fallbacks (`translateSingleClean`) never send `[Background Information]` and never emit unvalidated outputs (falling back cleanly to the ASR utterance if both attempts fail validation). An adaptive circuit breaker switches remaining batches straight to single-line mode after 2 consecutive misses with custom prompts (or 3 in any mode). Stage 3 emits an immediate post-load progress update (`2%`) before Batch 1 finishes, and the concise `%1` / `%2` waiting placeholder card (`AiLiveFeedEmptyCard` / `aiSubFeedWaitingPlaceholder`, reassuring users not to worry if progress pauses at `%1`/`%2` while the translation model loads into GPU memory and explaining that completed translations appear as scrollable cards) is rendered strictly during Stage 3 (`TRANSLATING`) while `previewGroups` is empty.
- **Direct Loaded-Subtitle Translation (`RemoteAiSubtitleService`):** External (`.srt` / `.ass` / `.vtt`) or embedded subtitles already loaded in Subtitle Studio can be translated directly through Stage 3 (`Hy-MT3-1.8B`) without running Stage 1 VAD or Stage 2 ASR. Loaded cues feed into the exact same `planHyMt3ExecutionBatches` `prefill_128` batching, selective 1-cue overlap context anchor, 4-layer zero-leak validator, and adaptive circuit breaker with zero changes to Hy-MT3's optimization parameters.
- **Hardware-Only Accelerator Badges (`ActivePerformanceStamps` in `CpuTopology.kt`):** Performance badges during AI processing report strictly runtime/hardware accelerators (`GPU OpenCL`, `I8MM`, `DotProd`, `NEON`, `INT8 Weights`, `Scudo`, `Zero-Copy SAF`) — plain AI model names (`Silero VAD`, `Silero + Smart-Turn v3`, and translation-phase `ONNX INT8`) are intentionally excluded.

## Private App-Directory Storage & Parallel Downloads (`AiModelManager.kt` & `AiModelDownloadService.kt`)

- None of the 16 model files (`silero_vad.onnx`, `smart-turn-v3.2-cpu.onnx`, `balbal-manas-*`, `parakeet-ultra-*`, `qwen3-asr-*`, `Hy-MT3-1.8B_int8.litertlm`) are bundled in the APK or committed to git.
- All models download directly into **zero-permission private app storage** (`filesDir/ai_models/`, temporary `.part` downloads in `filesDir/ai_models_tmp/`, excluded from Android Auto Backup), giving `:encoder` direct POSIX read access and ensuring Android removes them automatically if the user uninstalls the app.
- **`AiModelDownloadService`** (`foregroundServiceType="dataSync"`, `stopWithTask="false"`) downloads all missing models of the full 16-file offline suite **simultaneously in parallel** (up to 6 concurrent HTTP streams with per-file `HTTP Range` resume, 3-attempt transient retry, sliding `PARTIAL_WAKE_LOCK`, and live notification progress + cancel action).

## Auto Subtitles Studio UX (`AiSubtitleStudioCard.kt`, `ModeConfigScreen.kt` & `SubtitleStudioSection.kt`)

- **Default Target:** Both Turkish and English app locales default output translation to **English** (`TO_ENGLISH`).
- **Pinned Bottom Action Buttons & Separate Loaded-Subtitle Translation:**
  - Inside `ModeConfigScreen`, `AiSubtitleStudioCard` runs with `showInlineActionButtons = false` and delegates primary actions to `AiSubtitlePinnedActionButtons` pinned in the bottom bar immediately above `"İşlemi Başlat"` whenever the Auto-Subtitle studio accordion is expanded (hiding automatically when collapsed).
  - Once any subtitle is loaded (auto-generated, manually picked, or embedded), `"Yüklü Altyazıyı Çevir"` / `"Translate Loaded Subtitle"` (`translateLoadedSubtitle = true`) appears as a **separate** button directly above `"Otomatik Altyazı Oluştur"` / `"Generate Auto Subtitles"` (`translateLoadedSubtitle = false`, or `"Modelleri İndir"` when models are missing), without morphing the main button or dimming the Input Language row.
- **Session-Persisted Non-Overwriting Generated Subtitle Cards (`GeneratedSubtitleSessionCache`):**
  - Every generated or translated subtitle appends as a selectable card directly underneath `"Dosya Seç"` / `"Select File"` inside `"Altyazı Kaynağı"` (`"Subtitle Source"`) without overwriting earlier runs (disambiguating repeated filenames as `(2)`, `(3)`, etc.).
  - Entries stay cached in process memory across Back navigation and re-entry into Subtitle Studio until the selected video source URI changes or the app process is terminated.
  - The `"Auto-Added"` / `"Otomatik Eklendi"` status pill sits cleanly to the right of the `"Subtitle Source"` / `"Altyazı Kaynağı"` header, while the `"Save Subtitle"` / `"Altyazıyı Kaydet"` button sits directly beside `"Select File"` / `"Dosya Seç"`.
- **Unified No-Translation & Pinned 2nd Language Chips:**
  - **Input row (TR & EN):** `Auto` | `English` | `<Pinned 2nd Lang + inline edit icon>` | `Other ▾`.
  - **Output row (TR & EN):** `No Translation` (`Çeviri Yok`, always full opacity when active while translation targets gently dim via draw-phase `graphicsLayer`) | `English` | `<Pinned 2nd Lang + inline edit icon>` | `Other ▾`.
  - Before the user customizes the 2nd quick language, Turkish UI defaults to **Turkish (`tr`)** and English UI defaults to **German (`de`)**; once customized via the inline edit icon, the selection persists across restarts in `PreferencesRepository` (`ai_pinned_secondary_lang_v1`).
