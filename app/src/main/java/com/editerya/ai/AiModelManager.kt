package com.editerya.ai

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.provider.MediaStore
import com.editerya.domain.AiModelDownloadState
import com.editerya.domain.AiModelSpec
import com.editerya.domain.AiSubtitleStack
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

sealed interface AiResolvedModel {
    data class FilePath(val path: String) : AiResolvedModel
    data class ContentUri(val uriString: String) : AiResolvedModel

    val isContentUri: Boolean
        get() = this is ContentUri

    val rawLocation: String
        get() = when (this) {
            is FilePath -> path
            is ContentUri -> uriString
        }
}

/**
 * Zero-permission, app-private AI model storage & parallel HTTP-Range resumable downloader.
 *
 * Storage architecture:
 * - Active resumable `.part` files live inside `filesDir/ai_models_tmp/`.
 * - Completed models live inside `filesDir/ai_models/<fileName>` (100% private app storage:
 *   zero storage permissions on API 24–36, direct POSIX reads from `:encoder`, and automatically
 *   deleted by Android whenever the user uninstalls the app).
 * - All missing models of the offline suite download concurrently in parallel with per-file
 *   HTTP Range resume and automatic retry on transient network drops.
 */
object AiModelManager {

    const val PUBLIC_MODELS_SUBFOLDER = "Editerya/AI Models"
    const val PUBLIC_MODELS_DISPLAY_PATH = "Download/Editerya/AI Models"

    private const val PRIVATE_MODELS_DIR_NAME = "ai_models"
    private const val TEMP_DOWNLOAD_DIR_NAME = "ai_models_tmp"
    private const val CONNECT_TIMEOUT_MS = 20_000
    private const val READ_TIMEOUT_MS = 30_000
    private const val BUFFER_BYTES = 128 * 1024
    private const val MAX_REDIRECTS = 8
    private const val MAX_PARALLEL_DOWNLOADS = 6

    private val MEDIASTORE_DEDUP_SUFFIX_REGEX = Regex("""\s*\(\d+\)$""")
    private val QUIRK_EXT_SUFFIXES = listOf(
        ".litertlm.bin",
        ".litertlm.zip",
        ".litertlm.octet-stream",
        ".onnx.data.bin",
        ".onnx.data.octet-stream",
        ".onnx.bin",
        ".onnx.zip",
        ".onnx.octet-stream",
        ".json.txt",
        ".json.bin",
        ".txt.bin"
    )

