package com.editerya.data

import android.graphics.SurfaceTexture
import android.media.MediaFormat
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLES30
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.view.Surface
import com.editerya.domain.HdrSdrColorScience
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.max

/**
 * Headless OpenGL ES 3.0 2-pass Studio Color Science -> Exact BT.709 Limited NV12 GPU renderer
 * with double-buffered PBO readback for `COLOR_FormatYUV420Flexible` hardware encoders.
 *
 * Pass A: Samples raw 10-bit/8-bit YUV via `GL_EXT_YUV_target` (`__samplerExternal2DY2YEXT`)
 *         and applies `HdrSdrColorScience` (ITU-R BT.2390-9 PQ/HLG tone-mapping, BT.2020->BT.709
 *         soft gamut compression, Stevens/Hunt saturation/contrast, exact BT.709 OETF) into an
 *         `outWidth x outHeight` RGBA8 FBO.
 * Pass B: Packs that BT.709 SDR FBO into exact ITU-R BT.709 Limited Range NV12 (`Y 16..235`,
 *         `UV 16..240`) inside a `(outWidth / 4) x (outHeight * 3 / 2)` RGBA8 FBO.
 *
 * Because the hardware encoder receives pre-packed pure BT.709 Limited NV12 via
 * `COLOR_FormatYUV420Flexible`, opaque OEM encoder `RGBA -> YUV` BT.601 CSC is 100% bypassed!
 */
