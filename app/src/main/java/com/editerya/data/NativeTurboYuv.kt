package com.editerya.data

import android.media.Image
import android.media.MediaFormat
import android.view.Surface
import java.nio.ByteBuffer

/**
 * Native C/NEON bridge (`libturbo_yuv.so`) for:
 * 1. Setting exact Android `ANativeWindow_setBuffersDataSpace` (`ADATASPACE_*`) on hardware
 *    encoder input Surfaces so GPU/Surface paths never feed `HAL_DATASPACE_UNKNOWN (0)`.
 * 2. Zero-overhead NEON copying/converting of pure-YUV frames (`P010 -> YUV420`, `P010 -> P010`,
 *    `YUV420 -> YUV420`, and GPU-packed `BT.709 Limited NV12 -> Encoder InputImage`) so hardware
 *    encoders receive exact YUV planes and NEVER run opaque `RGB -> YUV` BT.601 CSC.
 */
internal object NativeTurboYuv {

    // Exact Android NDK ADataSpace bitfields (android/data_space.h):
    private const val STANDARD_BT709 = 1 shl 16
    private const val STANDARD_BT601_625 = 2 shl 16
    private const val STANDARD_BT601_525 = 4 shl 16
    private const val STANDARD_BT2020 = 6 shl 16

    private const val TRANSFER_SMPTE_170M = 3 shl 22
    private const val TRANSFER_ST2084 = 7 shl 22
    private const val TRANSFER_HLG = 8 shl 22

    private const val RANGE_FULL = 1 shl 27
    private const val RANGE_LIMITED = 2 shl 27

    const val ADATASPACE_BT709 = STANDARD_BT709 or TRANSFER_SMPTE_170M or RANGE_LIMITED
    const val ADATASPACE_BT709_FULL = STANDARD_BT709 or TRANSFER_SMPTE_170M or RANGE_FULL
    const val ADATASPACE_BT601_525 = STANDARD_BT601_525 or TRANSFER_SMPTE_170M or RANGE_LIMITED
    const val ADATASPACE_BT601_625 = STANDARD_BT601_625 or TRANSFER_SMPTE_170M or RANGE_LIMITED
    const val ADATASPACE_BT2020_ITU_SDR = STANDARD_BT2020 or TRANSFER_SMPTE_170M or RANGE_LIMITED
    const val ADATASPACE_BT2020_FULL_SDR = STANDARD_BT2020 or TRANSFER_SMPTE_170M or RANGE_FULL
    const val ADATASPACE_BT2020_ITU_PQ = STANDARD_BT2020 or TRANSFER_ST2084 or RANGE_LIMITED
    const val ADATASPACE_BT2020_PQ = STANDARD_BT2020 or TRANSFER_ST2084 or RANGE_FULL
    const val ADATASPACE_BT2020_ITU_HLG = STANDARD_BT2020 or TRANSFER_HLG or RANGE_LIMITED
    const val ADATASPACE_BT2020_HLG = STANDARD_BT2020 or TRANSFER_HLG or RANGE_FULL

    @Volatile
    private var loaded: Boolean = false

    @Volatile
    private var loadAttempted: Boolean = false

    private fun ensureLoaded(): Boolean {
        if (loaded) return true
        if (loadAttempted) return false
        synchronized(this) {
            if (loaded) return true
            if (loadAttempted) return false
            loadAttempted = true
            loaded = runCatching {
                System.loadLibrary("turbo_yuv")
                true
            }.getOrDefault(false)
            return loaded
        }
    }

    /**
     * Resolves the exact NDK `ADATASPACE_*` constant matching Android `MediaFormat` colorimetry
     * (`KEY_COLOR_STANDARD`, `KEY_COLOR_TRANSFER`, `KEY_COLOR_RANGE`), preserving Limited vs Full
     * range explicitly (never forcing Full range like `EGL_GL_COLORSPACE_BT2020_PQ_EXT`).
     */
    fun resolveDataSpace(
        colorStandard: Int,
        colorTransfer: Int,
        colorRange: Int
    ): Int {
        val stdBits = when (colorStandard) {
            MediaFormat.COLOR_STANDARD_BT2020 -> STANDARD_BT2020
            MediaFormat.COLOR_STANDARD_BT601_NTSC -> STANDARD_BT601_525
            MediaFormat.COLOR_STANDARD_BT601_PAL -> STANDARD_BT601_625
            else -> STANDARD_BT709
        }
        val trcBits = when (colorTransfer) {
            MediaFormat.COLOR_TRANSFER_ST2084 -> TRANSFER_ST2084
            MediaFormat.COLOR_TRANSFER_HLG -> TRANSFER_HLG
            else -> TRANSFER_SMPTE_170M
        }
        val rngBits = if (colorRange == MediaFormat.COLOR_RANGE_FULL) RANGE_FULL else RANGE_LIMITED
        return stdBits or trcBits or rngBits
    }

