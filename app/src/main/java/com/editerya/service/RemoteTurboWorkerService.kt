package com.editerya.service

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.SystemClock
import com.editerya.data.Media3TurboEngine
import com.editerya.data.Media3TurboResult
import com.editerya.data.TurboBitratePlan
import com.editerya.domain.AppLanguageController
import com.editerya.domain.BitDepthOption
import com.editerya.domain.FpsOption
import com.editerya.domain.KeyframePointResult
import com.editerya.domain.LiveCpuStatus
import com.editerya.domain.MediaInfo
import com.editerya.domain.ModeConfigState
import com.editerya.domain.PresetOption
import com.editerya.domain.ProcessingMode
import com.editerya.domain.ResolutionOption
import com.editerya.domain.SubtitleCue
import com.editerya.domain.SubtitleEmbedMode
import com.editerya.domain.SubtitleFontOption
import com.editerya.domain.SubtitleFontSizeOption
import com.editerya.domain.TrimCutStrategy
import com.editerya.domain.TrimScanState
import com.editerya.domain.TrimSubMode
import com.editerya.domain.TrimTimeChoice
import com.editerya.domain.VideoCodecOption
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Pure-JVM binary codec for marshalling MediaCodec Turbo job parameters, resolved plans,
 * results, live CPU snapshots, and optional Hardsub cue files between the main UI process
 * and the isolated headless `:turbo` worker process (`RemoteTurboWorkerService`).
 *
 * Uses length-prefixed UTF-8 binary streams rather than Parcelable/reflection so R8 can
 * optimize aggressively with zero Binder size issues even for multi-thousand-cue movies.
 */
internal object TurboIpcCodec {

    private const val MAGIC_REQUEST = 0x54524231 // "TRB1"
    private const val MAGIC_PLAN = 0x54504C31 // "TPL1"
    private const val MAGIC_RESULT = 0x54525331 // "TRS1"
    private const val MAGIC_CUES = 0x54435531 // "TCU1"
    private const val MAGIC_LIVE_CPU = 0x54435031 // "TCP1"

    data class DecodedMediaFields(
        val uriString: String,
        val fileName: String,
        val baseName: String,
        val extension: String,
        val sizeBytes: Long,
        val durationSec: Double?,
        val videoCodec: String?,
        val width: Int?,
        val height: Int?,
        val pixFmt: String?,
        val audioCodec: String?,
        val fps: Double?,
        val audioBitrateKbps: Int?,
        val audioChannels: Int?,
        val audioBitsPerRawSample: Int?,
        val audioSampleFmt: String?,
        val videoProfile: String?,
        val colorTransfer: String?,
        val colorSpace: String?,
        val colorPrimaries: String?,
        val bitsPerRawSample: Int?,
        val rFrameRate: Double? = null,
        val sampleAspectRatio: Double? = null,
        val colorRange: String? = null,
        val hdrMasterDisplay: String? = null,
        val hdrMaxCll: String? = null
    ) {
        fun toMediaInfo(uriResolver: (String) -> Uri = Uri::parse): MediaInfo = MediaInfo(
            uri = uriResolver(uriString),
            fileName = fileName,
            baseName = baseName,
            extension = extension,
            sizeBytes = sizeBytes,
            durationSec = durationSec,
            videoCodec = videoCodec,
            width = width,
            height = height,
            pixFmt = pixFmt,
            audioCodec = audioCodec,
            fps = fps,
            audioBitrateKbps = audioBitrateKbps,
            audioChannels = audioChannels,
            audioBitsPerRawSample = audioBitsPerRawSample,
            audioSampleFmt = audioSampleFmt,
            videoProfile = videoProfile,
            colorTransfer = colorTransfer,
            colorSpace = colorSpace,
            colorPrimaries = colorPrimaries,
            colorRange = colorRange,
            hdrMasterDisplay = hdrMasterDisplay,
            hdrMaxCll = hdrMaxCll,
            bitsPerRawSample = bitsPerRawSample,
            rFrameRate = rFrameRate,
            sampleAspectRatio = sampleAspectRatio
        )
    }

    data class DecodedTurboRequest(
        val media: DecodedMediaFields,
        val config: ModeConfigState,
        val outputFilePath: String,
        val inputUriOverrideString: String?,
        val subtitleCuesFilePath: String?
    )

    fun writeSubtitleCuesFile(file: File, cues: List<SubtitleCue>) {
        DataOutputStream(BufferedOutputStream(FileOutputStream(file))).use { out ->
            out.writeInt(MAGIC_CUES)
            out.writeInt(cues.size)
            for (cue in cues) {
                out.writeLong(cue.id)
                out.writeDouble(cue.startSec)
                out.writeDouble(cue.endSec)
                writeUtf8(out, cue.text)
            }
        }
    }

    fun readSubtitleCuesFile(file: File): List<SubtitleCue> {
        if (!file.exists() || !file.isFile) return emptyList()
        DataInputStream(BufferedInputStream(FileInputStream(file))).use { input ->
            val magic = input.readInt()
            require(magic == MAGIC_CUES) { "Invalid subtitle cue file header" }
            val count = input.readInt().coerceAtLeast(0)
            val result = ArrayList<SubtitleCue>(count)
            repeat(count) {
                val id = input.readLong()
                val startSec = input.readDouble()
                val endSec = input.readDouble()
                val text = readUtf8(input)
                result.add(SubtitleCue(id = id, startSec = startSec, endSec = endSec, text = text))
            }
            return result
        }
    }

