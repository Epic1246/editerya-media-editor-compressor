package com.editerya.domain

import java.util.Locale

data class AiSupportedLanguage(
    val code: String,
    val englishName: String,
    val turkishName: String,
    /** Non-null when this language is natively supported as a spoken input by our 3 ASR engines. */
    val asrEngine: AiAsrEngine? = null
) {
    fun localizedName(isTurkish: Boolean): String = if (isTurkish) turkishName else englishName
}

/**
 * Curated language catalog strictly matching our 3 specialist ASR engines + Hy-MT3-1.8B:
 * - **Spoken Input ([sourceLanguages], 37 languages):**
 *   - Turkish (`tr`) -> `erayyapagci/balbal-v2-manas`
 *   - English (`en`) + 24 European languages -> `moondream/parakeet-ultra` (CC BY 4.0)
 *   - 11 Asian & MENA languages (`ja`, `ko`, `zh`, `yue`, `th`, `vi`, `id`, `ms`, `hi`, `ar`, `fa`) -> `Qwen3-ASR-0.6B`
 * - **Translation Output ([allLanguages], 45 high-quality Hy-MT3-1.8B targets):**
 *   All 37 input languages + 8 major Hy-MT3-1.8B target languages (`az`, `kk`, `uz`, `ka`, `he`, `no`, `sr`, `ur`).
 */
object AiLanguageCatalog {

    val allLanguages: List<AiSupportedLanguage> = listOf(
        // Quick primary pair
        AiSupportedLanguage("en", "English", "İngilizce", AiAsrEngine.PARAKEET_ULTRA),
        AiSupportedLanguage("tr", "Turkish", "Türkçe", AiAsrEngine.BALBAL_MANAS_TR),

        // Major European languages (moondream/parakeet-ultra · 24 languages)
        AiSupportedLanguage("de", "German", "Almanca", AiAsrEngine.PARAKEET_ULTRA),
        AiSupportedLanguage("fr", "French", "Fransızca", AiAsrEngine.PARAKEET_ULTRA),
        AiSupportedLanguage("es", "Spanish", "İspanyolca", AiAsrEngine.PARAKEET_ULTRA),
        AiSupportedLanguage("it", "Italian", "İtalyanca", AiAsrEngine.PARAKEET_ULTRA),
        AiSupportedLanguage("pt", "Portuguese", "Portekizce", AiAsrEngine.PARAKEET_ULTRA),
        AiSupportedLanguage("ru", "Russian", "Rusça", AiAsrEngine.PARAKEET_ULTRA),
        AiSupportedLanguage("nl", "Dutch", "Felemenkçe", AiAsrEngine.PARAKEET_ULTRA),
        AiSupportedLanguage("pl", "Polish", "Lehçe", AiAsrEngine.PARAKEET_ULTRA),
        AiSupportedLanguage("uk", "Ukrainian", "Ukraynaca", AiAsrEngine.PARAKEET_ULTRA),
        AiSupportedLanguage("el", "Greek", "Yunanca", AiAsrEngine.PARAKEET_ULTRA),
        AiSupportedLanguage("sv", "Swedish", "İsveççe", AiAsrEngine.PARAKEET_ULTRA),
        AiSupportedLanguage("da", "Danish", "Danca", AiAsrEngine.PARAKEET_ULTRA),
        AiSupportedLanguage("fi", "Finnish", "Fince", AiAsrEngine.PARAKEET_ULTRA),
        AiSupportedLanguage("cs", "Czech", "Çekçe", AiAsrEngine.PARAKEET_ULTRA),
        AiSupportedLanguage("sk", "Slovak", "Slovakça", AiAsrEngine.PARAKEET_ULTRA),
        AiSupportedLanguage("hu", "Hungarian", "Macarca", AiAsrEngine.PARAKEET_ULTRA),
        AiSupportedLanguage("ro", "Romanian", "Rumence", AiAsrEngine.PARAKEET_ULTRA),
        AiSupportedLanguage("bg", "Bulgarian", "Bulgarca", AiAsrEngine.PARAKEET_ULTRA),
        AiSupportedLanguage("hr", "Croatian", "Hırvatça", AiAsrEngine.PARAKEET_ULTRA),
        AiSupportedLanguage("sl", "Slovenian", "Slovence", AiAsrEngine.PARAKEET_ULTRA),
        AiSupportedLanguage("lt", "Lithuanian", "Litvanca", AiAsrEngine.PARAKEET_ULTRA),
        AiSupportedLanguage("lv", "Latvian", "Letonca", AiAsrEngine.PARAKEET_ULTRA),
        AiSupportedLanguage("et", "Estonian", "Estonca", AiAsrEngine.PARAKEET_ULTRA),
        AiSupportedLanguage("mt", "Maltese", "Maltaca", AiAsrEngine.PARAKEET_ULTRA),

        // Asian & MENA languages (Qwen3-ASR-0.6B · 11 languages)
        AiSupportedLanguage("ja", "Japanese", "Japonca", AiAsrEngine.QWEN3_ASR),
        AiSupportedLanguage("ko", "Korean", "Korece", AiAsrEngine.QWEN3_ASR),
        AiSupportedLanguage("zh", "Chinese", "Çince (Mandarin)", AiAsrEngine.QWEN3_ASR),
        AiSupportedLanguage("yue", "Cantonese", "Kantonca", AiAsrEngine.QWEN3_ASR),
        AiSupportedLanguage("ar", "Arabic", "Arapça", AiAsrEngine.QWEN3_ASR),
        AiSupportedLanguage("fa", "Persian", "Farsça", AiAsrEngine.QWEN3_ASR),
        AiSupportedLanguage("hi", "Hindi", "Hintçe", AiAsrEngine.QWEN3_ASR),
        AiSupportedLanguage("id", "Indonesian", "Endonezce", AiAsrEngine.QWEN3_ASR),
        AiSupportedLanguage("ms", "Malay", "Malayca", AiAsrEngine.QWEN3_ASR),
        AiSupportedLanguage("vi", "Vietnamese", "Vietnamca", AiAsrEngine.QWEN3_ASR),
        AiSupportedLanguage("th", "Thai", "Tayca", AiAsrEngine.QWEN3_ASR),

        // Additional high-quality Hy-MT3-1.8B translation output targets (output picker only)
        AiSupportedLanguage("az", "Azerbaijani", "Azerbaycanca", null),
        AiSupportedLanguage("no", "Norwegian", "Norveççe", null),
        AiSupportedLanguage("he", "Hebrew", "İbranice", null),
        AiSupportedLanguage("sr", "Serbian", "Sırpça", null),
        AiSupportedLanguage("kk", "Kazakh", "Kazakça", null),
        AiSupportedLanguage("uz", "Uzbek", "Özbekçe", null),
        AiSupportedLanguage("ka", "Georgian", "Gürcüce", null),
        AiSupportedLanguage("ur", "Urdu", "Urduca", null)
    )