    fun setSurfaceDataSpace(surface: Surface, dataSpace: Int): Boolean =
        setSurfaceDataSpaceWithCode(surface, dataSpace) == 0

    fun setSurfaceDataSpaceWithCode(surface: Surface, dataSpace: Int): Int {
        if (!ensureLoaded()) return -99
        return runCatching { nativeSetSurfaceDataSpace(surface, dataSpace) }.getOrDefault(-98)
    }

    /** Pure-Kotlin mirror of `turbo_yuv_native.c` 10-bit limited-range vibrancy luma LUT (`[64..940] -> [16..235]`). */
    internal fun mapVibrancyLuma10To8(y10: Int): Int {
        val t = ((y10.coerceIn(0, 1023) - 64.0) / 876.0).coerceIn(0.0, 1.0)
        if (t <= 0.0) return 16
        if (t >= 1.0) return 235
        val p = Math.pow(t, 1.07)
        val out = ((p * 1.10) / (1.0 + 0.10 * p)).coerceIn(0.0, 1.0)
        return Math.round(16.0 + 219.0 * out).toInt().coerceIn(16, 235)
    }

    /** Pure-Kotlin mirror of `turbo_yuv_native.c` 10-bit limited-range vibrancy chroma LUT (`512 -> 128`, `1.22x` + soft knee). */
    internal fun mapVibrancyChroma10To8(c10: Int): Int {
        val d8 = (c10.coerceIn(0, 1023) - 512.0) / 4.0
        if (d8 == 0.0) return 128
        var boosted = d8 * 1.22
        val mag = kotlin.math.abs(boosted)
        if (mag > 84.0) {
            val excess = mag - 84.0
            val comp = 84.0 + 28.0 * (excess / (excess + 28.0))
            boosted = if (boosted < 0.0) -comp else comp
        }
        return Math.round(128.0 + boosted).toInt().coerceIn(16, 240)
    }

    fun copyPackedNv12ToImage(
        srcNv12: ByteBuffer,
        width: Int,
        height: Int,
        dstImage: Image
    ): Boolean {
        val planes = dstImage.planes
        if (planes.size < 3) return false
        val yPlane = planes[0]
        val uPlane = planes[1]
        val vPlane = planes[2]
        if (ensureLoaded() && srcNv12.isDirect && yPlane.buffer.isDirect && uPlane.buffer.isDirect && vPlane.buffer.isDirect) {
            return nativeCopyPackedNv12ToImage(
                srcNv12,
                width,
                height,
                yPlane.buffer,
                yPlane.rowStride,
                uPlane.buffer,
                uPlane.rowStride,
                uPlane.pixelStride,
                vPlane.buffer,
                vPlane.rowStride,
                vPlane.pixelStride
            )
        }
        return copyPackedNv12ToImageFallback(srcNv12, width, height, yPlane, uPlane, vPlane)
    }

    fun convertP010ToYuv420Image(
        srcImage: Image,
        dstImage: Image,
        dstWidth: Int,
        dstHeight: Int,
        applyVibrancyBoost: Boolean = false
    ): Boolean {
        val srcPlanes = srcImage.planes
        val dstPlanes = dstImage.planes
        if (srcPlanes.size < 3 || dstPlanes.size < 3) return false
        val crop = srcImage.cropRect
        val srcW = (crop.width().takeIf { it > 0 } ?: srcImage.width) and 1.inv()
        val srcH = (crop.height().takeIf { it > 0 } ?: srcImage.height) and 1.inv()
        val cropLeft = (crop.left.coerceAtLeast(0)) and 1.inv()
        val cropTop = (crop.top.coerceAtLeast(0)) and 1.inv()
        if (srcW <= 0 || srcH <= 0) return false
        val sy = srcPlanes[0]
        val su = srcPlanes[1]
        val sv = srcPlanes[2]
        val dy = dstPlanes[0]
        val du = dstPlanes[1]
        val dv = dstPlanes[2]
        if (ensureLoaded() &&
            sy.buffer.isDirect && su.buffer.isDirect && sv.buffer.isDirect &&
            dy.buffer.isDirect && du.buffer.isDirect && dv.buffer.isDirect
        ) {
            return nativeConvertP010ToYuv420Image(
                sy.buffer, sy.rowStride, sy.pixelStride,
                su.buffer, su.rowStride, su.pixelStride,
                sv.buffer, sv.rowStride, sv.pixelStride,
                srcW, srcH, cropLeft, cropTop,
                dy.buffer, dy.rowStride,
                du.buffer, du.rowStride, du.pixelStride,
                dv.buffer, dv.rowStride, dv.pixelStride,
                dstWidth, dstHeight,
                applyVibrancyBoost
            )
        }
        return false
    }