    fun encodeTranscodeRequest(
        mediaUriString: String,
        media: MediaInfo,
        config: ModeConfigState,
        outputFilePath: String,
        inputUriOverrideString: String?,
        subtitleCuesFilePath: String?
    ): ByteArray {
        val baos = ByteArrayOutputStream(512)
        DataOutputStream(baos).use { out ->
            out.writeInt(MAGIC_REQUEST)

            // MediaInfo fields
            writeUtf8(out, mediaUriString)
            writeUtf8(out, media.fileName)
            writeUtf8(out, media.baseName)
            writeUtf8(out, media.extension)
            out.writeLong(media.sizeBytes)
            writeNullableDouble(out, media.durationSec)
            writeNullableUtf8(out, media.videoCodec)
            writeNullableInt(out, media.width)
            writeNullableInt(out, media.height)
            writeNullableUtf8(out, media.pixFmt)
            writeNullableUtf8(out, media.audioCodec)
            writeNullableDouble(out, media.fps)
            writeNullableInt(out, media.audioBitrateKbps)
            writeNullableInt(out, media.audioChannels)
            writeNullableInt(out, media.audioBitsPerRawSample)
            writeNullableUtf8(out, media.audioSampleFmt)
            writeNullableUtf8(out, media.videoProfile)
            writeNullableUtf8(out, media.colorTransfer)
            writeNullableUtf8(out, media.colorSpace)
            writeNullableUtf8(out, media.colorPrimaries)
            writeNullableInt(out, media.bitsPerRawSample)
            writeNullableDouble(out, media.rFrameRate)
            writeNullableDouble(out, media.sampleAspectRatio)
            writeNullableUtf8(out, media.colorRange)
            writeNullableUtf8(out, media.hdrMasterDisplay)
            writeNullableUtf8(out, media.hdrMaxCll)

            // ModeConfigState fields relevant to Media3TurboEngine / DirectMediaCodecTranscoder
            writeUtf8(out, config.mode.name)
            writeUtf8(out, config.targetMbInput)
            writeUtf8(out, config.manualDurationInput)
            writeUtf8(out, config.codec.name)
            writeUtf8(out, config.bitDepth.name)
            writeUtf8(out, config.fps.name)
            writeUtf8(out, config.resolution.name)
            writeUtf8(out, config.preset.name)
            writeUtf8(out, config.audioBitrateInput)
            writeUtf8(out, config.startTimeInput)
            writeUtf8(out, config.endTimeInput)
            writeUtf8(out, config.trimCutStrategy.name)
            writeUtf8(out, config.trimSubMode.name)
            writeUtf8(out, config.trimTimeChoice.name)
            writeNullableDouble(out, config.selectedStartKfSec)
            writeNullableDouble(out, config.selectedEndKfSec)
            writeNullableDouble(out, config.trimScan.startScan?.prevKf)
            writeNullableDouble(out, config.trimScan.endScan?.nextKf)
            writeNullableDouble(out, config.trimScan.endScan?.recommendedRawSec)
            writeUtf8(out, config.subtitleEmbedMode.name)
            writeUtf8(out, config.subtitleFont.name)
            writeUtf8(out, config.subtitleFontSize.name)

            // Paths & overrides
            writeUtf8(out, outputFilePath)
            writeNullableUtf8(out, inputUriOverrideString?.takeIf { it.isNotBlank() })
            writeNullableUtf8(out, subtitleCuesFilePath?.takeIf { it.isNotBlank() })
        }
        return baos.toByteArray()
    }

