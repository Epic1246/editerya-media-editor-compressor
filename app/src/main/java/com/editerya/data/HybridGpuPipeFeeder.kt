package com.editerya.data

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLES30
import android.opengl.Matrix
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.view.Surface
import com.editerya.domain.HdrSdrColorScience
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min

/**
 * Deterministic VFR -> CFR frame pacer for rawvideo pipe feeds (`-f rawvideo -r targetFps`).
 *
 * Rawvideo carries no per-frame PTS, so frame `k` is placed at `t_k = k / targetFps`.
 * - Drops excess frames when source cadence exceeds `targetFps` (e.g. 60 -> 30 fps).
 * - Duplicates the current rendered NV12 frame across VFR pauses so audio/video stay in exact
 *   sync over multi-minute phone recordings.
 * - Strictly deterministic across Pass 1 and Pass 2 of 2-Pass ABR encoding.
 */
internal class CfrPipePacer(
    targetFps: Double,
    private val maxRepeatPerGap: Int = 15
) {
    private val stepUs: Double = 1_000_000.0 / targetFps.coerceIn(1.0, 240.0)
    private val halfStepUs: Double = stepUs * 0.5
    private var started = false
    private var nextEmitPtsUs = 0.0
    var totalEmittedFrames: Long = 0L
        private set

    fun computeEmitCount(normalizedPtsUs: Long): Int {
        val pts = normalizedPtsUs.coerceAtLeast(0L).toDouble()
        if (!started) {
            started = true
            nextEmitPtsUs = pts + stepUs
            totalEmittedFrames = 1L
            return 1
        }
        if (pts < nextEmitPtsUs - halfStepUs) {
            return 0
        }
        var count = 0
        while (nextEmitPtsUs <= pts + halfStepUs && count < maxRepeatPerGap) {
            count++
            nextEmitPtsUs += stepUs
        }
        if (count == 0) {
            count = 1
            nextEmitPtsUs += stepUs
        }
        // Re-anchor cleanly if an extreme timestamp discontinuity exceeded maxRepeatPerGap
        if (nextEmitPtsUs < pts - stepUs) {
            nextEmitPtsUs = pts + stepUs
        }
        totalEmittedFrames += count.toLong()
        return count
    }

    fun reset() {
        started = false
        nextEmitPtsUs = 0.0
        totalEmittedFrames = 0L
    }
}

data class HybridGpuPipeConfig(
    val outputWidth: Int,
    val outputHeight: Int,
    val targetFps: Double,
    val sourceIsHlg: Boolean,
    val sourceColorRangeFull: Boolean,
    val hdrPeakNits: Double,
    val ditherStrength: Float = 0.0f,
    val clipStartUs: Long? = null,
    val clipEndUs: Long? = null
)

data class HybridGpuPipeResult(
    val success: Boolean,
    val cancelled: Boolean = false,
    val framesWritten: Long = 0L,
    val errorDetail: String? = null
)

/**
 * Katman 1 Hybrid GPU -> Raw NV12 Pipe Feeder for FFmpeg HDR -> 8-Bit SDR encoding.
 *
 * Runs strictly as a lightweight decoder-only + OpenGL ES 3.0 shader component inside `:encoder`
 * (never moving `Media3TurboEngine` out of `:turbo`):
 * 1. Decodes HDR (PQ/HLG) source frames via Android hardware `MediaCodec` decoder -> `SurfaceTexture`.
 * 2. Pass A: Runs the exact shared [HdrSdrColorScience.STUDIO_HDR_TO_SDR_GLSL_FUNCTIONS] BT.2390-9
 *    ES 3.0 shader (pixel-identical to `DirectMediaCodecTranscoder`, with `ditherStrength = 0.0f`
 *    on Target-Size and `< 8 Mbps` jobs) into an `RGBA8` target-resolution FBO (including source
 *    rotation handling + free GPU bilinear downscaling).
 * 3. Pass B: Packs BT.709 Limited Range `NV12` (`W * H * 3 / 2` bytes — 62.5% smaller than RGBA8888)
 *    directly on GPU into a `(W/4) x (H*3/2)` `RGBA8` FBO with top-down row ordering.
 * 4. Streams packed NV12 frames asynchronously via double-buffered `GL_PIXEL_PACK_BUFFER` (PBO)
 *    and [CfrPipePacer] into a kernel Unix pipe (`ParcelFileDescriptor.createPipe()`) read by
 *    FFmpeg (`-f rawvideo -pix_fmt nv12 -s WxH -r FPS -i pipe:<fd>`).
 *
 * Any hardware-decoder, EGL, PBO, or pipe failure cleanly releases all resources and returns
 * `success = false` so the caller falls back silently to Katman 2 (33^3 `.cube` LUT).
 */
object HybridGpuPipeFeeder {

    private const val TIMEOUT_US = 10_000L
    private const val EGL_OPENGL_ES3_BIT = 0x0040
    private const val PIPE_WRITE_CHUNK_BYTES = 64 * 1024