    fun copyOrScaleYuv420Image(
        srcImage: Image,
        dstImage: Image,
        dstWidth: Int,
        dstHeight: Int,
        applyVibrancyBoost: Boolean = false
    ): Boolean {
        val srcPlanes = srcImage.planes
        val dstPlanes = dstImage.planes
        if (srcPlanes.size < 3 || dstPlanes.size < 3) return false
        val crop = srcImage.cropRect
        val srcW = (crop.width().takeIf { it > 0 } ?: srcImage.width) and 1.inv()
        val srcH = (crop.height().takeIf { it > 0 } ?: srcImage.height) and 1.inv()
        val cropLeft = (crop.left.coerceAtLeast(0)) and 1.inv()
        val cropTop = (crop.top.coerceAtLeast(0)) and 1.inv()
        if (srcW <= 0 || srcH <= 0) return false
        val sy = srcPlanes[0]
        val su = srcPlanes[1]
        val sv = srcPlanes[2]
        val dy = dstPlanes[0]
        val du = dstPlanes[1]
        val dv = dstPlanes[2]
        if (ensureLoaded() &&
            sy.buffer.isDirect && su.buffer.isDirect && sv.buffer.isDirect &&
            dy.buffer.isDirect && du.buffer.isDirect && dv.buffer.isDirect
        ) {
            return nativeCopyOrScaleYuv420Image(
                sy.buffer, sy.rowStride, sy.pixelStride,
                su.buffer, su.rowStride, su.pixelStride,
                sv.buffer, sv.rowStride, sv.pixelStride,
                srcW, srcH, cropLeft, cropTop,
                dy.buffer, dy.rowStride,
                du.buffer, du.rowStride, du.pixelStride,
                dv.buffer, dv.rowStride, dv.pixelStride,
                dstWidth, dstHeight,
                applyVibrancyBoost
            )
        }
        return false
    }

    fun copyOrScaleP010ToP010(
        srcImage: Image,
        dstImage: Image,
        dstWidth: Int,
        dstHeight: Int
    ): Boolean {
        val srcPlanes = srcImage.planes
        val dstPlanes = dstImage.planes
        if (srcPlanes.size < 3 || dstPlanes.size < 3) return false
        val crop = srcImage.cropRect
        val srcW = (crop.width().takeIf { it > 0 } ?: srcImage.width) and 1.inv()
        val srcH = (crop.height().takeIf { it > 0 } ?: srcImage.height) and 1.inv()
        val cropLeft = (crop.left.coerceAtLeast(0)) and 1.inv()
        val cropTop = (crop.top.coerceAtLeast(0)) and 1.inv()
        if (srcW <= 0 || srcH <= 0) return false
        val sy = srcPlanes[0]
        val su = srcPlanes[1]
        val sv = srcPlanes[2]
        val dy = dstPlanes[0]
        val du = dstPlanes[1]
        val dv = dstPlanes[2]
        if (ensureLoaded() &&
            sy.buffer.isDirect && su.buffer.isDirect && sv.buffer.isDirect &&
            dy.buffer.isDirect && du.buffer.isDirect && dv.buffer.isDirect
        ) {
            return nativeCopyOrScaleP010ToP010(
                sy.buffer, sy.rowStride, sy.pixelStride,
                su.buffer, su.rowStride, su.pixelStride,
                sv.buffer, sv.rowStride, sv.pixelStride,
                srcW, srcH, cropLeft, cropTop,
                dy.buffer, dy.rowStride, dy.pixelStride,
                du.buffer, du.rowStride, du.pixelStride,
                dv.buffer, dv.rowStride, dv.pixelStride,
                dstWidth, dstHeight
            )
        }
        return false
    }