    fun decodeTranscodeRequest(
        bytes: ByteArray,
        loadSubtitleCues: (String) -> List<SubtitleCue> = { path -> readSubtitleCuesFile(File(path)) }
    ): DecodedTurboRequest {
        DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            val magic = input.readInt()
            require(magic == MAGIC_REQUEST) { "Invalid turbo request payload" }

            val media = DecodedMediaFields(
                uriString = readUtf8(input),
                fileName = readUtf8(input),
                baseName = readUtf8(input),
                extension = readUtf8(input),
                sizeBytes = input.readLong(),
                durationSec = readNullableDouble(input),
                videoCodec = readNullableUtf8(input),
                width = readNullableInt(input),
                height = readNullableInt(input),
                pixFmt = readNullableUtf8(input),
                audioCodec = readNullableUtf8(input),
                fps = readNullableDouble(input),
                audioBitrateKbps = readNullableInt(input),
                audioChannels = readNullableInt(input),
                audioBitsPerRawSample = readNullableInt(input),
                audioSampleFmt = readNullableUtf8(input),
                videoProfile = readNullableUtf8(input),
                colorTransfer = readNullableUtf8(input),
                colorSpace = readNullableUtf8(input),
                colorPrimaries = readNullableUtf8(input),
                bitsPerRawSample = readNullableInt(input),
                rFrameRate = readNullableDouble(input),
                sampleAspectRatio = readNullableDouble(input),
                colorRange = readNullableUtf8(input),
                hdrMasterDisplay = readNullableUtf8(input),
                hdrMaxCll = readNullableUtf8(input)
            )

            val mode = enumOrDefault(readUtf8(input), ProcessingMode.DISCORD_20MB)
            val targetMbInput = readUtf8(input)
            val manualDurationInput = readUtf8(input)
            val codec = enumOrDefault(readUtf8(input), VideoCodecOption.H264)
            val bitDepth = enumOrDefault(readUtf8(input), BitDepthOption.BIT_8)
            val fps = enumOrDefault(readUtf8(input), FpsOption.ORIGINAL)
            val resolution = enumOrDefault(readUtf8(input), ResolutionOption.ORIGINAL)
            val preset = enumOrDefault(readUtf8(input), PresetOption.FAST)
            val audioBitrateInput = readUtf8(input)
            val startTimeInput = readUtf8(input)
            val endTimeInput = readUtf8(input)
            val trimCutStrategy = enumOrDefault(readUtf8(input), TrimCutStrategy.PRECISE_REENCODE)
            val trimSubMode = enumOrDefault(readUtf8(input), TrimSubMode.CRF_AUDIO_COPY)
            val trimTimeChoice = enumOrDefault(readUtf8(input), TrimTimeChoice.SNAP_KEYFRAMES)
            val selectedStartKfSec = readNullableDouble(input)
            val selectedEndKfSec = readNullableDouble(input)
            val startScanPrevKf = readNullableDouble(input)
            val endScanNextKf = readNullableDouble(input)
            val endScanRecommendedRaw = readNullableDouble(input)
            val subtitleEmbedMode = enumOrDefault(readUtf8(input), SubtitleEmbedMode.HARDSUB)
            val subtitleFont = enumOrDefault(readUtf8(input), SubtitleFontOption.ROBOTO)
            val subtitleFontSize = enumOrDefault(readUtf8(input), SubtitleFontSizeOption.MEDIUM)

            val outputFilePath = readUtf8(input)
            val inputUriOverrideString = readNullableUtf8(input)
            val subtitleCuesFilePath = readNullableUtf8(input)

            val trimScan = TrimScanState(
                startScan = startScanPrevKf?.let {
                    KeyframePointResult(
                        targetSec = it,
                        prevKf = it,
                        nextKf = null,
                        recommendedRawSec = it,
                        recommendedDisplay = null,
                        nearbyKeyframes = emptyList()
                    )
                },
                endScan = if (endScanNextKf != null || endScanRecommendedRaw != null) {
                    KeyframePointResult(
                        targetSec = endScanNextKf ?: endScanRecommendedRaw ?: 0.0,
                        prevKf = null,
                        nextKf = endScanNextKf,
                        recommendedRawSec = endScanRecommendedRaw,
                        recommendedDisplay = null,
                        nearbyKeyframes = emptyList()
                    )
                } else {
                    null
                }
            )

            val cues = if (!subtitleCuesFilePath.isNullOrBlank()) {
                runCatching { loadSubtitleCues(subtitleCuesFilePath) }.getOrDefault(emptyList())
            } else {
                emptyList()
            }

            val config = ModeConfigState(
                mode = mode,
                targetMbInput = targetMbInput,
                manualDurationInput = manualDurationInput,
                codec = codec,
                bitDepth = bitDepth,
                fps = fps,
                resolution = resolution,
                preset = preset,
                audioBitrateInput = audioBitrateInput,
                startTimeInput = startTimeInput,
                endTimeInput = endTimeInput,
                trimCutStrategy = trimCutStrategy,
                trimSubMode = trimSubMode,
                trimTimeChoice = trimTimeChoice,
                selectedStartKfSec = selectedStartKfSec,
                selectedEndKfSec = selectedEndKfSec,
                trimScan = trimScan,
                subtitleEmbedMode = subtitleEmbedMode,
                subtitleCues = cues,
                subtitleFont = subtitleFont,
                subtitleFontSize = subtitleFontSize
            )

            return DecodedTurboRequest(
                media = media,
                config = config,
                outputFilePath = outputFilePath,
                inputUriOverrideString = inputUriOverrideString,
                subtitleCuesFilePath = subtitleCuesFilePath
            )
        }
    }

    fun encodePlan(plan: TurboBitratePlan): ByteArray {
        val baos = ByteArrayOutputStream(96)
        DataOutputStream(baos).use { out ->
            out.writeInt(MAGIC_PLAN)
            out.writeInt(plan.videoBitrateBps)
            out.writeInt(plan.audioBitrateBps)
            out.writeDouble(plan.effectiveDurationSec)
            out.writeBoolean(plan.useCbr)
            out.writeBoolean(plan.forceAudioReencode)
            out.writeBoolean(plan.sourceIsAac)
            out.writeBoolean(plan.isTargetSizeMode)
            val dims = plan.resolvedDisplayDims
            out.writeBoolean(dims != null)
            if (dims != null) {
                out.writeInt(dims.first)
                out.writeInt(dims.second)
            }
            out.writeInt(plan.stressTier)
        }
        return baos.toByteArray()
    }

    fun decodePlan(bytes: ByteArray): TurboBitratePlan {
        DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            val magic = input.readInt()
            require(magic == MAGIC_PLAN) { "Invalid turbo plan payload" }
            val videoBitrateBps = input.readInt()
            val audioBitrateBps = input.readInt()
            val effectiveDurationSec = input.readDouble()
            val useCbr = input.readBoolean()
            val forceAudioReencode = input.readBoolean()
            val sourceIsAac = input.readBoolean()
            val isTargetSizeMode = input.readBoolean()
            val hasDims = input.readBoolean()
            val dims = if (hasDims) input.readInt() to input.readInt() else null
            val stressTier = input.readInt()
            return TurboBitratePlan(
                videoBitrateBps = videoBitrateBps,
                audioBitrateBps = audioBitrateBps,
                effectiveDurationSec = effectiveDurationSec,
                useCbr = useCbr,
                forceAudioReencode = forceAudioReencode,
                sourceIsAac = sourceIsAac,
                isTargetSizeMode = isTargetSizeMode,
                resolvedDisplayDims = dims,
                stressTier = stressTier
            )
        }
    }

    fun encodeResult(result: Media3TurboResult): ByteArray {
        val baos = ByteArrayOutputStream(256)
        DataOutputStream(baos).use { out ->
            out.writeInt(MAGIC_RESULT)
            out.writeBoolean(result.success)
            out.writeBoolean(result.cancelled)
            out.writeBoolean(result.isUnsupportedFormat)
            writeNullableUtf8(out, result.errorCodeName)
            writeNullableUtf8(out, result.errorDetail?.take(4_096))
            out.writeDouble(result.elapsedSec)
            writeNullableBoolean(out, result.outputHasAudio)
            writeNullableBoolean(out, result.outputIs10Bit)
            writeNullableUtf8(out, result.diagnosticTrace?.take(2_048))
        }
        return baos.toByteArray()
    }

    fun decodeResult(bytes: ByteArray): Media3TurboResult {
        DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            val magic = input.readInt()
            require(magic == MAGIC_RESULT) { "Invalid turbo result payload" }
            val success = input.readBoolean()
            val cancelled = input.readBoolean()
            val isUnsupportedFormat = input.readBoolean()
            val errorCodeName = readNullableUtf8(input)
            val errorDetail = readNullableUtf8(input)
            val elapsedSec = input.readDouble()
            val outputHasAudio = readNullableBoolean(input)
            val outputIs10Bit = readNullableBoolean(input)
            val diagnosticTrace = if (input.available() > 0) readNullableUtf8(input) else null
            return Media3TurboResult(
                success = success,
                cancelled = cancelled,
                isUnsupportedFormat = isUnsupportedFormat,
                errorCodeName = errorCodeName,
                errorDetail = errorDetail,
                elapsedSec = elapsedSec,
                outputHasAudio = outputHasAudio,
                outputIs10Bit = outputIs10Bit,
                diagnosticTrace = diagnosticTrace
            )
        }
    }

    fun encodeLiveCpuStatus(status: LiveCpuStatus): ByteArray {
        val baos = ByteArrayOutputStream(64)
        DataOutputStream(baos).use { out ->
            out.writeInt(MAGIC_LIVE_CPU)
            out.writeInt(status.activeCores)
            out.writeInt(status.totalCores)
            writeUtf8(out, status.allowedMask)
            writeNullableLong(out, status.topCurrentMaxMhz)
            writeNullableLong(out, status.topHardwareMaxMhz)
            out.writeBoolean(status.isThermalThrottled)
        }
        return baos.toByteArray()
    }

    fun decodeLiveCpuStatus(bytes: ByteArray): LiveCpuStatus? {
        return runCatching {
            DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                val magic = input.readInt()
                if (magic != MAGIC_LIVE_CPU) return null
                val active = input.readInt()
                val total = input.readInt()
                if (active <= 0 || total <= 0) return null
                val mask = readUtf8(input).ifBlank { "?" }
                val curMax = readNullableLong(input)
                val hwMax = readNullableLong(input)
                val thermal = input.readBoolean()
                LiveCpuStatus(
                    activeCores = active,
                    totalCores = total,
                    allowedMask = mask,
                    topCurrentMaxMhz = curMax,
                    topHardwareMaxMhz = hwMax,
                    isThermalThrottled = thermal
                )
            }
        }.getOrNull()
    }

    private inline fun <reified T : Enum<T>> enumOrDefault(raw: String, fallback: T): T =
        enumValues<T>().firstOrNull { it.name == raw } ?: fallback

    private fun writeUtf8(out: DataOutputStream, value: String) {
        val bytes = value.toByteArray(StandardCharsets.UTF_8)
        out.writeInt(bytes.size)
        out.write(bytes)
    }

    private fun readUtf8(input: DataInputStream): String {
        val len = input.readInt().coerceAtLeast(0)
        if (len == 0) return ""
        val buf = ByteArray(len)
        input.readFully(buf)
        return String(buf, StandardCharsets.UTF_8)
    }

    private fun writeNullableUtf8(out: DataOutputStream, value: String?) {
        out.writeBoolean(value != null)
        if (value != null) writeUtf8(out, value)
    }

    private fun readNullableUtf8(input: DataInputStream): String? =
        if (input.readBoolean()) readUtf8(input) else null

    private fun writeNullableInt(out: DataOutputStream, value: Int?) {
        out.writeBoolean(value != null)
        if (value != null) out.writeInt(value)
    }

    private fun readNullableInt(input: DataInputStream): Int? =
        if (input.readBoolean()) input.readInt() else null

    private fun writeNullableLong(out: DataOutputStream, value: Long?) {
        out.writeBoolean(value != null)
        if (value != null) out.writeLong(value)
    }

    private fun readNullableLong(input: DataInputStream): Long? =
        if (input.readBoolean()) input.readLong() else null

    private fun writeNullableDouble(out: DataOutputStream, value: Double?) {
        out.writeBoolean(value != null)
        if (value != null) out.writeDouble(value)
    }

    private fun readNullableDouble(input: DataInputStream): Double? =
        if (input.readBoolean()) input.readDouble() else null

    private fun writeNullableBoolean(out: DataOutputStream, value: Boolean?) {
        val encoded = when (value) {
            null -> -1
            false -> 0
            true -> 1
        }
        out.writeByte(encoded)
    }

    private fun readNullableBoolean(input: DataInputStream): Boolean? = when (input.readByte().toInt()) {
        0 -> false
        1 -> true
        else -> null
    }
}