    private val byLowerCode: Map<String, AiSupportedLanguage> =
        allLanguages.associateBy { it.code.lowercase(Locale.US) }

    /** Exact 37 spoken input languages supported by Balbal-v2-Manas + Parakeet Ultra + Qwen3-ASR. */
    val sourceLanguages: List<AiSupportedLanguage> =
        allLanguages.filter { it.asrEngine != null }

    /** Spoken input languages shown inside "Diğer" picker (excludes EN & TR quick buttons -> 35 languages). */
    val otherSourceLanguages: List<AiSupportedLanguage> =
        sourceLanguages.filter { it.code != "en" && it.code != "tr" }

    /** Translation output languages shown inside "Diğer" picker (excludes EN & TR quick buttons -> 43 languages). */
    val otherTargetLanguages: List<AiSupportedLanguage> =
        allLanguages.filter { it.code != "en" && it.code != "tr" }

    /** Backward-compatible alias for target languages excluding EN & TR. */
    val otherLanguages: List<AiSupportedLanguage> = otherTargetLanguages

    fun findByCode(code: String?): AiSupportedLanguage? {
        if (code.isNullOrBlank()) return null
        val norm = code.trim().lowercase(Locale.US)
        return byLowerCode[norm]
            ?: when (norm) {
                "nb", "nn" -> byLowerCode["no"]
                "iw" -> byLowerCode["he"]
                "zh-cn", "zh-hans", "zh-tw", "zh-hk", "zh-hant", "zh-tr" -> byLowerCode["zh"]
                else -> null
            }
    }

    fun englishNameFor(code: String): String =
        findByCode(code)?.englishName ?: code.trim().uppercase(Locale.US)

    fun asrEngineForCode(code: String?): AiAsrEngine =
        findByCode(code)?.asrEngine ?: AiAsrEngine.PARAKEET_ULTRA

    fun filterSourceLanguages(
        query: String,
        isTurkish: Boolean,
        includeQuickLanguages: Boolean = false
    ): List<AiSupportedLanguage> = filterLanguages(
        query = query,
        isTurkish = isTurkish,
        candidates = if (includeQuickLanguages) sourceLanguages else otherSourceLanguages
    )

    fun filterTargetLanguages(
        query: String,
        isTurkish: Boolean,
        includeQuickLanguages: Boolean = false
    ): List<AiSupportedLanguage> = filterLanguages(
        query = query,
        isTurkish = isTurkish,
        candidates = if (includeQuickLanguages) allLanguages else otherTargetLanguages
    )

    fun filterLanguagesExcluding(
        query: String,
        isTurkish: Boolean,
        isTarget: Boolean,
        excludeCodes: Set<String>
    ): List<AiSupportedLanguage> {
        val normExcluded = excludeCodes.map { it.trim().lowercase(Locale.US) }.toSet()
        val base = (if (isTarget) allLanguages else sourceLanguages)
            .filterNot { it.code.lowercase(Locale.US) in normExcluded }
        return filterLanguages(query = query, isTurkish = isTurkish, candidates = base)
    }

    /**
     * Resolves the default 2nd quick language before the user explicitly pins a custom one:
     * Turkish (`"tr"`) when the app UI is Turkish, German (`"de"`) when the app UI is English.
     */
    fun defaultSecondaryQuickCode(isTurkish: Boolean): String = if (isTurkish) "tr" else "de"

    fun filterLanguages(
        query: String,
        isTurkish: Boolean,
        candidates: List<AiSupportedLanguage> = otherTargetLanguages
    ): List<AiSupportedLanguage> {
        val q = query.trim().lowercase(if (isTurkish) Locale("tr", "TR") else Locale.US)
        if (q.isEmpty()) return candidates
        return candidates.filter { lang ->
            lang.turkishName.lowercase(Locale("tr", "TR")).contains(q) ||
                lang.englishName.lowercase(Locale.US).contains(q) ||
                lang.code.lowercase(Locale.US).contains(q)
        }
    }
}
