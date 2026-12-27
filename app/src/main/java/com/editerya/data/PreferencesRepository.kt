package com.editerya.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.editerya.domain.CompletedOutput
import com.editerya.service.OemBackgroundSupport
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.fflabDataStore: DataStore<Preferences> by preferencesDataStore(name = "fflab_prefs")

class PreferencesRepository(private val context: Context) {

    private object Keys {
        val HISTORY_BLOB = stringPreferencesKey("recent_outputs_v1")
        val APP_LAUNCH_CONFIRMED_INSTALL_TIME = longPreferencesKey("app_launch_confirmed_install_time_v2")
        val AI_LINKED_MODEL_URIS = stringPreferencesKey("ai_linked_model_uris_v1")
        val AI_MODEL_FOLDER_TREE_URI = stringPreferencesKey("ai_model_folder_tree_uri_v1")
        val AI_PINNED_SECONDARY_LANG = stringPreferencesKey("ai_pinned_secondary_lang_v1")
    }

    val historyFlow: Flow<List<CompletedOutput>> = context.fflabDataStore.data.map { prefs ->
        val raw = prefs[Keys.HISTORY_BLOB].orEmpty()
        decodeHistory(raw)
    }

    /**
     * Only treats OEM App Launch as approved when explicitly confirmed on THIS exact installation
     * (`firstInstallTime`), preventing cloud backups or stale flags from falsely marking it done.
     */
    val appLaunchConfirmedFlow: Flow<Boolean> = context.fflabDataStore.data.map { prefs ->
        val storedInstallTime = prefs[Keys.APP_LAUNCH_CONFIRMED_INSTALL_TIME] ?: 0L
        storedInstallTime > 0L && storedInstallTime == OemBackgroundSupport.getCurrentInstallTime(context)
    }

    val aiPinnedSecondaryLangFlow: Flow<String?> = context.fflabDataStore.data.map { prefs ->
        prefs[Keys.AI_PINNED_SECONDARY_LANG]?.trim()?.takeIf { it.isNotEmpty() }
    }

    suspend fun setAiPinnedSecondaryLang(code: String) {
        val clean = code.trim().lowercase(java.util.Locale.US)
        if (clean.isEmpty() || clean == "en") return
        context.fflabDataStore.edit { prefs ->
            prefs[Keys.AI_PINNED_SECONDARY_LANG] = clean
        }
    }

    suspend fun clearAiPinnedSecondaryLang() {
        context.fflabDataStore.edit { prefs ->
            prefs.remove(Keys.AI_PINNED_SECONDARY_LANG)
        }
    }

    val aiLinkedModelUrisFlow: Flow<Map<String, String>> = context.fflabDataStore.data.map { prefs ->
        decodeStringMap(prefs[Keys.AI_LINKED_MODEL_URIS].orEmpty())
    }

    suspend fun getAiLinkedModelUris(): Map<String, String> = aiLinkedModelUrisFlow.first()

    suspend fun getAiModelFolderTreeUri(): String? =
        context.fflabDataStore.data.map { it[Keys.AI_MODEL_FOLDER_TREE_URI] }.first()
            ?.takeIf { it.isNotBlank() }

    suspend fun setAiModelFolderTreeUri(treeUri: String?) {
        context.fflabDataStore.edit { prefs ->
            if (treeUri.isNullOrBlank()) {
                prefs.remove(Keys.AI_MODEL_FOLDER_TREE_URI)
            } else {
                prefs[Keys.AI_MODEL_FOLDER_TREE_URI] = treeUri.trim()
            }
        }
    }

    suspend fun putAiLinkedModelUris(entries: Map<String, String>) {
        if (entries.isEmpty()) return
        context.fflabDataStore.edit { prefs ->
            val current = decodeStringMap(prefs[Keys.AI_LINKED_MODEL_URIS].orEmpty()).toMutableMap()
            entries.forEach { (id, uri) ->
                if (id.isNotBlank() && uri.isNotBlank()) {
                    current[id] = uri
                }
            }
            prefs[Keys.AI_LINKED_MODEL_URIS] = encodeStringMap(current)
        }
    }

    suspend fun removeAiLinkedModelUris(modelIds: Collection<String>) {
        if (modelIds.isEmpty()) return
        context.fflabDataStore.edit { prefs ->
            val current = decodeStringMap(prefs[Keys.AI_LINKED_MODEL_URIS].orEmpty()).toMutableMap()
            modelIds.forEach { current.remove(it) }
            if (current.isEmpty()) {
                prefs.remove(Keys.AI_LINKED_MODEL_URIS)
            } else {
                prefs[Keys.AI_LINKED_MODEL_URIS] = encodeStringMap(current)
            }
        }
    }

    suspend fun setAppLaunchConfirmed(confirmed: Boolean) {
        context.fflabDataStore.edit { prefs ->
            if (confirmed) {
                prefs[Keys.APP_LAUNCH_CONFIRMED_INSTALL_TIME] = OemBackgroundSupport.getCurrentInstallTime(context)
            } else {
                prefs.remove(Keys.APP_LAUNCH_CONFIRMED_INSTALL_TIME)
            }
        }
    }

    suspend fun appendHistory(items: List<CompletedOutput>) {
        if (items.isEmpty()) return
        context.fflabDataStore.edit { prefs ->
            val current = decodeHistory(prefs[Keys.HISTORY_BLOB].orEmpty())
            val merged = (items + current).distinctBy { it.id }.take(25)
            prefs[Keys.HISTORY_BLOB] = encodeHistory(merged)
        }
    }

    suspend fun clearHistory() {
        context.fflabDataStore.edit { prefs ->
            prefs.remove(Keys.HISTORY_BLOB)
        }
    }

    private fun encodeHistory(items: List<CompletedOutput>): String {
        return items.joinToString("\n") { item ->
            listOf(
                sanitize(item.id),
                sanitize(item.fileName),
                sanitize(item.displayPath),
                sanitize(item.contentUriString),
                sanitize(item.mimeType),
                item.outputSizeBytes.toString(),
                item.inputSizeBytes.toString(),
                sanitize(item.modeLabel),
                item.timestampMs.toString()
            ).joinToString("\t")
        }
    }

    private fun decodeHistory(raw: String): List<CompletedOutput> {
        if (raw.isBlank()) return emptyList()
        return raw.lineSequence().mapNotNull { line ->
            val p = line.split("\t")
            if (p.size < 9) return@mapNotNull null
            CompletedOutput(
                id = p[0],
                fileName = p[1],
                displayPath = p[2],
                contentUriString = p[3],
                mimeType = p[4],
                outputSizeBytes = p[5].toLongOrNull() ?: 0L,
                inputSizeBytes = p[6].toLongOrNull() ?: 0L,
                modeLabel = p[7],
                timestampMs = p[8].toLongOrNull() ?: 0L
            )
        }.toList()
    }

    private fun encodeStringMap(entries: Map<String, String>): String {
        return entries.entries.joinToString("\n") { (k, v) ->
            "${sanitize(k)}\t${sanitize(v)}"
        }
    }

    private fun decodeStringMap(raw: String): Map<String, String> {
        if (raw.isBlank()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        raw.lineSequence().forEach { line ->
            val idx = line.indexOf('\t')
            if (idx > 0 && idx < line.length - 1) {
                val k = line.substring(0, idx).trim()
                val v = line.substring(idx + 1).trim()
                if (k.isNotEmpty() && v.isNotEmpty()) {
                    out[k] = v
                }
            }
        }
        return out
    }

    private fun sanitize(value: String): String =
        value.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ')
}