/**
 * Isolated headless MediaCodec Hardware Turbo worker service running in `android:process=":turbo"`.
 *
 * Why a dedicated `:turbo` process (completely separate from both the main UI process and `:encoder`):
 * - Aggressive OEM Android schedulers can lock the foreground UI Activity PID into a restricted cpuset (`4-6`),
 *   blocking the Prime core (`c7`, 2.63 GHz) and forcing Media3's EGL/demux/mux/audio feeder threads
 *   to share 3 cores and process heap/GC/EGL context with the 120Hz `CarSpeedometerGauge` UI.
 * - Binding a headless worker process with `BIND_AUTO_CREATE | BIND_IMPORTANT` receives
 *   `cpuset=/vip` (`0-7`, all 8 physical cores unlocked including Prime) while keeping
 *   `RemoteFfmpegWorkerService` and `RemoteAiSubtitleService` (`android:process=":encoder"`)
 *   100% untouched and free of EGL/GLES/MediaCodec driver state.
 * - Shares the exact same Linux UID, `cacheDir`, and ContentResolver URI grants as the main
 *   process, so zero file bytes ever cross Binder.
 */
class RemoteTurboWorkerService : Service() {

    private val workerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var cpuBooster: CpuPerformanceBooster
    private var ipcThread: HandlerThread? = null
    private var serviceMessenger: Messenger? = null
    private val activeTranscodeJob = AtomicReference<Job?>(null)
    private val activeRequestId = AtomicInteger(0)