internal class OffscreenStudioNv12Renderer(
    private val outWidth: Int,
    private val outHeight: Int,
    sourceCodedWidth: Int,
    sourceCodedHeight: Int,
    shaderColorMode: DirectShaderColorMode,
    initialColorStandard: Int,
    isFullColorRange: Boolean,
    private val hdrPeakNits: Float,
    private val ditherStrength: Float
) : SurfaceTexture.OnFrameAvailableListener {

    private val nv12TexWidth: Int = outWidth / 4
    private val nv12TexHeight: Int = (outHeight * 3) / 2
    val frameSizeBytes: Int = (outWidth * outHeight * 3) / 2

    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private val frameSyncObject = Object()
    private var frameAvailable = false
    private val callbackThread = HandlerThread(
        "TurboNv12-SurfaceTex",
        Process.THREAD_PRIORITY_URGENT_DISPLAY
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

    private val mvpMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    private val stMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }

    @Volatile
    private var activeColorStandard: Int = initialColorStandard

    @Volatile
    private var activeColorModeInt: Int = shaderColorMode.glModeInt

    @Volatile
    private var activeFullRange: Boolean = isFullColorRange

    private var usesYuvSampler: Boolean = false
    val isUsingYuvSampler: Boolean get() = usesYuvSampler

    private var extTexId = 0
    private var rgbTexId = 0
    private var rgbFboId = 0
    private var nv12TexId = 0
    private var nv12FboId = 0
    private var studioProgram = 0
    private var nv12Program = 0
    private val pboIds = IntArray(2)
    var usePbo: Boolean = false
        private set
    private var syncFallbackBuf: ByteBuffer? = null

    private val studioPosHandle: Int
    private val studioTexHandle: Int
    private val studioMvpHandle: Int
    private val studioStHandle: Int
    private val studioSamplerHandle: Int
    private val studioYuvMatrixHandle: Int
    private val studioYuvOffsetHandle: Int
    private val studioColorModeHandle: Int
    private val studioPeakNitsHandle: Int
    private val studioDitherHandle: Int

    private val nv12PosHandle: Int
    private val nv12SamplerHandle: Int
    private val nv12WidthHandle: Int
    private val nv12HeightHandle: Int

    private var surfaceTextureRef: SurfaceTexture? = null
    private var decoderSurfaceRef: Surface? = null
    val decoderSurface: Surface
        get() = requireNotNull(decoderSurfaceRef) { "Decoder surface not initialized" }

    init {
        require(outWidth > 0 && outHeight > 0 && outWidth % 4 == 0 && outHeight % 2 == 0) {
            "NV12 GPU packer requires width%4==0 && height%2==0 (got ${outWidth}x${outHeight})"
        }
        try {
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

            val isHdrToneMapMode = shaderColorMode == DirectShaderColorMode.HDR_PQ_TO_SDR_BT709 ||
                shaderColorMode == DirectShaderColorMode.HDR_HLG_TO_SDR_BT709
            val glExts = runCatching { GLES20.glGetString(GLES20.GL_EXTENSIONS) }.getOrNull().orEmpty()
            val hasYuvTarget = glExts.contains("GL_EXT_YUV_target")

            studioProgram = if (hasYuvTarget) {
                runCatching {
                    createProgram(VERTEX_SHADER_ES3, FRAGMENT_SHADER_STUDIO_YUV_MEDIA3).also {
                        usesYuvSampler = true
                    }
                }.recoverCatching {
                    createProgram(VERTEX_SHADER_ES3, FRAGMENT_SHADER_STUDIO_YUV).also {
                        usesYuvSampler = true
                    }
                }.recoverCatching {
                    createProgram(VERTEX_SHADER_ES3, FRAGMENT_SHADER_STUDIO_YUV_ALT).also {
                        usesYuvSampler = true
                    }
                }.getOrElse {
                    usesYuvSampler = false
                    compileOesFallback(isHdrToneMapMode)
                }
            } else {
                usesYuvSampler = false
                compileOesFallback(isHdrToneMapMode)
            }

            studioPosHandle = GLES20.glGetAttribLocation(studioProgram, "aPosition")
            studioTexHandle = GLES20.glGetAttribLocation(studioProgram, "aTextureCoord")
            studioMvpHandle = GLES20.glGetUniformLocation(studioProgram, "uMVPMatrix")
            studioStHandle = GLES20.glGetUniformLocation(studioProgram, "uSTMatrix")
            studioSamplerHandle = GLES20.glGetUniformLocation(studioProgram, "sTexture")
            studioYuvMatrixHandle = GLES20.glGetUniformLocation(studioProgram, "uYuvToRgbMatrix")
            studioYuvOffsetHandle = GLES20.glGetUniformLocation(studioProgram, "uYuvOffset")
            studioColorModeHandle = GLES20.glGetUniformLocation(studioProgram, "uColorMode")
            studioPeakNitsHandle = GLES20.glGetUniformLocation(studioProgram, "uPeakNits")
            studioDitherHandle = GLES20.glGetUniformLocation(studioProgram, "uDitherStrength")

            nv12Program = createProgram(VERTEX_SHADER_NV12_ES3, FRAGMENT_SHADER_RGB_TO_NV12_ES3)
            nv12PosHandle = GLES20.glGetAttribLocation(nv12Program, "aPosition")
            nv12SamplerHandle = GLES20.glGetUniformLocation(nv12Program, "uRgbTex")
            nv12WidthHandle = GLES20.glGetUniformLocation(nv12Program, "uWidth")
            nv12HeightHandle = GLES20.glGetUniformLocation(nv12Program, "uHeight")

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

            val fbos = IntArray(2)
            GLES20.glGenFramebuffers(2, fbos, 0)
            rgbFboId = fbos[0]
            nv12FboId = fbos[1]

            // Pass A FBO: outWidth x outHeight RGBA8 (GL_LINEAR for Pass B 2x2 chroma averaging)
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

            // Pass B FBO: (outWidth/4) x (outHeight*3/2) RGBA8 (packed BT.709 Limited NV12)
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

            // Double-buffered PBOs for zero-stall async DMA readback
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

            val st = SurfaceTexture(extTexId).apply {
                setDefaultBufferSize(max(16, sourceCodedWidth), max(16, sourceCodedHeight))
                setOnFrameAvailableListener(this@OffscreenStudioNv12Renderer, callbackHandler)
            }
            surfaceTextureRef = st
            decoderSurfaceRef = Surface(st)
        } catch (t: Throwable) {
            runCatching { release() }
            throw t
        }
    }

    private fun compileOesFallback(isHdrToneMapMode: Boolean): Int {
        if (isHdrToneMapMode) {
            return createProgram(VERTEX_SHADER_ES3, FRAGMENT_SHADER_OES_PASSTHROUGH_ES3)
        }
        return runCatching { createProgram(VERTEX_SHADER_ES3, FRAGMENT_SHADER_STUDIO_OES_ES3) }
            .getOrElse { createProgram(VERTEX_SHADER_ES3, FRAGMENT_SHADER_OES_PASSTHROUGH_ES3) }
    }

    fun switchToPassthroughSdr() {
        activeColorModeInt = DirectShaderColorMode.PASSTHROUGH_8BIT.glModeInt
        activeColorStandard = MediaFormat.COLOR_STANDARD_BT709
        activeFullRange = false
    }

    fun updateRuntimeColorParams(
        colorTransfer: Int?,
        colorStandard: Int?,
        colorRange: Int?
    ) {
        if (colorStandard == MediaFormat.COLOR_STANDARD_BT2020 ||
            colorStandard == MediaFormat.COLOR_STANDARD_BT709 ||
            colorStandard == MediaFormat.COLOR_STANDARD_BT601_NTSC ||
            colorStandard == MediaFormat.COLOR_STANDARD_BT601_PAL
        ) {
            activeColorStandard = colorStandard
        }
        if (colorRange == MediaFormat.COLOR_RANGE_FULL) {
            activeFullRange = true
        } else if (colorRange == MediaFormat.COLOR_RANGE_LIMITED) {
            activeFullRange = false
        }
        if (activeColorModeInt != DirectShaderColorMode.PASSTHROUGH_8BIT.glModeInt) {
            when {
                colorTransfer == MediaFormat.COLOR_TRANSFER_HLG -> {
                    activeColorModeInt = DirectShaderColorMode.HDR_HLG_TO_SDR_BT709.glModeInt
                }
                colorTransfer == MediaFormat.COLOR_TRANSFER_ST2084 -> {
                    activeColorModeInt = DirectShaderColorMode.HDR_PQ_TO_SDR_BT709.glModeInt
                }
                colorStandard == MediaFormat.COLOR_STANDARD_BT2020 &&
                    colorTransfer == MediaFormat.COLOR_TRANSFER_SDR_VIDEO -> {
                    activeColorModeInt = DirectShaderColorMode.WIDE_GAMUT_BT2020_SDR_TO_BT709.glModeInt
                }
                colorTransfer == MediaFormat.COLOR_TRANSFER_SDR_VIDEO &&
                    colorStandard != null &&
                    colorStandard != MediaFormat.COLOR_STANDARD_BT2020 -> {
                    activeColorModeInt = DirectShaderColorMode.TENBIT_SDR_DITHER.glModeInt
                }
                colorStandard == MediaFormat.COLOR_STANDARD_BT2020 &&
                    activeColorModeInt == DirectShaderColorMode.TENBIT_SDR_DITHER.glModeInt -> {
                    activeColorModeInt = DirectShaderColorMode.HDR_PQ_TO_SDR_BT709.glModeInt
                }
            }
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
                    throw RuntimeException("OffscreenStudioNv12 SurfaceTexture wait timed out")
                }
                frameSyncObject.wait(remaining)
            }
            frameAvailable = false
        }
        surfaceTextureRef?.updateTexImage()
    }

    fun renderFrameToNv12Fbo() {
        surfaceTextureRef?.getTransformMatrix(stMatrix)
        GLES20.glDisable(GLES20.GL_DITHER)
        GLES20.glDisable(GLES20.GL_BLEND)

        // Pass A: Studio Color Science -> BT.709 SDR RGBA8 FBO
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, rgbFboId)
        GLES20.glViewport(0, 0, outWidth, outHeight)
        GLES20.glUseProgram(studioProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, extTexId)
        if (studioSamplerHandle >= 0) GLES20.glUniform1i(studioSamplerHandle, 0)

        if (usesYuvSampler && studioYuvMatrixHandle >= 0) {
            val useBt2020 = activeColorModeInt == DirectShaderColorMode.HDR_PQ_TO_SDR_BT709.glModeInt ||
                activeColorModeInt == DirectShaderColorMode.HDR_HLG_TO_SDR_BT709.glModeInt ||
                activeColorModeInt == DirectShaderColorMode.WIDE_GAMUT_BT2020_SDR_TO_BT709.glModeInt
            val useBt601 = !useBt2020 && (
                activeColorStandard == MediaFormat.COLOR_STANDARD_BT601_NTSC ||
                    activeColorStandard == MediaFormat.COLOR_STANDARD_BT601_PAL
                )
            val matrix = when {
                useBt2020 && activeFullRange -> HdrSdrColorScience.BT2020_FULL_RANGE_YUV_TO_RGB
                useBt2020 -> HdrSdrColorScience.BT2020_LIMITED_RANGE_YUV_TO_RGB
                useBt601 && activeFullRange -> HdrSdrColorScience.BT601_FULL_RANGE_YUV_TO_RGB
                useBt601 -> HdrSdrColorScience.BT601_LIMITED_RANGE_YUV_TO_RGB
                activeFullRange -> HdrSdrColorScience.BT709_FULL_RANGE_YUV_TO_RGB
                else -> HdrSdrColorScience.BT709_LIMITED_RANGE_YUV_TO_RGB
            }
            GLES20.glUniformMatrix3fv(studioYuvMatrixHandle, 1, false, matrix, 0)
            if (studioYuvOffsetHandle >= 0) {
                val yOff = if (activeFullRange) 0.0f else 0.0625f
                GLES20.glUniform3f(studioYuvOffsetHandle, yOff, 0.5f, 0.5f)
            }
        }
        if (studioColorModeHandle >= 0) GLES20.glUniform1i(studioColorModeHandle, activeColorModeInt)
        if (studioPeakNitsHandle >= 0) GLES20.glUniform1f(studioPeakNitsHandle, hdrPeakNits.coerceIn(300f, 4000f))
        if (studioDitherHandle >= 0) GLES20.glUniform1f(studioDitherHandle, ditherStrength)

        quadVertices.position(0)
        GLES20.glVertexAttribPointer(studioPosHandle, 3, GLES20.GL_FLOAT, false, 20, quadVertices)
        GLES20.glEnableVertexAttribArray(studioPosHandle)
        quadVertices.position(3)
        GLES20.glVertexAttribPointer(studioTexHandle, 2, GLES20.GL_FLOAT, false, 20, quadVertices)
        GLES20.glEnableVertexAttribArray(studioTexHandle)
        GLES20.glUniformMatrix4fv(studioMvpHandle, 1, false, mvpMatrix, 0)
        GLES20.glUniformMatrix4fv(studioStHandle, 1, false, stMatrix, 0)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        // Pass B: Exact BT.709 Limited NV12 Packer FBO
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

    fun consumePbo(pboIndex: Int, consumer: (ByteBuffer) -> Unit) {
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
                consumer(mapped)
            } finally {
                GLES30.glUnmapBuffer(GLES30.GL_PIXEL_PACK_BUFFER)
                GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
            }
        } else {
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
            usePbo = false
            consumer(readSyncDirectBuffer())
        }
    }

    fun readSyncDirectBuffer(): ByteBuffer {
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
        return buf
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
                if (studioProgram != 0) GLES20.glDeleteProgram(studioProgram)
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
        private const val EGL_OPENGL_ES3_BIT = 0x0040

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

        private val FRAGMENT_SHADER_OES_PASSTHROUGH_ES3 = """
            #version 300 es
            #extension GL_OES_EGL_image_external_essl3 : require
            precision highp float;
            in vec2 vTextureCoord;
            uniform samplerExternalOES sTexture;
            out vec4 fragColor;
            void main() {
                fragColor = texture(sTexture, vTextureCoord);
            }
        """.trimIndent()

        private const val STUDIO_YUV_MAIN_BODY = """
            void main() {
                vec3 srcYuv = texture(sTexture, vTextureCoord).xyz;
                vec3 elecRgb = clamp(uYuvToRgbMatrix * (srcYuv - uYuvOffset), 0.0, 1.0);
                vec3 sdr709 = mapStudioColorToBt709Sdr(elecRgb, uColorMode, uPeakNits, uDitherStrength);
                fragColor = vec4(sdr709, 1.0);
            }
        """

        internal val FRAGMENT_SHADER_STUDIO_YUV_MEDIA3 = HdrSdrColorScience.buildStudioFragmentShader(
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
            mainBody = STUDIO_YUV_MAIN_BODY
        )

        internal val FRAGMENT_SHADER_STUDIO_YUV = HdrSdrColorScience.buildStudioFragmentShader(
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
            mainBody = STUDIO_YUV_MAIN_BODY
        )

        internal val FRAGMENT_SHADER_STUDIO_YUV_ALT = HdrSdrColorScience.buildStudioFragmentShader(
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
            mainBody = STUDIO_YUV_MAIN_BODY
        )

        internal val FRAGMENT_SHADER_STUDIO_OES_ES3 = HdrSdrColorScience.buildStudioFragmentShader(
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
                    vec3 elecRgb = clamp(texture(sTexture, vTextureCoord).rgb, 0.0, 1.0);
                    vec3 sdr709 = mapStudioColorToBt709Sdr(elecRgb, uColorMode, uPeakNits, uDitherStrength);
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
         * Exact ITU-R BT.709 Limited Range RGB -> NV12 packer (`Y 16..235`, `UV 16..240`).
         * Output layout matches top-down contiguous NV12 (`W * H` Y + `W * H / 2` interleaved UV).
         */
        internal val FRAGMENT_SHADER_RGB_TO_NV12_ES3 = """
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
                    float v = 1.0 - (fy + 0.5) * invH;
                    float x0 = fx * 4.0;
                    vec3 c0 = texture(uRgbTex, vec2((x0 + 0.5) * invW, v)).rgb;
                    vec3 c1 = texture(uRgbTex, vec2((x0 + 1.5) * invW, v)).rgb;
                    vec3 c2 = texture(uRgbTex, vec2((x0 + 2.5) * invW, v)).rgb;
                    vec3 c3 = texture(uRgbTex, vec2((x0 + 3.5) * invW, v)).rgb;
                    fragColor = vec4(toLimitedY(c0), toLimitedY(c1), toLimitedY(c2), toLimitedY(c3));
                } else {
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
                throw RuntimeException("OffscreenStudioNv12 GLSL compile failed: $log")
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
                throw RuntimeException("OffscreenStudioNv12 GLSL link failed: $log")
            }
            return prog
        }
    }
}