    fun modelsDir(context: Context): File {
        val dir = File(context.applicationContext.filesDir, PRIVATE_MODELS_DIR_NAME)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun legacyModelsDir(context: Context): File = modelsDir(context)

    private fun tempDownloadDir(context: Context): File {
        val dir = File(context.applicationContext.filesDir, TEMP_DOWNLOAD_DIR_NAME)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun modelFile(context: Context, spec: AiModelSpec): File =
        File(modelsDir(context), spec.fileName)

    fun legacyModelFile(context: Context, spec: AiModelSpec): File = modelFile(context, spec)

    fun partFile(context: Context, spec: AiModelSpec): File =
        File(tempDownloadDir(context), "${spec.fileName}.part")

    private fun minValidBytes(spec: AiModelSpec): Long = (spec.expectedBytes * 92L) / 100L

    private val MODEL_CANONICAL_LOOKUP: Map<String, AiModelSpec> = buildMap {
        for (spec in AiModelSpec.entries) {
            val lower = spec.fileName.lowercase(Locale.US)
            put(lower, spec)
            put(lower.replace('_', '-'), spec)
            put(lower.replace('-', '_'), spec)
        }
        put("model-plain.onnx", AiModelSpec.BALBAL_MANAS_MODEL)
        put("model-plain.onnx.data", AiModelSpec.BALBAL_MANAS_DATA)
        put("conv-frontend.onnx", AiModelSpec.QWEN3_ASR_CONV_FRONTEND)
        put("conv_frontend.onnx", AiModelSpec.QWEN3_ASR_CONV_FRONTEND)
        put("merges.txt", AiModelSpec.QWEN3_ASR_MERGES)
        put("tokenizer-config.json", AiModelSpec.QWEN3_ASR_TOKENIZER_CONFIG)
        put("tokenizer_config.json", AiModelSpec.QWEN3_ASR_TOKENIZER_CONFIG)
        put("vocab.json", AiModelSpec.QWEN3_ASR_VOCAB)
    }

    fun matchModelSpecByFileName(rawFileName: String): AiModelSpec? {
        val leaf = rawFileName
            .trim()
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .trim()
        if (leaf.isEmpty()) return null

        fun lookup(candidate: String): AiModelSpec? =
            MODEL_CANONICAL_LOOKUP[candidate]
                ?: MODEL_CANONICAL_LOOKUP[candidate.replace('_', '-')]

        var normalized = leaf.lowercase(Locale.US)
        lookup(normalized)?.let { return it }

        repeat(3) {
            normalized = normalized.replace(MEDIASTORE_DEDUP_SUFFIX_REGEX, "").trim()
            for (quirk in QUIRK_EXT_SUFFIXES) {
                if (normalized.endsWith(quirk)) {
                    val lastDot = normalized.lastIndexOf('.')
                    if (lastDot > 0) normalized = normalized.substring(0, lastDot)
                    break
                }
            }
            lookup(normalized)?.let { return it }
        }

        val dotIdx = normalized.lastIndexOf('.')
        if (dotIdx > 0) {
            val ext = normalized.substring(dotIdx)
            val stem = normalized.substring(0, dotIdx)
                .replace(MEDIASTORE_DEDUP_SUFFIX_REGEX, "")
                .trim()
            val collapsed = "$stem$ext"
            lookup(collapsed)?.let { return it }

            val secondDot = stem.lastIndexOf('.')
            if (secondDot > 0) {
                val innerExt = stem.substring(secondDot)
                val innerStem = stem.substring(0, secondDot)
                    .replace(MEDIASTORE_DEDUP_SUFFIX_REGEX, "")
                    .trim()
                lookup("$innerStem$innerExt$ext")?.let { return it }
            }
        }

        val dashNorm = normalized.replace('_', '-')
        if (dashNorm.contains("hy-mt3-1.8b") && dashNorm.contains(".litertlm")) {
            return AiModelSpec.HY_MT3_1_8B_LITERTLM
        }
        if (dashNorm.contains("silero") && dashNorm.contains("vad") && dashNorm.endsWith(".onnx")) {
            return AiModelSpec.SILERO_VAD
        }
        if (dashNorm.contains("smart-turn") && dashNorm.endsWith(".onnx")) {
            return AiModelSpec.SMART_TURN_V3
        }
        return null
    }

    @Suppress("DEPRECATION")
    fun resolveDirectlyReadablePosixPath(context: Context, uri: Uri): String? {
        if ("file".equals(uri.scheme, ignoreCase = true)) {
            return uri.path?.takeIf { File(it).let { f -> f.isFile && f.canRead() } }
        }
        return runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(MediaStore.MediaColumns.DATA),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)
                    val path = if (idx >= 0) cursor.getString(idx) else null
                    if (!path.isNullOrBlank()) {
                        val f = File(path)
                        if (f.isFile && f.canRead()) path else null
                    } else null
                } else null
            }
        }.getOrNull()
    }

    /**
     * Resolves all installed models stored inside private app storage (`filesDir/ai_models/`).
     */
    fun resolveAllModels(
        context: Context,
        linkedUris: Map<String, String> = emptyMap(),
        savedFolderTreeUri: String? = null
    ): Map<AiModelSpec, AiResolvedModel> {
        val resolved = LinkedHashMap<AiModelSpec, AiResolvedModel>(AiModelSpec.entries.size)
        for (spec in AiModelSpec.entries) {
            val file = modelFile(context, spec)
            if (file.isFile && file.length() >= minValidBytes(spec)) {
                resolved[spec] = AiResolvedModel.FilePath(file.absolutePath)
            }
        }
        return resolved
    }

    fun resolveModel(
        context: Context,
        spec: AiModelSpec,
        linkedUris: Map<String, String> = emptyMap(),
        savedFolderTreeUri: String? = null
    ): AiResolvedModel? {
        val file = modelFile(context, spec)
        if (file.isFile && file.length() >= minValidBytes(spec)) {
            return AiResolvedModel.FilePath(file.absolutePath)
        }
        return null
    }

    fun isModelInstalled(
        context: Context,
        spec: AiModelSpec,
        linkedUris: Map<String, String> = emptyMap(),
        savedFolderTreeUri: String? = null
    ): Boolean = resolveModel(context, spec) != null

    fun installedModelIds(
        context: Context,
        linkedUris: Map<String, String> = emptyMap(),
        savedFolderTreeUri: String? = null
    ): Set<String> = resolveAllModels(context)
        .keys
        .map { it.id }
        .toSet()

    /**
     * Returns ALL missing models across the complete 16-file offline subtitle suite so the app
     * downloads everything together once rather than prompting per-language.
     */
    fun missingModelsForFullSuite(context: Context): List<AiModelSpec> {
        val installed = installedModelIds(context)
        return AiModelSpec.entries.filterNot { it.id in installed }
    }

    fun totalFullSuiteBytes(): Long = AiModelSpec.entries.sumOf { it.expectedBytes }

    fun missingModelsForStack(
        context: Context,
        needsTranslation: Boolean,
        linkedUris: Map<String, String> = emptyMap(),
        sourceLanguage: com.editerya.domain.AiSourceLanguage = com.editerya.domain.AiSourceLanguage.AUTO,
        customSourceLangCode: String? = null,
        savedFolderTreeUri: String? = null
    ): List<AiModelSpec> {
        val installed = installedModelIds(context)
        return AiSubtitleStack.requiredModels(
            sourceLanguage = sourceLanguage,
            customSourceLangCode = customSourceLangCode,
            needsTranslation = needsTranslation
        ).filterNot { it.id in installed }
    }

    fun deleteModel(context: Context, spec: AiModelSpec) {
        runCatching { modelFile(context, spec).delete() }
        runCatching { partFile(context, spec).delete() }
        runCatching { File(modelsDir(context), "${spec.fileName}.part").delete() }
    }

    fun deleteAllStackModels(
        context: Context,
        linkedUris: Map<String, String> = emptyMap()
    ): Set<String> {
        val cleared = LinkedHashSet<String>()
        for (spec in AiModelSpec.entries) {
            deleteModel(context, spec)
            cleared.add(spec.id)
        }
        return cleared
    }

    /**
     * Downloads all missing models in [models] concurrently in parallel into private app storage
     * (`filesDir/ai_models/`) with per-file HTTP Range resume and automatic transient-error retries.
     */
    suspend fun downloadModels(
        context: Context,
        models: List<AiModelSpec>,
        onModelCompleted: suspend (AiModelSpec) -> Unit = {},
        onProgress: (AiModelDownloadState) -> Unit
    ) = withContext(Dispatchers.IO) {
        val toDownload = models.filterNot { isModelInstalled(context, it) }
        if (toDownload.isEmpty()) return@withContext

        val downloadedById = ConcurrentHashMap<String, Long>(toDownload.size)
        val totalById = ConcurrentHashMap<String, Long>(toDownload.size)
        for (spec in toDownload) {
            val part = partFile(context, spec)
            val preExisting = if (part.isFile && part.length() <= spec.expectedBytes) part.length() else 0L
            downloadedById[spec.id] = preExisting
            totalById[spec.id] = spec.expectedBytes
        }

        val completedCount = AtomicInteger(0)
        val activeCount = AtomicInteger(0)
        val latestSpec = AtomicReference<AiModelSpec?>(toDownload.firstOrNull())
        val progressLock = Any()
        var windowStartMs = SystemClock.elapsedRealtime()
        var windowBytes = 0L
        var lastEmitMs = 0L
        var smoothedSpeed = 0L

        fun emitSnapshot(deltaBytes: Long = 0L, force: Boolean = false) {
            val snapshot: AiModelDownloadState? = synchronized(progressLock) {
                windowBytes += deltaBytes
                val now = SystemClock.elapsedRealtime()
                val windowElapsed = now - windowStartMs
                if (windowElapsed >= 800L) {
                    smoothedSpeed = (windowBytes * 1000L) / windowElapsed.coerceAtLeast(1L)
                    windowStartMs = now
                    windowBytes = 0L
                }
                if (!force && (now - lastEmitMs) < 250L) {
                    null
                } else {
                    lastEmitMs = now
                    val sumDownloaded = downloadedById.values.sum()
                    val sumTotal = totalById.values.sum().coerceAtLeast(sumDownloaded)
                    AiModelDownloadState(
                        isDownloading = true,
                        activeModel = latestSpec.get(),
                        activeModelIndex = completedCount.get(),
                        totalModelsInBatch = toDownload.size,
                        activeParallelCount = activeCount.get(),
                        downloadedBytes = sumDownloaded,
                        totalBytes = sumTotal,
                        speedBytesPerSec = smoothedSpeed
                    )
                }
            }
            if (snapshot != null) {
                onProgress(snapshot)
            }
        }

        emitSnapshot(force = true)

        val semaphore = Semaphore(MAX_PARALLEL_DOWNLOADS)
        coroutineScope {
            // Launch larger models alongside small metadata/VAD files simultaneously for peak throughput
            val ordered = toDownload.sortedByDescending { it.expectedBytes }
            ordered.map { spec ->
                async(Dispatchers.IO) {
                    semaphore.withPermit {
                        currentCoroutineContext().ensureActive()
                        activeCount.incrementAndGet()
                        latestSpec.set(spec)
                        emitSnapshot(force = true)
                        try {
                            downloadSingleWithRetries(
                                context = context,
                                spec = spec,
                                onFileTotalKnown = { total ->
                                    if (total > 0L) totalById[spec.id] = total
                                },
                                onFileBytes = { fileDownloaded, delta ->
                                    downloadedById[spec.id] = fileDownloaded
                                    latestSpec.set(spec)
                                    emitSnapshot(deltaBytes = delta, force = false)
                                }
                            )
                            val finalBytes = modelFile(context, spec).length().coerceAtLeast(spec.expectedBytes)
                            totalById[spec.id] = finalBytes
                            downloadedById[spec.id] = finalBytes
                            completedCount.incrementAndGet()
                            onModelCompleted(spec)
                            emitSnapshot(force = true)
                        } finally {
                            activeCount.decrementAndGet()
                        }
                    }
                }
            }.awaitAll()
        }
    }

    private suspend fun downloadSingleWithRetries(
        context: Context,
        spec: AiModelSpec,
        onFileTotalKnown: (Long) -> Unit,
        onFileBytes: (fileDownloaded: Long, delta: Long) -> Unit
    ) {
        var attempt = 0
        var lastError: IOException? = null
        while (attempt < 3) {
            currentCoroutineContext().ensureActive()
            try {
                downloadSingleModelToPrivateStorage(
                    context = context,
                    spec = spec,
                    onFileTotalKnown = onFileTotalKnown,
                    onFileBytes = onFileBytes
                )
                return
            } catch (ce: CancellationException) {
                throw ce
            } catch (ioe: IOException) {
                lastError = ioe
                attempt++
                if (attempt < 3) {
                    delay(2_000L * attempt)
                }
            }
        }
        if (lastError != null) throw lastError
    }

    private suspend fun downloadSingleModelToPrivateStorage(
        context: Context,
        spec: AiModelSpec,
        onFileTotalKnown: (Long) -> Unit,
        onFileBytes: (fileDownloaded: Long, delta: Long) -> Unit
    ) {
        if (isModelInstalled(context, spec)) return

        val tempFile = partFile(context, spec)
        val oldPartFile = File(modelsDir(context), "${spec.fileName}.part")
        if (!tempFile.isFile && oldPartFile.isFile) {
            runCatching { oldPartFile.renameTo(tempFile) }
        }

        var existingBytes = if (tempFile.isFile) tempFile.length() else 0L
        if (existingBytes > spec.expectedBytes) {
            runCatching { tempFile.delete() }
            existingBytes = 0L
        }

        val (conn, resuming) = openWithRedirects(spec.downloadUrl, existingBytes)
        try {
            val responseCode = conn.responseCode
            val isPartial = responseCode == HttpURLConnection.HTTP_PARTIAL && resuming && existingBytes > 0L
            if (responseCode != HttpURLConnection.HTTP_OK && !isPartial) {
                throw IOException("HTTP $responseCode (${spec.displayName})")
            }

            val contentLength = conn.contentLengthLong
            val totalBytes = when {
                isPartial && contentLength > 0L -> existingBytes + contentLength
                !isPartial && contentLength > 0L -> contentLength
                else -> spec.expectedBytes
            }
            if (!isPartial && existingBytes > 0L) {
                existingBytes = 0L
            }
            onFileTotalKnown(totalBytes)
            onFileBytes(existingBytes, 0L)

            var downloaded = existingBytes
            val buf = ByteArray(BUFFER_BYTES)
            conn.inputStream.use { input ->
                FileOutputStream(tempFile, isPartial).use { output ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buf)
                        if (read <= 0) break
                        output.write(buf, 0, read)
                        downloaded += read
                        onFileBytes(downloaded, read.toLong())
                    }
                    output.flush()
                }
            }

            val minBytes = minValidBytes(spec)
            if (!tempFile.isFile || tempFile.length() < minBytes) {
                throw IOException("Incomplete download for ${spec.displayName} (${tempFile.length()} / ${spec.expectedBytes} bytes)")
            }

            // Atomically place finished file into private app directory (`filesDir/ai_models/`)
            val targetFile = modelFile(context, spec)
            if (targetFile.exists()) runCatching { targetFile.delete() }
            if (!tempFile.renameTo(targetFile)) {
                tempFile.copyTo(targetFile, overwrite = true)
                runCatching { tempFile.delete() }
            }
        } catch (ce: CancellationException) {
            throw ce
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    private fun openWithRedirects(initialUrl: String, rangeStartBytes: Long): Pair<HttpURLConnection, Boolean> {
        var currentUrl = initialUrl
        var redirects = 0
        while (redirects < MAX_REDIRECTS) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = "GET"
                setRequestProperty("User-Agent", "Editerya-Android-AI/2.4")
                if (rangeStartBytes > 0L) {
                    setRequestProperty("Range", "bytes=$rangeStartBytes-")
                }
            }
            val code = conn.responseCode
            if (code == HttpURLConnection.HTTP_MOVED_PERM ||
                code == HttpURLConnection.HTTP_MOVED_TEMP ||
                code == HttpURLConnection.HTTP_SEE_OTHER ||
                code == 307 ||
                code == 308
            ) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) {
                    throw IOException("Redirect without Location header (HTTP $code)")
                }
                currentUrl = URL(URL(currentUrl), location).toString()
                redirects++
                continue
            }
            if (code == 416 && rangeStartBytes > 0L) {
                conn.disconnect()
                return openWithRedirects(initialUrl, 0L)
            }
            return conn to (rangeStartBytes > 0L)
        }
        throw IOException("Too many HTTP redirects while downloading model")
    }
}