    override fun onCreate() {
        super.onCreate()
        AppLanguageController.init(applicationContext)
        cpuBooster = CpuPerformanceBooster(applicationContext)
        val thread = HandlerThread("fflab-remote-turbo-ipc").apply { start() }
        ipcThread = thread
        serviceMessenger = Messenger(IncomingHandler(thread.looper))
    }

    override fun onBind(intent: Intent?): IBinder? = serviceMessenger?.binder

    override fun onDestroy() {
        cancelRunningTranscode()
        runCatching { cpuBooster.stop() }
        runCatching { workerScope.cancel() }
        runCatching { ipcThread?.quitSafely() }
        ipcThread = null
        serviceMessenger = null
        super.onDestroy()
    }

    private fun cancelRunningTranscode() {
        activeRequestId.set(0)
        runCatching { Media3TurboEngine.cancelActive() }
        activeTranscodeJob.getAndSet(null)?.cancel()
    }

    private fun ensureCurrentThreadUnlocked() {
        if (!NativeCpuAffinity.isLoaded) return
        val totalCpus = CpuPerformanceBooster.resolveTotalPhysicalCpus()
        if (NativeCpuAffinity.needsComputeNormalization(0, totalCpus)) {
            NativeCpuAffinity.normalizeThreadForCompute(0, totalCpus)
        }
    }

    private inner class IncomingHandler(looper: Looper) : Handler(looper) {
        override fun handleMessage(msg: Message) {
            val replyTo = msg.replyTo
            val requestId = msg.arg1
            when (msg.what) {
                MSG_TRANSCODE -> {
                    if (replyTo == null) return
                    val payload = msg.data?.getByteArray(KEY_REQUEST_PAYLOAD)
                    if (payload == null || payload.isEmpty()) {
                        sendDone(
                            replyTo = replyTo,
                            requestId = requestId,
                            result = Media3TurboResult(
                                success = false,
                                errorCodeName = "TURBO_IPC_EMPTY_REQUEST",
                                errorDetail = "Missing turbo transcode request payload"
                            )
                        )
                        return
                    }
                    launchRemoteTranscode(
                        requestId = requestId,
                        replyTo = replyTo,
                        requestPayload = payload
                    )
                }
                MSG_CANCEL -> {
                    if (requestId == 0 || activeRequestId.get() == requestId) {
                        cancelRunningTranscode()
                    }
                }
                MSG_QUERY_LIVE_CPU -> {
                    if (replyTo == null) return
                    runCatching { ensureCurrentThreadUnlocked() }
                    val liveCpu = runCatching {
                        cpuBooster.sampleLiveCpuStatusCached(force = true)
                    }.getOrNull()
                    val reply = Message.obtain(null, MSG_QUERY_LIVE_CPU_REPLY, requestId, 0).apply {
                        data = Bundle().apply {
                            if (liveCpu != null) {
                                putByteArray(KEY_LIVE_CPU_PAYLOAD, TurboIpcCodec.encodeLiveCpuStatus(liveCpu))
                            }
                        }
                    }
                    runCatching { replyTo.send(reply) }
                }
            }
        }
    }