    private fun copyPackedNv12ToImageFallback(
        srcNv12: ByteBuffer,
        width: Int,
        height: Int,
        yPlane: Image.Plane,
        uPlane: Image.Plane,
        vPlane: Image.Plane
    ): Boolean {
        val chromaW = width / 2
        val chromaH = height / 2
        val expected = width * height + width * chromaH
        if (srcNv12.capacity() < expected) return false
        val yBuf = yPlane.buffer
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer
        val yStride = yPlane.rowStride
        val uStride = uPlane.rowStride
        val uPix = uPlane.pixelStride
        val vStride = vPlane.rowStride
        val vPix = vPlane.pixelStride
        val rowTmp = ByteArray(width)
        val srcDup = srcNv12.duplicate()
        for (y in 0 until height) {
            srcDup.position(y * width)
            srcDup.get(rowTmp, 0, width)
            yBuf.position(y * yStride)
            yBuf.put(rowTmp, 0, width)
        }
        val uvBase = width * height
        for (cy in 0 until chromaH) {
            srcDup.position(uvBase + cy * width)
            srcDup.get(rowTmp, 0, width)
            val uRowOff = cy * uStride
            val vRowOff = cy * vStride
            for (cx in 0 until chromaW) {
                uBuf.put(uRowOff + cx * uPix, rowTmp[cx * 2])
                vBuf.put(vRowOff + cx * vPix, rowTmp[cx * 2 + 1])
            }
        }
        return true
    }

    @JvmStatic
    private external fun nativeSetSurfaceDataSpace(surface: Surface, dataSpace: Int): Int

    @JvmStatic
    private external fun nativeCopyPackedNv12ToImage(
        srcNv12Buf: ByteBuffer,
        width: Int,
        height: Int,
        dstYBuf: ByteBuffer,
        dstYStride: Int,
        dstUBuf: ByteBuffer,
        dstUStride: Int,
        dstUPixStride: Int,
        dstVBuf: ByteBuffer,
        dstVStride: Int,
        dstVPixStride: Int
    ): Boolean

    @JvmStatic
    private external fun nativeConvertP010ToYuv420Image(
        srcYBuf: ByteBuffer,
        srcYStride: Int,
        srcYPixStride: Int,
        srcUBuf: ByteBuffer,
        srcUStride: Int,
        srcUPixStride: Int,
        srcVBuf: ByteBuffer,
        srcVStride: Int,
        srcVPixStride: Int,
        srcWidth: Int,
        srcHeight: Int,
        cropLeft: Int,
        cropTop: Int,
        dstYBuf: ByteBuffer,
        dstYStride: Int,
        dstUBuf: ByteBuffer,
        dstUStride: Int,
        dstUPixStride: Int,
        dstVBuf: ByteBuffer,
        dstVStride: Int,
        dstVPixStride: Int,
        dstWidth: Int,
        dstHeight: Int,
        applyVibrancyBoost: Boolean
    ): Boolean

    @JvmStatic
    private external fun nativeCopyOrScaleYuv420Image(
        srcYBuf: ByteBuffer,
        srcYStride: Int,
        srcYPixStride: Int,
        srcUBuf: ByteBuffer,
        srcUStride: Int,
        srcUPixStride: Int,
        srcVBuf: ByteBuffer,
        srcVStride: Int,
        srcVPixStride: Int,
        srcWidth: Int,
        srcHeight: Int,
        cropLeft: Int,
        cropTop: Int,
        dstYBuf: ByteBuffer,
        dstYStride: Int,
        dstUBuf: ByteBuffer,
        dstUStride: Int,
        dstUPixStride: Int,
        dstVBuf: ByteBuffer,
        dstVStride: Int,
        dstVPixStride: Int,
        dstWidth: Int,
        dstHeight: Int,
        applyVibrancyBoost: Boolean
    ): Boolean

    @JvmStatic
    private external fun nativeCopyOrScaleP010ToP010(
        srcYBuf: ByteBuffer,
        srcYStride: Int,
        srcYPixStride: Int,
        srcUBuf: ByteBuffer,
        srcUStride: Int,
        srcUPixStride: Int,
        srcVBuf: ByteBuffer,
        srcVStride: Int,
        srcVPixStride: Int,
        srcWidth: Int,
        srcHeight: Int,
        cropLeft: Int,
        cropTop: Int,
        dstYBuf: ByteBuffer,
        dstYStride: Int,
        dstYPixStride: Int,
        dstUBuf: ByteBuffer,
        dstUStride: Int,
        dstUPixStride: Int,
        dstVBuf: ByteBuffer,
        dstVStride: Int,
        dstVPixStride: Int,
        dstWidth: Int,
        dstHeight: Int
    ): Boolean
}