    /**
     * Fast (~10-25ms) pre-check verifying that the source container & video track can be decoded
     * by a non-software Android hardware `MediaCodec` decoder before attempting Katman 1.
     */
    fun canHardwareDecodeHdr(context: Context, sourceUri: Uri): Boolean {
        var extractor: MediaExtractor? = null
        var pfd: ParcelFileDescriptor? = null
        return try {
            val (ext, fd) = openExtractor(context, sourceUri)
            extractor = ext
            pfd = fd
            val vIdx = findVideoTrack(ext)
            if (vIdx < 0) return false
            val fmt = ext.getTrackFormat(vIdx)
            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: return false
            val w = if (fmt.containsKey(MediaFormat.KEY_WIDTH)) {
                runCatching { fmt.getInteger(MediaFormat.KEY_WIDTH) }.getOrDefault(0)
            } else 0
            val h = if (fmt.containsKey(MediaFormat.KEY_HEIGHT)) {
                runCatching { fmt.getInteger(MediaFormat.KEY_HEIGHT) }.getOrDefault(0)
            } else 0
            if (w < 16 || h < 16) return false

            val codecList = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            codecList.codecInfos.any { info ->
                if (info.isEncoder) return@any false
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && info.isSoftwareOnly) return@any false
                if (info.name.startsWith("OMX.google.", ignoreCase = true) ||
                    info.name.startsWith("c2.android.", ignoreCase = true)
                ) return@any false
                if (!info.supportedTypes.any { it.equals(mime, ignoreCase = true) }) return@any false
                val vc = runCatching { info.getCapabilitiesForType(mime)?.videoCapabilities }.getOrNull()
                vc == null || runCatching {
                    vc.isSizeSupported(w, h) || vc.isSizeSupported(h, w)
                }.getOrDefault(true)
            }
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { extractor?.release() }
            runCatching { pfd?.close() }
        }
    }

    /**
     * Decodes [sourceUri], runs the Studio BT.2390-9 ES 3.0 GPU shader + GPU NV12 packer, and
     * streams CFR-paced NV12 frames into [writePfd] until EOS, cancellation, or error.
     * Always closes [writePfd] in `finally` so FFmpeg receives clean EOF and never hangs.
     */
    fun feedPipe(
        context: Context,
        sourceUri: Uri,
        config: HybridGpuPipeConfig,
        writePfd: ParcelFileDescriptor,
        cancelFlag: AtomicBoolean
    ): HybridGpuPipeResult {
        if (config.outputWidth < 16 || config.outputHeight < 16 ||
            config.outputWidth % 4 != 0 || config.outputHeight % 2 != 0
        ) {
            runCatching { writePfd.close() }
            return HybridGpuPipeResult(
                success = false,
                errorDetail = "Invalid NV12 pipe dimensions ${config.outputWidth}x${config.outputHeight}"
            )
        }

        var extractor: MediaExtractor? = null
        var srcPfd: ParcelFileDescriptor? = null
        var decoder: MediaCodec? = null
        var renderer: OffscreenHdrToNv12Renderer? = null
        var pipeOut: FileOutputStream? = null

        try {
            if (cancelFlag.get()) {
                return HybridGpuPipeResult(success = false, cancelled = true)
            }

            val (ext, fd) = openExtractor(context, sourceUri)
            extractor = ext
            srcPfd = fd
            val videoIdx = findVideoTrack(ext)
            if (videoIdx < 0) {
                return HybridGpuPipeResult(success = false, errorDetail = "No video track found")
            }

            val inFmt = ext.getTrackFormat(videoIdx)
            val mime = inFmt.getString(MediaFormat.KEY_MIME)
                ?: return HybridGpuPipeResult(success = false, errorDetail = "Missing video MIME")
            val srcCodedW = if (inFmt.containsKey(MediaFormat.KEY_WIDTH)) {
                runCatching { inFmt.getInteger(MediaFormat.KEY_WIDTH) }.getOrDefault(config.outputWidth)
            } else config.outputWidth
            val srcCodedH = if (inFmt.containsKey(MediaFormat.KEY_HEIGHT)) {
                runCatching { inFmt.getInteger(MediaFormat.KEY_HEIGHT) }.getOrDefault(config.outputHeight)
            } else config.outputHeight
            val rotation = resolveVideoRotation(context, sourceUri, inFmt)

            var initialIsHlg = config.sourceIsHlg
            var initialFullRange = config.sourceColorRangeFull
            if (inFmt.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
                val ct = runCatching { inFmt.getInteger(MediaFormat.KEY_COLOR_TRANSFER) }.getOrNull()
                if (ct == MediaFormat.COLOR_TRANSFER_HLG) initialIsHlg = true
                else if (ct == MediaFormat.COLOR_TRANSFER_ST2084) initialIsHlg = false
            }
            if (inFmt.containsKey(MediaFormat.KEY_COLOR_RANGE)) {
                val cr = runCatching { inFmt.getInteger(MediaFormat.KEY_COLOR_RANGE) }.getOrNull()
                if (cr == MediaFormat.COLOR_RANGE_FULL) initialFullRange = true
                else if (cr == MediaFormat.COLOR_RANGE_LIMITED) initialFullRange = false
            }

            // Clear decoder KEY_ROTATION so SurfaceTexture does not auto-rotate before our uMVPMatrix
            if (rotation != 0) {
                runCatching { inFmt.setInteger(MediaFormat.KEY_ROTATION, 0) }
            }

            val glRenderer = OffscreenHdrToNv12Renderer(
                outWidth = config.outputWidth,
                outHeight = config.outputHeight,
                sourceCodedWidth = srcCodedW,
                sourceCodedHeight = srcCodedH,
                rotationDegrees = rotation,
                isHlg = initialIsHlg,
                isFullRange = initialFullRange,
                hdrPeakNits = config.hdrPeakNits.toFloat().coerceIn(300f, 4000f),
                ditherStrength = config.ditherStrength
            )
            renderer = glRenderer

            val dec = createPreferredHwDecoder(mime)
            decoder = dec
            dec.configure(inFmt, glRenderer.decoderSurface, null, 0)
            dec.start()

            ext.selectTrack(videoIdx)
            val clipStartUs = config.clipStartUs?.coerceAtLeast(0L) ?: 0L
            val clipEndUs = config.clipEndUs
            if (clipStartUs > 0L) {
                ext.seekTo(clipStartUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            }

            pipeOut = FileOutputStream(writePfd.fileDescriptor)
            val pacer = CfrPipePacer(targetFps = config.targetFps)
            val decInfo = MediaCodec.BufferInfo()
            val frameSizeBytes = config.outputWidth * config.outputHeight * 3 / 2
            val transferBuf = ByteArray(frameSizeBytes)

            var inputDone = false
            var decoderDone = false
            var firstKeptRawPtsUs = Long.MIN_VALUE
            var hasPendingPbo = false
            var pendingPboIndex = 0
            var pendingRepeatCount = 0
            var writePboIndex = 0
            var framesWritten = 0L

            fun writeFrameBytesRepeated(bytes: ByteArray, repeatCount: Int) {
                val out = pipeOut ?: return
                repeat(repeatCount) {
                    if (cancelFlag.get()) return
                    var offset = 0
                    while (offset < bytes.size && !cancelFlag.get()) {
                        val chunk = min(PIPE_WRITE_CHUNK_BYTES, bytes.size - offset)
                        out.write(bytes, offset, chunk)
                        offset += chunk
                    }
                    framesWritten++
                }
            }

            while (!decoderDone && !cancelFlag.get()) {
                if (!inputDone) {
                    val inIdx = dec.dequeueInputBuffer(TIMEOUT_US)
                    if (inIdx >= 0) {
                        val inBuf = dec.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            val sz = ext.readSampleData(inBuf, 0)
                            val pts = ext.sampleTime
                            if (sz < 0 || (clipEndUs != null && pts > clipEndUs + 500_000L)) {
                                dec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                val flags = if ((ext.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                                    MediaCodec.BUFFER_FLAG_KEY_FRAME
                                } else 0
                                dec.queueInputBuffer(inIdx, 0, sz, pts.coerceAtLeast(0L), flags)
                                ext.advance()
                            }
                        }
                    }
                }

                val outIdx = dec.dequeueOutputBuffer(decInfo, TIMEOUT_US)
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val decFmt = dec.outputFormat
                    val ct = if (decFmt.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
                        runCatching { decFmt.getInteger(MediaFormat.KEY_COLOR_TRANSFER) }.getOrNull()
                    } else null
                    val cr = if (decFmt.containsKey(MediaFormat.KEY_COLOR_RANGE)) {
                        runCatching { decFmt.getInteger(MediaFormat.KEY_COLOR_RANGE) }.getOrNull()
                    } else null
                    glRenderer.updateRuntimeColorParams(ct, cr)
                } else if (outIdx >= 0) {
                    val isEos = (decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    val rawPtsUs = decInfo.presentationTimeUs
                    val inWindow = decInfo.size > 0 &&
                        (clipStartUs <= 0L || rawPtsUs >= clipStartUs) &&
                        (clipEndUs == null || rawPtsUs <= clipEndUs)

                    var emitCount = 0
                    if (inWindow) {
                        if (firstKeptRawPtsUs == Long.MIN_VALUE) {
                            firstKeptRawPtsUs = if (clipStartUs > 0L) min(rawPtsUs, clipStartUs) else rawPtsUs
                        }
                        val normalizedPts = (rawPtsUs - firstKeptRawPtsUs).coerceAtLeast(0L)
                        emitCount = pacer.computeEmitCount(normalizedPts)
                    }

                    val shouldRender = emitCount > 0
                    dec.releaseOutputBuffer(outIdx, shouldRender)

                    if (shouldRender) {
                        glRenderer.awaitNewImage()
                        glRenderer.renderFrameToNv12Fbo()
                        if (glRenderer.usePbo) {
                            // Kick off async DMA into current PBO
                            glRenderer.kickOffPboRead(writePboIndex)
                            // Drain previous frame's PBO while GPU fills current PBO
                            if (hasPendingPbo) {
                                glRenderer.readPboInto(pendingPboIndex, transferBuf)
                                writeFrameBytesRepeated(transferBuf, pendingRepeatCount)
                            }
                            hasPendingPbo = true
                            pendingPboIndex = writePboIndex
                            pendingRepeatCount = emitCount
                            writePboIndex = 1 - writePboIndex
                        } else {
                            glRenderer.readSyncInto(transferBuf)
                            writeFrameBytesRepeated(transferBuf, emitCount)
                        }
                    }

                    if (isEos) {
                        decoderDone = true
                    }
                }
            }

            // Flush last pending PBO frame at clean EOS
            if (!cancelFlag.get() && hasPendingPbo) {
                glRenderer.readPboInto(pendingPboIndex, transferBuf)
                writeFrameBytesRepeated(transferBuf, pendingRepeatCount)
            }

            runCatching { pipeOut?.flush() }

            if (cancelFlag.get()) {
                return HybridGpuPipeResult(success = false, cancelled = true, framesWritten = framesWritten)
            }
            if (framesWritten <= 0L) {
                return HybridGpuPipeResult(
                    success = false,
                    framesWritten = 0L,
                    errorDetail = "Hybrid GPU feeder produced zero frames"
                )
            }
            return HybridGpuPipeResult(success = true, framesWritten = framesWritten)
        } catch (t: Throwable) {
            if (cancelFlag.get()) {
                return HybridGpuPipeResult(success = false, cancelled = true)
            }
            return HybridGpuPipeResult(
                success = false,
                errorDetail = "${t.javaClass.simpleName}: ${t.message.orEmpty()}"
            )
        } finally {
            runCatching { pipeOut?.close() }
            runCatching { writePfd.close() }
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { renderer?.release() }
            runCatching { extractor?.release() }
            runCatching { srcPfd?.close() }
        }
    }

    private fun createPreferredHwDecoder(mime: String): MediaCodec {
        val hwName = runCatching {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            list.codecInfos.firstOrNull { info ->
                !info.isEncoder &&
                    !(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && info.isSoftwareOnly) &&
                    !info.name.startsWith("OMX.google.", ignoreCase = true) &&
                    !info.name.startsWith("c2.android.", ignoreCase = true) &&
                    info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
            }?.name
        }.getOrNull()
        return if (!hwName.isNullOrBlank()) {
            runCatching { MediaCodec.createByCodecName(hwName) }
                .getOrElse { MediaCodec.createDecoderByType(mime) }
        } else {
            MediaCodec.createDecoderByType(mime)
        }
    }

    private fun openExtractor(context: Context, uri: Uri): Pair<MediaExtractor, ParcelFileDescriptor?> {
        val extractor = MediaExtractor()
        try {
            if (uri.scheme.equals("file", ignoreCase = true) && !uri.path.isNullOrBlank()) {
                extractor.setDataSource(uri.path!!)
                return extractor to null
            }
            val pfd = runCatching { context.contentResolver.openFileDescriptor(uri, "r") }.getOrNull()
            if (pfd != null) {
                try {
                    extractor.setDataSource(pfd.fileDescriptor)
                    return extractor to pfd
                } catch (_: Throwable) {
                    runCatching { pfd.close() }
                }
            }
            extractor.setDataSource(context, uri, null)
            return extractor to null
        } catch (t: Throwable) {
            runCatching { extractor.release() }
            throw t
        }
    }

    private fun findVideoTrack(extractor: MediaExtractor): Int {
        for (i in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("video/")) return i
        }
        return -1
    }

    private fun resolveVideoRotation(context: Context, uri: Uri, format: MediaFormat): Int {
        if (format.containsKey(MediaFormat.KEY_ROTATION)) {
            val r = runCatching { format.getInteger(MediaFormat.KEY_ROTATION) }.getOrNull()
            if (r != null) return ((r % 360) + 360) % 360
        }
        val retriever = MediaMetadataRetriever()
        return try {
            if (uri.scheme.equals("file", ignoreCase = true) && !uri.path.isNullOrBlank()) {
                retriever.setDataSource(uri.path)
            } else {
                val pfd = runCatching { context.contentResolver.openFileDescriptor(uri, "r") }.getOrNull()
                if (pfd != null) {
                    pfd.use { retriever.setDataSource(it.fileDescriptor) }
                } else {
                    retriever.setDataSource(context, uri)
                }
            }
            val r = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            ((r % 360) + 360) % 360
        } catch (_: Throwable) {
            0
        } finally {
            runCatching { retriever.release() }
        }
    }

    /**
     * Headless OpenGL ES 3.0 two-pass GPU renderer:
     * - Pass A: External OES/YUV HDR texture -> Studio BT.2390-9 BT.709 SDR RGBA8 FBO (`W x H`)
     * - Pass B: BT.709 SDR RGBA8 FBO -> BT.709 Limited Packed NV12 RGBA8 FBO (`(W/4) x (H*3/2)`)
     * - Readback: Double-buffered `GL_PIXEL_PACK_BUFFER` (PBO) with clean synchronous fallback.
     */
    private class OffscreenHdrToNv12Renderer(
        private val outWidth: Int,
        private val outHeight: Int,
        sourceCodedWidth: Int,
        sourceCodedHeight: Int,
        rotationDegrees: Int,
        isHlg: Boolean,
        isFullRange: Boolean,
        private val hdrPeakNits: Float,
        private val ditherStrength: Float
    ) : SurfaceTexture.OnFrameAvailableListener {

        private val nv12TexWidth: Int = outWidth / 4
        private val nv12TexHeight: Int = outHeight + outHeight / 2
        private val frameSizeBytes: Int = outWidth * outHeight * 3 / 2

        @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
        private val frameSyncObject = Object()
        private var frameAvailable = false
        private val callbackThread = HandlerThread(
            "HybridPipe-SurfaceTex",
            Process.THREAD_PRIORITY_DEFAULT
        ).apply { start() }
        private val callbackHandler = Handler(callbackThread.looper)

        private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
        private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
        private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

        private val quadVertices: FloatBuffer = ByteBuffer
            .allocateDirect(20 * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(
                    floatArrayOf(
                        -1f, -1f, 0f, 0f, 0f,
                        1f, -1f, 0f, 1f, 0f,
                        -1f, 1f, 0f, 0f, 1f,
                        1f, 1f, 0f, 1f, 1f
                    )
                )
                position(0)
            }

        private val mvpMatrix = FloatArray(16).apply {
            Matrix.setIdentityM(this, 0)
            if (rotationDegrees != 0) {
                Matrix.setRotateM(this, 0, -rotationDegrees.toFloat(), 0f, 0f, 1f)
            }
        }
        private val stMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }

        @Volatile
        private var activeColorModeInt: Int = if (isHlg) 2 else 1

        @Volatile
        private var activeFullRange: Boolean = isFullRange

        private var usesYuvSampler = false
        private var extTexId = 0
        private var rgbTexId = 0
        private var rgbFboId = 0
        private var nv12TexId = 0
        private var nv12FboId = 0
        private var hdrProgram = 0
        private var nv12Program = 0
        private val pboIds = IntArray(2)
        var usePbo: Boolean = false
            private set
        private var syncFallbackBuf: ByteBuffer? = null

        private val hdrPosHandle: Int
        private val hdrTexHandle: Int
        private val hdrMvpHandle: Int
        private val hdrStHandle: Int
        private val hdrSamplerHandle: Int
        private val hdrYuvMatrixHandle: Int
        private val hdrYuvOffsetHandle: Int
        private val hdrColorModeHandle: Int
        private val hdrPeakNitsHandle: Int
        private val hdrDitherHandle: Int

        private val nv12PosHandle: Int
        private val nv12SamplerHandle: Int
        private val nv12WidthHandle: Int
        private val nv12HeightHandle: Int

        private var surfaceTextureRef: SurfaceTexture? = null
        private var decoderSurfaceRef: Surface? = null
        val decoderSurface: Surface
            get() = requireNotNull(decoderSurfaceRef) { "Decoder surface not initialized" }

        init {
            try {
                // 1. Headless OpenGL ES 3.0 Pbuffer EGL context
                eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
                require(eglDisplay != EGL14.EGL_NO_DISPLAY) { "Unable to get EGL14 display" }
                val version = IntArray(2)
                require(EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) { "Unable to initialize EGL14" }

                val cfgAttribs = intArrayOf(
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                    EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_NONE
                )
                val configs = arrayOfNulls<EGLConfig>(1)
                val numCfg = IntArray(1)
                require(
                    EGL14.eglChooseConfig(eglDisplay, cfgAttribs, 0, configs, 0, 1, numCfg, 0) &&
                        numCfg[0] > 0 && configs[0] != null
                ) { "Unable to choose ES 3.0 Pbuffer EGLConfig" }

                eglContext = EGL14.eglCreateContext(
                    eglDisplay,
                    configs[0],
                    EGL14.EGL_NO_CONTEXT,
                    intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE),
                    0
                )
                require(eglContext != EGL14.EGL_NO_CONTEXT) { "Unable to create ES 3.0 EGLContext" }

                eglSurface = EGL14.eglCreatePbufferSurface(
                    eglDisplay,
                    configs[0],
                    intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE),
                    0
                )
                require(eglSurface != EGL14.EGL_NO_SURFACE) { "Unable to create Pbuffer EGLSurface" }
                require(EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                    "eglMakeCurrent failed"
                }

                // 2. Compile Pass A (Studio BT.2390 HDR -> BT.709 SDR) & Pass B (RGB -> BT.709 Limited NV12).
                // STRICT COLOR INVARIANT: Require raw YUV sampling via GL_EXT_YUV_target; NEVER fall back
                // to samplerExternalOES (where Adreno/Mali drivers already convert/tone-map HDR -> 8-bit RGB,
                // causing severe double tone-mapping). Failing cleanly here triggers Katman 2 16-bit CPU LUT.
                val glExts = runCatching { GLES20.glGetString(GLES20.GL_EXTENSIONS) }.getOrNull().orEmpty()
                require(glExts.contains("GL_EXT_YUV_target")) {
                    "GL_EXT_YUV_target unavailable; falling back to 16-bit CPU LUT to prevent OES double tone-mapping"
                }
                hdrProgram = runCatching {
                    createProgram(VERTEX_SHADER_ES3, FRAGMENT_SHADER_HDR_YUV_ES3_MEDIA3).also {
                        usesYuvSampler = true
                    }
                }.recoverCatching {
                    createProgram(VERTEX_SHADER_ES3, FRAGMENT_SHADER_HDR_YUV_ES3).also {
                        usesYuvSampler = true
                    }
                }.recoverCatching {
                    createProgram(VERTEX_SHADER_ES3, FRAGMENT_SHADER_HDR_YUV_ES3_ALT).also {
                        usesYuvSampler = true
                    }
                }.getOrElse { err ->
                    throw IllegalStateException("GL_EXT_YUV_target shader compile/link failed; falling back to 16-bit CPU LUT", err)
                }
                hdrPosHandle = GLES20.glGetAttribLocation(hdrProgram, "aPosition")
                hdrTexHandle = GLES20.glGetAttribLocation(hdrProgram, "aTextureCoord")
                hdrMvpHandle = GLES20.glGetUniformLocation(hdrProgram, "uMVPMatrix")
                hdrStHandle = GLES20.glGetUniformLocation(hdrProgram, "uSTMatrix")
                hdrSamplerHandle = GLES20.glGetUniformLocation(hdrProgram, "sTexture")
                hdrYuvMatrixHandle = GLES20.glGetUniformLocation(hdrProgram, "uYuvToRgbMatrix")
                hdrYuvOffsetHandle = GLES20.glGetUniformLocation(hdrProgram, "uYuvOffset")
                hdrColorModeHandle = GLES20.glGetUniformLocation(hdrProgram, "uColorMode")
                hdrPeakNitsHandle = GLES20.glGetUniformLocation(hdrProgram, "uPeakNits")
                hdrDitherHandle = GLES20.glGetUniformLocation(hdrProgram, "uDitherStrength")

                nv12Program = createProgram(VERTEX_SHADER_NV12_ES3, FRAGMENT_SHADER_RGB_TO_NV12_ES3)
                nv12PosHandle = GLES20.glGetAttribLocation(nv12Program, "aPosition")
                nv12SamplerHandle = GLES20.glGetUniformLocation(nv12Program, "uRgbTex")
                nv12WidthHandle = GLES20.glGetUniformLocation(nv12Program, "uWidth")
                nv12HeightHandle = GLES20.glGetUniformLocation(nv12Program, "uHeight")

                // 3. External OES texture for hardware MediaCodec decoder
                val texArr = IntArray(3)
                GLES20.glGenTextures(3, texArr, 0)
                extTexId = texArr[0]
                rgbTexId = texArr[1]
                nv12TexId = texArr[2]

                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, extTexId)
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

                // 4. Pass A FBO (outWidth x outHeight RGBA8, GL_LINEAR for Pass B chroma 2x2 fetch)
                val fbos = IntArray(2)
                GLES20.glGenFramebuffers(2, fbos, 0)
                rgbFboId = fbos[0]
                nv12FboId = fbos[1]

                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, rgbTexId)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexImage2D(
                    GLES20.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8,
                    outWidth, outHeight, 0,
                    GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null
                )
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, rgbFboId)
                GLES20.glFramebufferTexture2D(
                    GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                    GLES20.GL_TEXTURE_2D, rgbTexId, 0
                )
                require(GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) == GLES20.GL_FRAMEBUFFER_COMPLETE) {
                    "RGB FBO incomplete"
                }

                // 5. Pass B FBO (nv12TexWidth x nv12TexHeight RGBA8)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, nv12TexId)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexImage2D(
                    GLES20.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8,
                    nv12TexWidth, nv12TexHeight, 0,
                    GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null
                )
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, nv12FboId)
                GLES20.glFramebufferTexture2D(
                    GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                    GLES20.GL_TEXTURE_2D, nv12TexId, 0
                )
                require(GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) == GLES20.GL_FRAMEBUFFER_COMPLETE) {
                    "NV12 FBO incomplete"
                }

                // 6. Double-buffered Pixel Pack Buffers (PBOs) for stall-free async GPU DMA
                GLES30.glPixelStorei(GLES30.GL_PACK_ALIGNMENT, 1)
                GLES30.glGenBuffers(2, pboIds, 0)
                if (pboIds[0] != 0 && pboIds[1] != 0) {
                    for (id in pboIds) {
                        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, id)
                        GLES30.glBufferData(
                            GLES30.GL_PIXEL_PACK_BUFFER,
                            frameSizeBytes,
                            null,
                            GLES30.GL_STREAM_READ
                        )
                    }
                    GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
                    usePbo = (GLES20.glGetError() == GLES20.GL_NO_ERROR)
                }

                // 7. Decoder SurfaceTexture sized to native coded dimensions (preserves DMA-BUF stride)
                val st = SurfaceTexture(extTexId).apply {
                    setDefaultBufferSize(max(16, sourceCodedWidth), max(16, sourceCodedHeight))
                    setOnFrameAvailableListener(this@OffscreenHdrToNv12Renderer, callbackHandler)
                }
                surfaceTextureRef = st
                decoderSurfaceRef = Surface(st)
            } catch (t: Throwable) {
                runCatching { release() }
                throw t
            }
        }

        fun updateRuntimeColorParams(colorTransfer: Int?, colorRange: Int?) {
            if (colorTransfer == MediaFormat.COLOR_TRANSFER_HLG) {
                activeColorModeInt = 2
            } else if (colorTransfer == MediaFormat.COLOR_TRANSFER_ST2084) {
                activeColorModeInt = 1
            }
            if (colorRange == MediaFormat.COLOR_RANGE_FULL) {
                activeFullRange = true
            } else if (colorRange == MediaFormat.COLOR_RANGE_LIMITED) {
                activeFullRange = false
            }
        }

        override fun onFrameAvailable(st: SurfaceTexture?) {
            synchronized(frameSyncObject) {
                frameAvailable = true
                frameSyncObject.notifyAll()
            }
        }

        fun awaitNewImage(timeoutMs: Long = 2_500L) {
            synchronized(frameSyncObject) {
                val deadline = SystemClock.elapsedRealtime() + timeoutMs
                while (!frameAvailable) {
                    val remaining = deadline - SystemClock.elapsedRealtime()
                    if (remaining <= 0L) {
                        throw RuntimeException("HybridGpuPipe SurfaceTexture frame wait timed out")
                    }
                    frameSyncObject.wait(remaining)
                }
                frameAvailable = false
            }
            surfaceTextureRef?.updateTexImage()
        }

        fun renderFrameToNv12Fbo() {
            surfaceTextureRef?.getTransformMatrix(stMatrix)

            // Pass A: HDR external texture -> BT.709 SDR RGBA8 FBO (with rotation & GPU downscale)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, rgbFboId)
            GLES20.glViewport(0, 0, outWidth, outHeight)
            GLES20.glUseProgram(hdrProgram)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, extTexId)
            if (hdrSamplerHandle >= 0) GLES20.glUniform1i(hdrSamplerHandle, 0)
            if (usesYuvSampler && hdrYuvMatrixHandle >= 0) {
                val matrix = if (activeFullRange) {
                    HdrSdrColorScience.BT2020_FULL_RANGE_YUV_TO_RGB
                } else {
                    HdrSdrColorScience.BT2020_LIMITED_RANGE_YUV_TO_RGB
                }
                GLES20.glUniformMatrix3fv(hdrYuvMatrixHandle, 1, false, matrix, 0)
                if (hdrYuvOffsetHandle >= 0) {
                    val yOff = if (activeFullRange) 0.0f else (64.0f / 1023.0f)
                    val uvOff = 512.0f / 1023.0f
                    GLES20.glUniform3f(hdrYuvOffsetHandle, yOff, uvOff, uvOff)
                }
            }
            if (hdrColorModeHandle >= 0) GLES20.glUniform1i(hdrColorModeHandle, activeColorModeInt)
            if (hdrPeakNitsHandle >= 0) GLES20.glUniform1f(hdrPeakNitsHandle, hdrPeakNits)
            if (hdrDitherHandle >= 0) GLES20.glUniform1f(hdrDitherHandle, ditherStrength)

            quadVertices.position(0)
            GLES20.glVertexAttribPointer(hdrPosHandle, 3, GLES20.GL_FLOAT, false, 20, quadVertices)
            GLES20.glEnableVertexAttribArray(hdrPosHandle)
            quadVertices.position(3)
            GLES20.glVertexAttribPointer(hdrTexHandle, 2, GLES20.GL_FLOAT, false, 20, quadVertices)
            GLES20.glEnableVertexAttribArray(hdrTexHandle)
            GLES20.glUniformMatrix4fv(hdrMvpHandle, 1, false, mvpMatrix, 0)
            GLES20.glUniformMatrix4fv(hdrStHandle, 1, false, stMatrix, 0)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            // Pass B: BT.709 SDR RGBA8 FBO -> BT.709 Limited NV12 FBO (top-down row order)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, nv12FboId)
            GLES20.glViewport(0, 0, nv12TexWidth, nv12TexHeight)
            GLES20.glUseProgram(nv12Program)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, rgbTexId)
            if (nv12SamplerHandle >= 0) GLES20.glUniform1i(nv12SamplerHandle, 0)
            if (nv12WidthHandle >= 0) GLES20.glUniform1f(nv12WidthHandle, outWidth.toFloat())
            if (nv12HeightHandle >= 0) GLES20.glUniform1f(nv12HeightHandle, outHeight.toFloat())

            quadVertices.position(0)
            GLES20.glVertexAttribPointer(nv12PosHandle, 3, GLES20.GL_FLOAT, false, 20, quadVertices)
            GLES20.glEnableVertexAttribArray(nv12PosHandle)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        }

        fun kickOffPboRead(pboIndex: Int) {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, nv12FboId)
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pboIds[pboIndex])
            GLES30.glReadPixels(
                0, 0, nv12TexWidth, nv12TexHeight,
                GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, 0
            )
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
        }

        fun readPboInto(pboIndex: Int, dst: ByteArray) {
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pboIds[pboIndex])
            val mapped = GLES30.glMapBufferRange(
                GLES30.GL_PIXEL_PACK_BUFFER,
                0,
                frameSizeBytes,
                GLES30.GL_MAP_READ_BIT
            ) as? ByteBuffer
            if (mapped != null) {
                try {
                    mapped.position(0)
                    mapped.get(dst, 0, min(frameSizeBytes, dst.size))
                } finally {
                    GLES30.glUnmapBuffer(GLES30.GL_PIXEL_PACK_BUFFER)
                    GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
                }
            } else {
                GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
                // Rare driver returned null from glMapBufferRange: disable PBO and read synchronously
                usePbo = false
                readSyncInto(dst)
            }
        }

        fun readSyncInto(dst: ByteArray) {
            val buf = syncFallbackBuf ?: ByteBuffer.allocateDirect(frameSizeBytes).also {
                syncFallbackBuf = it
            }
            buf.clear()
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, nv12FboId)
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
            GLES20.glReadPixels(
                0, 0, nv12TexWidth, nv12TexHeight,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf
            )
            buf.position(0)
            buf.get(dst, 0, min(frameSizeBytes, dst.size))
        }

        fun release() {
            runCatching { decoderSurfaceRef?.release() }
            decoderSurfaceRef = null
            runCatching { surfaceTextureRef?.setOnFrameAvailableListener(null) }
            runCatching { surfaceTextureRef?.release() }
            surfaceTextureRef = null
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                runCatching {
                    EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
                    if (pboIds[0] != 0 || pboIds[1] != 0) GLES30.glDeleteBuffers(2, pboIds, 0)
                    if (rgbFboId != 0 || nv12FboId != 0) GLES20.glDeleteFramebuffers(2, intArrayOf(rgbFboId, nv12FboId), 0)
                    if (extTexId != 0 || rgbTexId != 0 || nv12TexId != 0) {
                        GLES20.glDeleteTextures(3, intArrayOf(extTexId, rgbTexId, nv12TexId), 0)
                    }
                    if (hdrProgram != 0) GLES20.glDeleteProgram(hdrProgram)
                    if (nv12Program != 0) GLES20.glDeleteProgram(nv12Program)
                }
                runCatching {
                    EGL14.eglMakeCurrent(
                        eglDisplay,
                        EGL14.EGL_NO_SURFACE,
                        EGL14.EGL_NO_SURFACE,
                        EGL14.EGL_NO_CONTEXT
                    )
                }
                if (eglSurface != EGL14.EGL_NO_SURFACE) runCatching { EGL14.eglDestroySurface(eglDisplay, eglSurface) }
                if (eglContext != EGL14.EGL_NO_CONTEXT) runCatching { EGL14.eglDestroyContext(eglDisplay, eglContext) }
                runCatching { EGL14.eglReleaseThread() }
                runCatching { EGL14.eglTerminate(eglDisplay) }
            }
            eglDisplay = EGL14.EGL_NO_DISPLAY
            eglContext = EGL14.EGL_NO_CONTEXT
            eglSurface = EGL14.EGL_NO_SURFACE
            runCatching { callbackThread.quitSafely() }
        }

        companion object {
            private val VERTEX_SHADER_ES3 = """
                #version 300 es
                uniform mat4 uMVPMatrix;
                uniform mat4 uSTMatrix;
                in vec4 aPosition;
                in vec4 aTextureCoord;
                out vec2 vTextureCoord;
                void main() {
                    gl_Position = uMVPMatrix * aPosition;
                    vTextureCoord = (uSTMatrix * aTextureCoord).xy;
                }
            """.trimIndent()

            private const val HDR_YUV_MAIN_BODY = """
                void main() {
                    vec3 srcYuv = texture(sTexture, vTextureCoord).xyz;
                    vec3 elecRgb2020 = clamp(uYuvToRgbMatrix * (srcYuv - uYuvOffset), 0.0, 1.0);
                    vec3 sdr709 = mapStudioColorToBt709Sdr(elecRgb2020, uColorMode, uPeakNits, uDitherStrength);
                    fragColor = vec4(sdr709, 1.0);
                }
            """

            private val FRAGMENT_SHADER_HDR_YUV_ES3_MEDIA3 = HdrSdrColorScience.buildStudioFragmentShader(
                header = """
                    #version 300 es
                    #extension GL_OES_EGL_image_external : require
                    #extension GL_EXT_YUV_target : require
                    precision highp float;
                    in vec2 vTextureCoord;
                    uniform __samplerExternal2DY2YEXT sTexture;
                    uniform mat3 uYuvToRgbMatrix;
                    uniform vec3 uYuvOffset;
                    uniform int uColorMode;
                    uniform float uPeakNits;
                    uniform float uDitherStrength;
                    out vec4 fragColor;
                """,
                mainBody = HDR_YUV_MAIN_BODY
            )

            private val FRAGMENT_SHADER_HDR_YUV_ES3 = HdrSdrColorScience.buildStudioFragmentShader(
                header = """
                    #version 300 es
                    #extension GL_EXT_YUV_target : require
                    precision highp float;
                    in vec2 vTextureCoord;
                    uniform __samplerExternal2DY2YEXT sTexture;
                    uniform mat3 uYuvToRgbMatrix;
                    uniform vec3 uYuvOffset;
                    uniform int uColorMode;
                    uniform float uPeakNits;
                    uniform float uDitherStrength;
                    out vec4 fragColor;
                """,
                mainBody = HDR_YUV_MAIN_BODY
            )

            private val FRAGMENT_SHADER_HDR_YUV_ES3_ALT = HdrSdrColorScience.buildStudioFragmentShader(
                header = """
                    #version 300 es
                    #extension GL_OES_EGL_image_external_essl3 : enable
                    #extension GL_EXT_YUV_target : require
                    precision highp float;
                    in vec2 vTextureCoord;
                    uniform __samplerExternal2DY2YEXT sTexture;
                    uniform mat3 uYuvToRgbMatrix;
                    uniform vec3 uYuvOffset;
                    uniform int uColorMode;
                    uniform float uPeakNits;
                    uniform float uDitherStrength;
                    out vec4 fragColor;
                """,
                mainBody = HDR_YUV_MAIN_BODY
            )

            private val FRAGMENT_SHADER_HDR_OES_ES3 = HdrSdrColorScience.buildStudioFragmentShader(
                header = """
                    #version 300 es
                    #extension GL_OES_EGL_image_external_essl3 : require
                    precision highp float;
                    in vec2 vTextureCoord;
                    uniform samplerExternalOES sTexture;
                    uniform int uColorMode;
                    uniform float uPeakNits;
                    uniform float uDitherStrength;
                    out vec4 fragColor;
                """,
                mainBody = """
                    void main() {
                        vec3 elecRgb2020 = clamp(texture(sTexture, vTextureCoord).rgb, 0.0, 1.0);
                        vec3 sdr709 = mapStudioColorToBt709Sdr(elecRgb2020, uColorMode, uPeakNits, uDitherStrength);
                        fragColor = vec4(sdr709, 1.0);
                    }
                """
            )

            private val VERTEX_SHADER_NV12_ES3 = """
                #version 300 es
                in vec4 aPosition;
                void main() {
                    gl_Position = aPosition;
                }
            """.trimIndent()

            /**
             * Packs BT.709 SDR RGB FBO into BT.709 Limited Range NV12 in top-down row order so
             * `glReadPixels(0, 0, W/4, H*3/2)` yields an exact FFmpeg `-pix_fmt nv12` byte buffer.
             */
            private val FRAGMENT_SHADER_RGB_TO_NV12_ES3 = """
                #version 300 es
                precision highp float;
                uniform sampler2D uRgbTex;
                uniform float uWidth;
                uniform float uHeight;
                out vec4 fragColor;

                const vec3 BT709_Y = vec3(0.21263901, 0.71516868, 0.07219232);
                const vec3 BT709_U = vec3(-0.11457211, -0.38542789, 0.50000000);
                const vec3 BT709_V = vec3(0.50000000, -0.45415291, -0.04584709);

                float toLimitedY(vec3 rgb) {
                    return clamp((16.0 / 255.0) + (219.0 / 255.0) * dot(rgb, BT709_Y), 16.0 / 255.0, 235.0 / 255.0);
                }

                float toLimitedU(vec3 rgb) {
                    return clamp((128.0 / 255.0) + (224.0 / 255.0) * dot(rgb, BT709_U), 16.0 / 255.0, 240.0 / 255.0);
                }

                float toLimitedV(vec3 rgb) {
                    return clamp((128.0 / 255.0) + (224.0 / 255.0) * dot(rgb, BT709_V), 16.0 / 255.0, 240.0 / 255.0);
                }

                void main() {
                    float fx = floor(gl_FragCoord.x);
                    float fy = floor(gl_FragCoord.y);
                    float invW = 1.0 / uWidth;
                    float invH = 1.0 / uHeight;
                    if (fy < uHeight) {
                        // Top-down Y plane: gy=0 reads top of video (v = 1 - 0.5/H)
                        float v = 1.0 - (fy + 0.5) * invH;
                        float x0 = fx * 4.0;
                        vec3 c0 = texture(uRgbTex, vec2((x0 + 0.5) * invW, v)).rgb;
                        vec3 c1 = texture(uRgbTex, vec2((x0 + 1.5) * invW, v)).rgb;
                        vec3 c2 = texture(uRgbTex, vec2((x0 + 2.5) * invW, v)).rgb;
                        vec3 c3 = texture(uRgbTex, vec2((x0 + 3.5) * invW, v)).rgb;
                        fragColor = vec4(toLimitedY(c0), toLimitedY(c1), toLimitedY(c2), toLimitedY(c3));
                    } else {
                        // Top-down interleaved UV plane (NV12): hardware GL_LINEAR averages 2x2 chroma blocks
                        float cy = fy - uHeight;
                        float v = 1.0 - (cy * 2.0 + 1.0) * invH;
                        float x0 = fx * 4.0;
                        vec3 c0 = texture(uRgbTex, vec2((x0 + 1.0) * invW, v)).rgb;
                        vec3 c1 = texture(uRgbTex, vec2((x0 + 3.0) * invW, v)).rgb;
                        fragColor = vec4(toLimitedU(c0), toLimitedV(c0), toLimitedU(c1), toLimitedV(c1));
                    }
                }
            """.trimIndent()

            private fun loadShader(type: Int, src: String): Int {
                val shader = GLES20.glCreateShader(type)
                GLES20.glShaderSource(shader, src)
                GLES20.glCompileShader(shader)
                val compiled = IntArray(1)
                GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0)
                if (compiled[0] == 0) {
                    val log = GLES20.glGetShaderInfoLog(shader)
                    GLES20.glDeleteShader(shader)
                    throw RuntimeException("HybridGpuPipe GLSL compile failed: $log")
                }
                return shader
            }

            private fun createProgram(vsSrc: String, fsSrc: String): Int {
                val vs = loadShader(GLES20.GL_VERTEX_SHADER, vsSrc)
                val fs = try {
                    loadShader(GLES20.GL_FRAGMENT_SHADER, fsSrc)
                } catch (t: Throwable) {
                    GLES20.glDeleteShader(vs)
                    throw t
                }
                val prog = GLES20.glCreateProgram()
                GLES20.glAttachShader(prog, vs)
                GLES20.glAttachShader(prog, fs)
                GLES20.glLinkProgram(prog)
                GLES20.glDeleteShader(vs)
                GLES20.glDeleteShader(fs)
                val linked = IntArray(1)
                GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, linked, 0)
                if (linked[0] != GLES20.GL_TRUE) {
                    val log = GLES20.glGetProgramInfoLog(prog)
                    GLES20.glDeleteProgram(prog)
                    throw RuntimeException("HybridGpuPipe GLSL link failed: $log")
                }
                return prog
            }
        }
    }
}