    private fun launchRemoteTranscode(
        requestId: Int,
        replyTo: Messenger,
        requestPayload: ByteArray
    ) {
        cancelRunningTranscode()
        activeRequestId.set(requestId)

        val job = workerScope.launch(Dispatchers.Default) {
            var lastProgressEmitMs = 0L
            var lastEmittedPct = Int.MIN_VALUE
            try {
                val decoded = TurboIpcCodec.decodeTranscodeRequest(requestPayload)
                val media = decoded.media.toMediaInfo()
                val outputFile = File(decoded.outputFilePath)
                val inputUriOverride = decoded.inputUriOverrideString?.takeIf { it.isNotBlank() }?.let(Uri::parse)

                runCatching { ensureCurrentThreadUnlocked() }
                cpuBooster.start(
                    mode = CpuPerformanceBooster.BoostMode.TURBO_MEDIACODEC,
                    scope = workerScope
                )
                cpuBooster.scheduleEarlyThreadDiscovery(workerScope)

                val result = Media3TurboEngine.transcode(
                    context = applicationContext,
                    media = media,
                    config = decoded.config,
                    outputFile = outputFile,
                    inputUriOverride = inputUriOverride,
                    onPlanResolved = { plan ->
                        if (activeRequestId.get() != requestId) return@transcode
                        val liveCpu = runCatching { cpuBooster.sampleLiveCpuStatusCached(force = true) }.getOrNull()
                        val planMsg = Message.obtain(null, MSG_PLAN_RESOLVED, requestId, 0).apply {
                            data = Bundle().apply {
                                putByteArray(KEY_PLAN_PAYLOAD, TurboIpcCodec.encodePlan(plan))
                                if (liveCpu != null) {
                                    putByteArray(KEY_LIVE_CPU_PAYLOAD, TurboIpcCodec.encodeLiveCpuStatus(liveCpu))
                                }
                            }
                        }
                        runCatching { replyTo.send(planMsg) }
                    },
                    onProgress = { pct, elapsedSec, effectiveDur ->
                        if (activeRequestId.get() != requestId) return@transcode
                        val now = SystemClock.elapsedRealtime()
                        val isResetSignal = pct < 0 && elapsedSec == 0.0
                        val isBoundary = isResetSignal || lastProgressEmitMs == 0L || (pct == 100 && lastEmittedPct != 100)
                        if (!isBoundary && pct == lastEmittedPct && (now - lastProgressEmitMs) < PROGRESS_IPC_INTERVAL_MS) {
                            return@transcode
                        }
                        lastProgressEmitMs = now
                        lastEmittedPct = pct
                        runCatching { ensureCurrentThreadUnlocked() }
                        val liveCpu = runCatching { cpuBooster.sampleLiveCpuStatusCached(now) }.getOrNull()
                        val progressMsg = Message.obtain(null, MSG_PROGRESS, requestId, 0).apply {
                            data = Bundle().apply {
                                putInt(KEY_PROGRESS_PERCENT, pct)
                                putDouble(KEY_PROGRESS_ELAPSED_SEC, elapsedSec)
                                putDouble(KEY_PROGRESS_EFF_DUR_SEC, effectiveDur)
                                if (liveCpu != null) {
                                    putByteArray(KEY_LIVE_CPU_PAYLOAD, TurboIpcCodec.encodeLiveCpuStatus(liveCpu))
                                }
                            }
                        }
                        runCatching { replyTo.send(progressMsg) }
                    }
                )

                sendDone(replyTo = replyTo, requestId = requestId, result = result)
            } catch (ce: CancellationException) {
                sendDone(
                    replyTo = replyTo,
                    requestId = requestId,
                    result = Media3TurboResult(success = false, cancelled = true)
                )
                throw ce
            } catch (t: Throwable) {
                sendDone(
                    replyTo = replyTo,
                    requestId = requestId,
                    result = Media3TurboResult(
                        success = false,
                        cancelled = false,
                        errorCodeName = t.javaClass.simpleName,
                        errorDetail = t.message
                    )
                )
            } finally {
                runCatching { cpuBooster.stop() }
                activeRequestId.compareAndSet(requestId, 0)
            }
        }
        activeTranscodeJob.set(job)
    }

    private fun sendDone(replyTo: Messenger, requestId: Int, result: Media3TurboResult) {
        val doneMsg = Message.obtain(null, MSG_DONE, requestId, 0).apply {
            data = Bundle().apply {
                putByteArray(KEY_RESULT_PAYLOAD, TurboIpcCodec.encodeResult(result))
            }
        }
        runCatching { replyTo.send(doneMsg) }
    }

    companion object {
        const val MSG_TRANSCODE = 1
        const val MSG_CANCEL = 2
        const val MSG_QUERY_LIVE_CPU = 3

        const val MSG_PLAN_RESOLVED = 101
        const val MSG_PROGRESS = 102
        const val MSG_DONE = 103
        const val MSG_QUERY_LIVE_CPU_REPLY = 104

        const val KEY_REQUEST_PAYLOAD = "turbo_req_payload"
        const val KEY_PLAN_PAYLOAD = "turbo_plan_payload"
        const val KEY_RESULT_PAYLOAD = "turbo_res_payload"
        const val KEY_LIVE_CPU_PAYLOAD = "turbo_cpu_payload"

        const val KEY_PROGRESS_PERCENT = "turbo_prog_pct"
        const val KEY_PROGRESS_ELAPSED_SEC = "turbo_prog_elapsed"
        const val KEY_PROGRESS_EFF_DUR_SEC = "turbo_prog_eff_dur"

        private const val PROGRESS_IPC_INTERVAL_MS = 200L
    }
}

/**
 * Bound-service IPC client for [RemoteTurboWorkerService] (`android:process=":turbo"`).
 *
 * Binds with `BIND_AUTO_CREATE | BIND_IMPORTANT` (giving `:turbo` `cpuset=/vip` with all 8 cores
 * unlocked), streams resolved bitrate plans, progress, and live CPU telemetry back to
 * `EncodingForegroundService`, routes instant cancellations via [cancelActive], and unbinds cleanly
 * on [Session.close].
 */
internal object RemoteTurboWorkerClient {

    private val activeSessionRef = AtomicReference<Session?>(null)

    fun cancelActive() {
        activeSessionRef.get()?.cancelCurrentTranscode()
    }

    internal data class TranscodeCallbacks(
        val onPlanResolved: (TurboBitratePlan, LiveCpuStatus?) -> Unit,
        val onProgress: (percent: Int, elapsedSec: Double, effectiveDurationSec: Double, remoteLiveCpu: LiveCpuStatus?) -> Unit,
        val completion: CompletableDeferred<Media3TurboResult>
    )

    class Session internal constructor(
        private val context: Context,
        private val remoteMessenger: Messenger,
        private val connection: ServiceConnection,
        private val replyThread: HandlerThread,
        private val replyMessenger: Messenger,
        private val activeCalls: ConcurrentHashMap<Int, TranscodeCallbacks>,
        private val pendingCpuQueries: ConcurrentHashMap<Int, CompletableDeferred<LiveCpuStatus?>>
    ) {
        private val closed = AtomicBoolean(false)
        private val nextRequestId = AtomicInteger(1)
        private val currentRequestId = AtomicInteger(0)

        fun isClosed(): Boolean = closed.get()

        suspend fun queryInitialLiveCpu(timeoutMs: Long = 1_500L): LiveCpuStatus? {
            if (closed.get()) return null
            val reqId = nextRequestId.getAndIncrement()
            val deferred = CompletableDeferred<LiveCpuStatus?>()
            pendingCpuQueries[reqId] = deferred
            return try {
                val msg = Message.obtain(null, RemoteTurboWorkerService.MSG_QUERY_LIVE_CPU, reqId, 0).apply {
                    replyTo = replyMessenger
                }
                remoteMessenger.send(msg)
                withTimeoutOrNull(timeoutMs) { deferred.await() }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            } finally {
                pendingCpuQueries.remove(reqId)
            }
        }

        suspend fun transcode(
            media: MediaInfo,
            config: ModeConfigState,
            outputFile: File,
            workDir: File,
            inputUriOverride: Uri?,
            onPlanResolved: (TurboBitratePlan, LiveCpuStatus?) -> Unit,
            onProgress: (percent: Int, elapsedSec: Double, effectiveDurationSec: Double, remoteLiveCpu: LiveCpuStatus?) -> Unit
        ): Media3TurboResult? {
            if (closed.get()) return null
            val reqId = nextRequestId.getAndIncrement()
            val completion = CompletableDeferred<Media3TurboResult>()
            var cuesFile: File? = null
            activeCalls[reqId] = TranscodeCallbacks(
                onPlanResolved = onPlanResolved,
                onProgress = onProgress,
                completion = completion
            )
            currentRequestId.set(reqId)
            return try {
                val hasHardsubCues = config.mode == ProcessingMode.EMBED_SUBTITLES &&
                    config.subtitleEmbedMode == SubtitleEmbedMode.HARDSUB &&
                    config.subtitleCues.isNotEmpty()
                val cuesPath = if (hasHardsubCues) {
                    val file = File(workDir, "turbo_cues_$reqId.bin")
                    TurboIpcCodec.writeSubtitleCuesFile(file, config.subtitleCues)
                    cuesFile = file
                    file.absolutePath
                } else {
                    null
                }
                val payload = TurboIpcCodec.encodeTranscodeRequest(
                    mediaUriString = media.uri.toString(),
                    media = media,
                    config = config,
                    outputFilePath = outputFile.absolutePath,
                    inputUriOverrideString = inputUriOverride?.toString(),
                    subtitleCuesFilePath = cuesPath
                )
                val msg = Message.obtain(null, RemoteTurboWorkerService.MSG_TRANSCODE, reqId, 0).apply {
                    replyTo = replyMessenger
                    data = Bundle().apply {
                        putByteArray(RemoteTurboWorkerService.KEY_REQUEST_PAYLOAD, payload)
                    }
                }
                remoteMessenger.send(msg)
                completion.await()
            } catch (ce: CancellationException) {
                cancelCall(reqId)
                throw ce
            } catch (_: Throwable) {
                null
            } finally {
                activeCalls.remove(reqId)
                currentRequestId.compareAndSet(reqId, 0)
                runCatching { cuesFile?.delete() }
            }
        }

        fun cancelCurrentTranscode() {
            cancelCall(currentRequestId.get())
        }

        private fun cancelCall(reqId: Int) {
            if (closed.get()) return
            val cancelMsg = Message.obtain(null, RemoteTurboWorkerService.MSG_CANCEL, reqId, 0)
            runCatching { remoteMessenger.send(cancelMsg) }
        }

        fun close() {
            if (!closed.compareAndSet(false, true)) return
            activeSessionRef.compareAndSet(this, null)
            cancelCall(0)
            activeCalls.values.forEach { cb ->
                if (!cb.completion.isCompleted) {
                    cb.completion.complete(Media3TurboResult(success = false, cancelled = true))
                }
            }
            activeCalls.clear()
            pendingCpuQueries.values.forEach { if (!it.isCompleted) it.complete(null) }
            pendingCpuQueries.clear()
            runCatching { context.unbindService(connection) }
            runCatching { replyThread.quitSafely() }
        }
    }

    suspend fun bind(context: Context, timeoutMs: Long = 3_500L): Session? {
        val appContext = context.applicationContext
        val connected = CompletableDeferred<Messenger?>()
        val activeCalls = ConcurrentHashMap<Int, TranscodeCallbacks>()
        val pendingCpuQueries = ConcurrentHashMap<Int, CompletableDeferred<LiveCpuStatus?>>()
        val replyThread = HandlerThread("fflab-remote-turbo-client").apply { start() }
        val replyMessenger = Messenger(object : Handler(replyThread.looper) {
            override fun handleMessage(msg: Message) {
                val reqId = msg.arg1
                val bundle = msg.data
                when (msg.what) {
                    RemoteTurboWorkerService.MSG_PLAN_RESOLVED -> {
                        val cb = activeCalls[reqId] ?: return
                        val planBytes = bundle?.getByteArray(RemoteTurboWorkerService.KEY_PLAN_PAYLOAD) ?: return
                        val plan = runCatching { TurboIpcCodec.decodePlan(planBytes) }.getOrNull() ?: return
                        val liveCpu = bundle.getByteArray(RemoteTurboWorkerService.KEY_LIVE_CPU_PAYLOAD)
                            ?.let(TurboIpcCodec::decodeLiveCpuStatus)
                        cb.onPlanResolved(plan, liveCpu)
                    }
                    RemoteTurboWorkerService.MSG_PROGRESS -> {
                        val cb = activeCalls[reqId] ?: return
                        if (bundle == null) return
                        val pct = bundle.getInt(RemoteTurboWorkerService.KEY_PROGRESS_PERCENT, -1)
                        val elapsedSec = bundle.getDouble(RemoteTurboWorkerService.KEY_PROGRESS_ELAPSED_SEC, 0.0)
                        val effDur = bundle.getDouble(RemoteTurboWorkerService.KEY_PROGRESS_EFF_DUR_SEC, 0.0)
                        val liveCpu = bundle.getByteArray(RemoteTurboWorkerService.KEY_LIVE_CPU_PAYLOAD)
                            ?.let(TurboIpcCodec::decodeLiveCpuStatus)
                        cb.onProgress(pct, elapsedSec, effDur, liveCpu)
                    }
                    RemoteTurboWorkerService.MSG_DONE -> {
                        val cb = activeCalls.remove(reqId) ?: return
                        val resBytes = bundle?.getByteArray(RemoteTurboWorkerService.KEY_RESULT_PAYLOAD)
                        val decoded = resBytes?.let { runCatching { TurboIpcCodec.decodeResult(it) }.getOrNull() }
                            ?: Media3TurboResult(
                                success = false,
                                errorCodeName = "TURBO_IPC_DECODE_ERROR",
                                errorDetail = "Missing turbo transcode result payload"
                            )
                        cb.completion.complete(decoded)
                    }
                    RemoteTurboWorkerService.MSG_QUERY_LIVE_CPU_REPLY -> {
                        val waiter = pendingCpuQueries.remove(reqId) ?: return
                        val liveCpu = bundle?.getByteArray(RemoteTurboWorkerService.KEY_LIVE_CPU_PAYLOAD)
                            ?.let(TurboIpcCodec::decodeLiveCpuStatus)
                        waiter.complete(liveCpu)
                    }
                }
            }
        })

        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                connected.complete(service?.let { Messenger(it) })
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                if (!connected.isCompleted) {
                    connected.complete(null)
                }
                activeCalls.values.forEach { cb ->
                    if (!cb.completion.isCompleted) {
                        cb.completion.complete(
                            Media3TurboResult(
                                success = false,
                                cancelled = false,
                                errorCodeName = "TURBO_WORKER_DISCONNECTED",
                                errorDetail = "Hardware turbo worker process disconnected unexpectedly"
                            )
                        )
                    }
                }
                activeCalls.clear()
                pendingCpuQueries.values.forEach { if (!it.isCompleted) it.complete(null) }
                pendingCpuQueries.clear()
            }
        }

        val intent = Intent(appContext, RemoteTurboWorkerService::class.java)
        val bound = runCatching {
            appContext.bindService(
                intent,
                connection,
                Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT
            )
        }.getOrDefault(false)
        if (!bound) {
            runCatching { replyThread.quitSafely() }
            return null
        }

        return try {
            val messenger = withTimeoutOrNull(timeoutMs) { connected.await() }
            if (messenger == null) {
                runCatching { appContext.unbindService(connection) }
                runCatching { replyThread.quitSafely() }
                null
            } else {
                val session = Session(
                    context = appContext,
                    remoteMessenger = messenger,
                    connection = connection,
                    replyThread = replyThread,
                    replyMessenger = replyMessenger,
                    activeCalls = activeCalls,
                    pendingCpuQueries = pendingCpuQueries
                )
                activeSessionRef.set(session)
                session
            }
        } catch (ce: CancellationException) {
            runCatching { appContext.unbindService(connection) }
            runCatching { replyThread.quitSafely() }
            throw ce
        } catch (_: Throwable) {
            runCatching { appContext.unbindService(connection) }
            runCatching { replyThread.quitSafely() }
            null
        }
    }
}
