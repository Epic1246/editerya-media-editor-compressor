#include <android/native_window_jni.h>
#include <dlfcn.h>
#include <jni.h>
#include <math.h>
#include <pthread.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#if defined(__aarch64__) || defined(__ARM_NEON)
#include <arm_neon.h>
#define TURBO_HAS_NEON 1
#else
#define TURBO_HAS_NEON 0
#endif

typedef int32_t (*set_buffers_dataspace_fn)(ANativeWindow *window, int32_t dataSpace);
static pthread_once_t g_ds_once = PTHREAD_ONCE_INIT;
static set_buffers_dataspace_fn g_set_buffers_dataspace = NULL;

static pthread_once_t g_vib_lut_once = PTHREAD_ONCE_INIT;
static uint8_t g_vib_y10_lut[1024];
static uint8_t g_vib_uv10_lut[1024];
static uint8_t g_vib_y8_lut[256];
static uint8_t g_vib_uv8_lut[256];

static void resolve_dataspace_fn_once(void) {
    g_set_buffers_dataspace = (set_buffers_dataspace_fn) dlsym(
        RTLD_DEFAULT,
        "ANativeWindow_setBuffersDataSpace"
    );
}

static uint8_t map_vibrancy_luma_norm(double t) {
    if (t <= 0.0) return 16u;
    if (t >= 1.0) return 235u;
    double p = pow(t, 1.07);
    double out = (p * 1.10) / (1.0 + 0.10 * p);
    if (out < 0.0) out = 0.0;
    if (out > 1.0) out = 1.0;
    long v = lround(16.0 + 219.0 * out);
    if (v < 16) v = 16;
    if (v > 235) v = 235;
    return (uint8_t) v;
}

static uint8_t map_vibrancy_chroma_delta(double d8) {
    if (d8 == 0.0) return 128u;
    double boosted = d8 * 1.22;
    double mag = fabs(boosted);
    if (mag > 84.0) {
        double excess = mag - 84.0;
        mag = 84.0 + 28.0 * (excess / (excess + 28.0));
        boosted = (boosted < 0.0) ? -mag : mag;
    }
    long v = lround(128.0 + boosted);
    if (v < 16) v = 16;
    if (v > 240) v = 240;
    return (uint8_t) v;
}

static void init_vibrancy_luts_once(void) {
    for (int i = 0; i < 1024; i++) {
        double tY = ((double) i - 64.0) / 876.0;
        g_vib_y10_lut[i] = map_vibrancy_luma_norm(tY);
        double dC = ((double) i - 512.0) / 4.0;
        g_vib_uv10_lut[i] = map_vibrancy_chroma_delta(dC);
    }
    for (int i = 0; i < 256; i++) {
        double tY = ((double) i - 16.0) / 219.0;
        g_vib_y8_lut[i] = map_vibrancy_luma_norm(tY);
        double dC = (double) i - 128.0;
        g_vib_uv8_lut[i] = map_vibrancy_chroma_delta(dC);
    }
}

static inline uint8_t round_p010_to_u8(uint16_t v) {
    uint32_t r = ((uint32_t) v + 128u) >> 8;
    return (uint8_t) (r > 255u ? 255u : r);
}

static inline uint16_t read_le16(const uint8_t *p) {
    return (uint16_t) ((uint16_t) p[0] | ((uint16_t) p[1] << 8));
}

static inline void write_le16(uint8_t *p, uint16_t v) {
    p[0] = (uint8_t) (v & 0xFFu);
    p[1] = (uint8_t) ((v >> 8) & 0xFFu);
}

static inline int check_plane_bounds(
    const uint8_t *ptr,
    jlong cap,
    int height,
    int rowStride,
    int minRowBytes
) {
    if (!ptr || height <= 0 || rowStride <= 0 || minRowBytes <= 0 || cap <= 0) return 0;
    int64_t required = (int64_t) (height - 1) * (int64_t) rowStride + (int64_t) minRowBytes;
    return required <= (int64_t) cap;
}

static void write_uv_row_from_nv12(
    const uint8_t *srcUv,
    uint8_t *dstU,
    int dstUPixStride,
    uint8_t *dstV,
    int dstVPixStride,
    int chromaW
) {
    if (dstUPixStride == 2 && dstVPixStride == 2 && dstV == dstU + 1) {
        memcpy(dstU, srcUv, (size_t) chromaW * 2u);
        return;
    }
    if (dstUPixStride == 2 && dstVPixStride == 2 && dstU == dstV + 1) {
        int x = 0;
#if TURBO_HAS_NEON
        for (; x + 16 <= chromaW; x += 16) {
            uint8x16x2_t uv = vld2q_u8(srcUv + x * 2);
            uint8x16x2_t vu;
            vu.val[0] = uv.val[1];
            vu.val[1] = uv.val[0];
            vst2q_u8(dstV + x * 2, vu);
        }
#endif
        for (; x < chromaW; x++) {
            dstV[x * 2] = srcUv[x * 2 + 1];
            dstV[x * 2 + 1] = srcUv[x * 2];
        }
        return;
    }
    if (dstUPixStride == 1 && dstVPixStride == 1) {
        int x = 0;
#if TURBO_HAS_NEON
        for (; x + 16 <= chromaW; x += 16) {
            uint8x16x2_t uv = vld2q_u8(srcUv + x * 2);
            vst1q_u8(dstU + x, uv.val[0]);
            vst1q_u8(dstV + x, uv.val[1]);
        }
#endif
        for (; x < chromaW; x++) {
            dstU[x] = srcUv[x * 2];
            dstV[x] = srcUv[x * 2 + 1];
        }
        return;
    }
    for (int x = 0; x < chromaW; x++) {
        dstU[x * dstUPixStride] = srcUv[x * 2];
        dstV[x * dstVPixStride] = srcUv[x * 2 + 1];
    }
}

JNIEXPORT jint JNICALL
Java_com_editerya_data_NativeTurboYuv_nativeSetSurfaceDataSpace(
    JNIEnv *env,
    jclass clazz,
    jobject surface,
    jint dataSpace
) {
    (void) clazz;
    if (!surface) return -1;
    pthread_once(&g_ds_once, resolve_dataspace_fn_once);
    if (!g_set_buffers_dataspace) return -2;

    ANativeWindow *win = ANativeWindow_fromSurface(env, surface);
    if (!win) return -3;
    int32_t rc = g_set_buffers_dataspace(win, (int32_t) dataSpace);
    ANativeWindow_release(win);
    return (jint) rc;
}

/**
 * Copies contiguous packed BT.709 Limited NV12 (from GPU PBO / readback) directly into a
 * hardware MediaCodec encoder InputImage (supports NV12, NV21, and I420 with arbitrary strides).
 */
JNIEXPORT jboolean JNICALL
Java_com_editerya_data_NativeTurboYuv_nativeCopyPackedNv12ToImage(
    JNIEnv *env,
    jclass clazz,
    jobject srcNv12Buf,
    jint width,
    jint height,
    jobject dstYBuf,
    jint dstYStride,
    jobject dstUBuf,
    jint dstUStride,
    jint dstUPixStride,
    jobject dstVBuf,
    jint dstVStride,
    jint dstVPixStride
) {
    (void) clazz;
    if (width <= 0 || height <= 0 || (width & 1) != 0 || (height & 1) != 0) return JNI_FALSE;

    const uint8_t *src = (const uint8_t *) (*env)->GetDirectBufferAddress(env, srcNv12Buf);
    jlong srcCap = (*env)->GetDirectBufferCapacity(env, srcNv12Buf);
    uint8_t *dstY = (uint8_t *) (*env)->GetDirectBufferAddress(env, dstYBuf);
    jlong dstYCap = (*env)->GetDirectBufferCapacity(env, dstYBuf);
    uint8_t *dstU = (uint8_t *) (*env)->GetDirectBufferAddress(env, dstUBuf);
    jlong dstUCap = (*env)->GetDirectBufferCapacity(env, dstUBuf);
    uint8_t *dstV = (uint8_t *) (*env)->GetDirectBufferAddress(env, dstVBuf);
    jlong dstVCap = (*env)->GetDirectBufferCapacity(env, dstVBuf);

    int chromaW = width / 2;
    int chromaH = height / 2;
    int64_t expectedSrc = (int64_t) width * (int64_t) height + (int64_t) width * (int64_t) chromaH;
    if (!src || srcCap < expectedSrc) return JNI_FALSE;
    if (!check_plane_bounds(dstY, dstYCap, height, dstYStride, width)) return JNI_FALSE;
    if (!check_plane_bounds(dstU, dstUCap, chromaH, dstUStride, (chromaW - 1) * dstUPixStride + 1)) return JNI_FALSE;
    if (!check_plane_bounds(dstV, dstVCap, chromaH, dstVStride, (chromaW - 1) * dstVPixStride + 1)) return JNI_FALSE;

    if (dstYStride == width) {
        memcpy(dstY, src, (size_t) width * (size_t) height);
    } else {
        for (int y = 0; y < height; y++) {
            memcpy(dstY + (size_t) y * (size_t) dstYStride, src + (size_t) y * (size_t) width, (size_t) width);
        }
    }

    const uint8_t *srcUvBase = src + (size_t) width * (size_t) height;
    for (int cy = 0; cy < chromaH; cy++) {
        write_uv_row_from_nv12(
            srcUvBase + (size_t) cy * (size_t) width,
            dstU + (size_t) cy * (size_t) dstUStride,
            dstUPixStride,
            dstV + (size_t) cy * (size_t) dstVStride,
            dstVPixStride,
            chromaW
        );
    }
    return JNI_TRUE;
}

/**
 * Pure-YUV 10-bit P010 -> 8-bit YUV420 (NV12/NV21/I420) conversion with optional bilinear scaling
 * and optional calibrated 10-bit perceptual vibrancy LUT (zero OpenGL, zero RGB->YUV CSC).
 */
JNIEXPORT jboolean JNICALL
Java_com_editerya_data_NativeTurboYuv_nativeConvertP010ToYuv420Image(
    JNIEnv *env,
    jclass clazz,
    jobject srcYBuf,
    jint srcYStride,
    jint srcYPixStride,
    jobject srcUBuf,
    jint srcUStride,
    jint srcUPixStride,
    jobject srcVBuf,
    jint srcVStride,
    jint srcVPixStride,
    jint srcWidth,
    jint srcHeight,
    jint cropLeft,
    jint cropTop,
    jobject dstYBuf,
    jint dstYStride,
    jobject dstUBuf,
    jint dstUStride,
    jint dstUPixStride,
    jobject dstVBuf,
    jint dstVStride,
    jint dstVPixStride,
    jint dstWidth,
    jint dstHeight,
    jboolean applyVibrancyBoost
) {
    (void) clazz;
    if (srcWidth <= 0 || srcHeight <= 0 || dstWidth <= 0 || dstHeight <= 0) return JNI_FALSE;
    if ((srcWidth & 1) != 0 || (srcHeight & 1) != 0 || (dstWidth & 1) != 0 || (dstHeight & 1) != 0) return JNI_FALSE;
    if (cropLeft < 0 || cropTop < 0) return JNI_FALSE;
    if (srcYPixStride < 2 || srcUPixStride < 2 || srcVPixStride < 2) return JNI_FALSE;

    const int useVib = (applyVibrancyBoost != JNI_FALSE);
    if (useVib) {
        pthread_once(&g_vib_lut_once, init_vibrancy_luts_once);
    }

    const uint8_t *srcY = (const uint8_t *) (*env)->GetDirectBufferAddress(env, srcYBuf);
    jlong srcYCap = (*env)->GetDirectBufferCapacity(env, srcYBuf);
    const uint8_t *srcU = (const uint8_t *) (*env)->GetDirectBufferAddress(env, srcUBuf);
    jlong srcUCap = (*env)->GetDirectBufferCapacity(env, srcUBuf);
    const uint8_t *srcV = (const uint8_t *) (*env)->GetDirectBufferAddress(env, srcVBuf);
    jlong srcVCap = (*env)->GetDirectBufferCapacity(env, srcVBuf);

    uint8_t *dstY = (uint8_t *) (*env)->GetDirectBufferAddress(env, dstYBuf);
    jlong dstYCap = (*env)->GetDirectBufferCapacity(env, dstYBuf);
    uint8_t *dstU = (uint8_t *) (*env)->GetDirectBufferAddress(env, dstUBuf);
    jlong dstUCap = (*env)->GetDirectBufferCapacity(env, dstUBuf);
    uint8_t *dstV = (uint8_t *) (*env)->GetDirectBufferAddress(env, dstVBuf);
    jlong dstVCap = (*env)->GetDirectBufferCapacity(env, dstVBuf);

    int srcChromaW = srcWidth / 2;
    int srcChromaH = srcHeight / 2;
    int dstChromaW = dstWidth / 2;
    int dstChromaH = dstHeight / 2;
    int cLeft = cropLeft & ~1;
    int cTop = cropTop & ~1;
    int cLeftChroma = cLeft / 2;
    int cTopChroma = cTop / 2;

    if (!check_plane_bounds(srcY, srcYCap, cTop + srcHeight, srcYStride, (cLeft + srcWidth - 1) * srcYPixStride + 2)) return JNI_FALSE;
    if (!check_plane_bounds(srcU, srcUCap, cTopChroma + srcChromaH, srcUStride, (cLeftChroma + srcChromaW - 1) * srcUPixStride + 2)) return JNI_FALSE;
    if (!check_plane_bounds(srcV, srcVCap, cTopChroma + srcChromaH, srcVStride, (cLeftChroma + srcChromaW - 1) * srcVPixStride + 2)) return JNI_FALSE;
    if (!check_plane_bounds(dstY, dstYCap, dstHeight, dstYStride, dstWidth)) return JNI_FALSE;
    if (!check_plane_bounds(dstU, dstUCap, dstChromaH, dstUStride, (dstChromaW - 1) * dstUPixStride + 1)) return JNI_FALSE;
    if (!check_plane_bounds(dstV, dstVCap, dstChromaH, dstVStride, (dstChromaW - 1) * dstVPixStride + 1)) return JNI_FALSE;

    const uint8_t *srcYCropped = srcY + (size_t) cTop * (size_t) srcYStride + (size_t) cLeft * (size_t) srcYPixStride;
    const uint8_t *srcUCropped = srcU + (size_t) cTopChroma * (size_t) srcUStride + (size_t) cLeftChroma * (size_t) srcUPixStride;
    const uint8_t *srcVCropped = srcV + (size_t) cTopChroma * (size_t) srcVStride + (size_t) cLeftChroma * (size_t) srcVPixStride;

    if (srcWidth == dstWidth && srcHeight == dstHeight) {
        if (useVib) {
            for (int y = 0; y < dstHeight; y++) {
                const uint8_t *sy = srcYCropped + (size_t) y * (size_t) srcYStride;
                uint8_t *dy = dstY + (size_t) y * (size_t) dstYStride;
                if (srcYPixStride == 2) {
                    const uint16_t *sy16 = (const uint16_t *) sy;
                    for (int x = 0; x < dstWidth; x++) {
                        dy[x] = g_vib_y10_lut[sy16[x] >> 6];
                    }
                } else {
                    for (int x = 0; x < dstWidth; x++) {
                        uint16_t v = read_le16(sy + (size_t) x * (size_t) srcYPixStride);
                        dy[x] = g_vib_y10_lut[v >> 6];
                    }
                }
            }
            for (int cy = 0; cy < dstChromaH; cy++) {
                const uint8_t *su = srcUCropped + (size_t) cy * (size_t) srcUStride;
                const uint8_t *sv = srcVCropped + (size_t) cy * (size_t) srcVStride;
                uint8_t *du = dstU + (size_t) cy * (size_t) dstUStride;
                uint8_t *dv = dstV + (size_t) cy * (size_t) dstVStride;
                for (int x = 0; x < dstChromaW; x++) {
                    uint16_t u16 = read_le16(su + (size_t) x * (size_t) srcUPixStride);
                    uint16_t v16 = read_le16(sv + (size_t) x * (size_t) srcVPixStride);
                    du[x * dstUPixStride] = g_vib_uv10_lut[u16 >> 6];
                    dv[x * dstVPixStride] = g_vib_uv10_lut[v16 >> 6];
                }
            }
            return JNI_TRUE;
        }

        // Fast 1:1 10-bit P010 -> 8-bit YUV420 (ARM64 NEON vrshrn_n_u16)
        for (int y = 0; y < dstHeight; y++) {
            const uint8_t *sy = srcYCropped + (size_t) y * (size_t) srcYStride;
            uint8_t *dy = dstY + (size_t) y * (size_t) dstYStride;
            int x = 0;
#if TURBO_HAS_NEON
            if (srcYPixStride == 2) {
                for (; x + 16 <= dstWidth; x += 16) {
                    uint16x8_t v0 = vld1q_u16((const uint16_t *) (sy + (size_t) x * 2u));
                    uint16x8_t v1 = vld1q_u16((const uint16_t *) (sy + (size_t) (x + 8) * 2u));
                    uint8x8_t lo = vqrshrn_n_u16(v0, 8);
                    uint8x8_t hi = vqrshrn_n_u16(v1, 8);
                    vst1q_u8(dy + x, vcombine_u8(lo, hi));
                }
            }
#endif
            for (; x < dstWidth; x++) {
                dy[x] = round_p010_to_u8(read_le16(sy + (size_t) x * (size_t) srcYPixStride));
            }
        }

#if TURBO_HAS_NEON
        int srcInterleavedP010 = (srcUPixStride == 4 && srcVPixStride == 4 && srcVCropped == srcUCropped + 2);
        int dstInterleavedNv12 = (dstUPixStride == 2 && dstVPixStride == 2 && dstV == dstU + 1);
#endif
        for (int cy = 0; cy < dstChromaH; cy++) {
            const uint8_t *su = srcUCropped + (size_t) cy * (size_t) srcUStride;
            const uint8_t *sv = srcVCropped + (size_t) cy * (size_t) srcVStride;
            uint8_t *du = dstU + (size_t) cy * (size_t) dstUStride;
            uint8_t *dv = dstV + (size_t) cy * (size_t) dstVStride;
            int x = 0;
#if TURBO_HAS_NEON
            if (srcInterleavedP010 && dstInterleavedNv12) {
                for (; x + 8 <= dstChromaW; x += 8) {
                    uint16x8_t p0 = vld1q_u16((const uint16_t *) (su + (size_t) x * 4u));
                    uint16x8_t p1 = vld1q_u16((const uint16_t *) (su + (size_t) x * 4u + 16u));
                    uint8x8_t lo = vqrshrn_n_u16(p0, 8);
                    uint8x8_t hi = vqrshrn_n_u16(p1, 8);
                    vst1q_u8(du + (size_t) x * 2u, vcombine_u8(lo, hi));
                }
            } else if (srcInterleavedP010 && dstUPixStride == 1 && dstVPixStride == 1) {
                for (; x + 8 <= dstChromaW; x += 8) {
                    uint16x8x2_t uv16 = vld2q_u16((const uint16_t *) (su + (size_t) x * 4u));
                    vst1_u8(du + x, vqrshrn_n_u16(uv16.val[0], 8));
                    vst1_u8(dv + x, vqrshrn_n_u16(uv16.val[1], 8));
                }
            }
#endif
            for (; x < dstChromaW; x++) {
                du[x * dstUPixStride] = round_p010_to_u8(read_le16(su + (size_t) x * (size_t) srcUPixStride));
                dv[x * dstVPixStride] = round_p010_to_u8(read_le16(sv + (size_t) x * (size_t) srcVPixStride));
            }
        }
        return JNI_TRUE;
    }

    // Resized pure-YUV 10-bit P010 -> 8-bit YUV420 (fixed-point 16.16 bilinear + optional vibrancy LUT)
    uint32_t xStep = (uint32_t) ((((uint64_t) srcWidth) << 16) / (uint64_t) dstWidth);
    uint32_t yStep = (uint32_t) ((((uint64_t) srcHeight) << 16) / (uint64_t) dstHeight);
    for (int y = 0; y < dstHeight; y++) {
        uint32_t syFp = ((uint32_t) y * yStep) + (yStep >> 1);
        int y0 = (int) (syFp >> 16);
        if (y0 >= srcHeight) y0 = srcHeight - 1;
        int y1 = (y0 + 1 < srcHeight) ? (y0 + 1) : y0;
        uint32_t wy = (syFp >> 8) & 0xFFu;
        uint32_t iwy = 256u - wy;
        const uint8_t *row0 = srcYCropped + (size_t) y0 * (size_t) srcYStride;
        const uint8_t *row1 = srcYCropped + (size_t) y1 * (size_t) srcYStride;
        uint8_t *dy = dstY + (size_t) y * (size_t) dstYStride;
        for (int x = 0; x < dstWidth; x++) {
            uint32_t sxFp = ((uint32_t) x * xStep) + (xStep >> 1);
            int x0 = (int) (sxFp >> 16);
            if (x0 >= srcWidth) x0 = srcWidth - 1;
            int x1 = (x0 + 1 < srcWidth) ? (x0 + 1) : x0;
            uint32_t wx = (sxFp >> 8) & 0xFFu;
            uint32_t iwx = 256u - wx;
            uint32_t p00 = read_le16(row0 + (size_t) x0 * (size_t) srcYPixStride);
            uint32_t p10 = read_le16(row0 + (size_t) x1 * (size_t) srcYPixStride);
            uint32_t p01 = read_le16(row1 + (size_t) x0 * (size_t) srcYPixStride);
            uint32_t p11 = read_le16(row1 + (size_t) x1 * (size_t) srcYPixStride);
            uint32_t top = (p00 * iwx + p10 * wx) >> 8;
            uint32_t bot = (p01 * iwx + p11 * wx) >> 8;
            uint32_t v16 = (top * iwy + bot * wy) >> 8;
            if (v16 > 65535u) v16 = 65535u;
            dy[x] = useVib ? g_vib_y10_lut[v16 >> 6] : round_p010_to_u8((uint16_t) v16);
        }
    }

    uint32_t cxStep = (uint32_t) ((((uint64_t) srcChromaW) << 16) / (uint64_t) dstChromaW);
    uint32_t cyStep = (uint32_t) ((((uint64_t) srcChromaH) << 16) / (uint64_t) dstChromaH);
    for (int cy = 0; cy < dstChromaH; cy++) {
        uint32_t syFp = ((uint32_t) cy * cyStep) + (cyStep >> 1);
        int y0 = (int) (syFp >> 16);
        if (y0 >= srcChromaH) y0 = srcChromaH - 1;
        int y1 = (y0 + 1 < srcChromaH) ? (y0 + 1) : y0;
        uint32_t wy = (syFp >> 8) & 0xFFu;
        uint32_t iwy = 256u - wy;
        const uint8_t *uRow0 = srcUCropped + (size_t) y0 * (size_t) srcUStride;
        const uint8_t *uRow1 = srcUCropped + (size_t) y1 * (size_t) srcUStride;
        const uint8_t *vRow0 = srcVCropped + (size_t) y0 * (size_t) srcVStride;
        const uint8_t *vRow1 = srcVCropped + (size_t) y1 * (size_t) srcVStride;
        uint8_t *du = dstU + (size_t) cy * (size_t) dstUStride;
        uint8_t *dv = dstV + (size_t) cy * (size_t) dstVStride;
        for (int cx = 0; cx < dstChromaW; cx++) {
            uint32_t sxFp = ((uint32_t) cx * cxStep) + (cxStep >> 1);
            int x0 = (int) (sxFp >> 16);
            if (x0 >= srcChromaW) x0 = srcChromaW - 1;
            int x1 = (x0 + 1 < srcChromaW) ? (x0 + 1) : x0;
            uint32_t wx = (sxFp >> 8) & 0xFFu;
            uint32_t iwx = 256u - wx;

            uint32_t u00 = read_le16(uRow0 + (size_t) x0 * (size_t) srcUPixStride);
            uint32_t u10 = read_le16(uRow0 + (size_t) x1 * (size_t) srcUPixStride);
            uint32_t u01 = read_le16(uRow1 + (size_t) x0 * (size_t) srcUPixStride);
            uint32_t u11 = read_le16(uRow1 + (size_t) x1 * (size_t) srcUPixStride);
            uint32_t uVal = (((u00 * iwx + u10 * wx) >> 8) * iwy + ((u01 * iwx + u11 * wx) >> 8) * wy) >> 8;
            if (uVal > 65535u) uVal = 65535u;

            uint32_t v00 = read_le16(vRow0 + (size_t) x0 * (size_t) srcVPixStride);
            uint32_t v10 = read_le16(vRow0 + (size_t) x1 * (size_t) srcVPixStride);
            uint32_t v01 = read_le16(vRow1 + (size_t) x0 * (size_t) srcVPixStride);
            uint32_t v11 = read_le16(vRow1 + (size_t) x1 * (size_t) srcVPixStride);
            uint32_t vVal = (((v00 * iwx + v10 * wx) >> 8) * iwy + ((v01 * iwx + v11 * wx) >> 8) * wy) >> 8;
            if (vVal > 65535u) vVal = 65535u;

            du[cx * dstUPixStride] = useVib ? g_vib_uv10_lut[uVal >> 6] : round_p010_to_u8((uint16_t) uVal);
            dv[cx * dstVPixStride] = useVib ? g_vib_uv10_lut[vVal >> 6] : round_p010_to_u8((uint16_t) vVal);
        }
    }
    return JNI_TRUE;
}

/**
 * Pure-YUV 8-bit YUV420 -> 8-bit YUV420 copy or bilinear scale (supports NV12/NV21/I420)
 * with optional perceptual vibrancy LUT when decoder auto-downconverts 10-bit to YUV_420_888.
 */
JNIEXPORT jboolean JNICALL
Java_com_editerya_data_NativeTurboYuv_nativeCopyOrScaleYuv420Image(
    JNIEnv *env,
    jclass clazz,
    jobject srcYBuf,
    jint srcYStride,
    jint srcYPixStride,
    jobject srcUBuf,
    jint srcUStride,
    jint srcUPixStride,
    jobject srcVBuf,
    jint srcVStride,
    jint srcVPixStride,
    jint srcWidth,
    jint srcHeight,
    jint cropLeft,
    jint cropTop,
    jobject dstYBuf,
    jint dstYStride,
    jobject dstUBuf,
    jint dstUStride,
    jint dstUPixStride,
    jobject dstVBuf,
    jint dstVStride,
    jint dstVPixStride,
    jint dstWidth,
    jint dstHeight,
    jboolean applyVibrancyBoost
) {
    (void) clazz;
    if (srcWidth <= 0 || srcHeight <= 0 || dstWidth <= 0 || dstHeight <= 0) return JNI_FALSE;
    if ((srcWidth & 1) != 0 || (srcHeight & 1) != 0 || (dstWidth & 1) != 0 || (dstHeight & 1) != 0) return JNI_FALSE;
    if (cropLeft < 0 || cropTop < 0 || srcYPixStride < 1 || srcUPixStride < 1 || srcVPixStride < 1) return JNI_FALSE;

    const int useVib = (applyVibrancyBoost != JNI_FALSE);
    if (useVib) {
        pthread_once(&g_vib_lut_once, init_vibrancy_luts_once);
    }

    const uint8_t *srcY = (const uint8_t *) (*env)->GetDirectBufferAddress(env, srcYBuf);
    jlong srcYCap = (*env)->GetDirectBufferCapacity(env, srcYBuf);
    const uint8_t *srcU = (const uint8_t *) (*env)->GetDirectBufferAddress(env, srcUBuf);
    jlong srcUCap = (*env)->GetDirectBufferCapacity(env, srcUBuf);
    const uint8_t *srcV = (const uint8_t *) (*env)->GetDirectBufferAddress(env, srcVBuf);
    jlong srcVCap = (*env)->GetDirectBufferCapacity(env, srcVBuf);

    uint8_t *dstY = (uint8_t *) (*env)->GetDirectBufferAddress(env, dstYBuf);
    jlong dstYCap = (*env)->GetDirectBufferCapacity(env, dstYBuf);
    uint8_t *dstU = (uint8_t *) (*env)->GetDirectBufferAddress(env, dstUBuf);
    jlong dstUCap = (*env)->GetDirectBufferCapacity(env, dstUBuf);
    uint8_t *dstV = (uint8_t *) (*env)->GetDirectBufferAddress(env, dstVBuf);
    jlong dstVCap = (*env)->GetDirectBufferCapacity(env, dstVBuf);

    int srcChromaW = srcWidth / 2;
    int srcChromaH = srcHeight / 2;
    int dstChromaW = dstWidth / 2;
    int dstChromaH = dstHeight / 2;
    int cLeft = cropLeft & ~1;
    int cTop = cropTop & ~1;
    int cLeftChroma = cLeft / 2;
    int cTopChroma = cTop / 2;

    if (!check_plane_bounds(srcY, srcYCap, cTop + srcHeight, srcYStride, (cLeft + srcWidth - 1) * srcYPixStride + 1)) return JNI_FALSE;
    if (!check_plane_bounds(srcU, srcUCap, cTopChroma + srcChromaH, srcUStride, (cLeftChroma + srcChromaW - 1) * srcUPixStride + 1)) return JNI_FALSE;
    if (!check_plane_bounds(srcV, srcVCap, cTopChroma + srcChromaH, srcVStride, (cLeftChroma + srcChromaW - 1) * srcVPixStride + 1)) return JNI_FALSE;
    if (!check_plane_bounds(dstY, dstYCap, dstHeight, dstYStride, dstWidth)) return JNI_FALSE;
    if (!check_plane_bounds(dstU, dstUCap, dstChromaH, dstUStride, (dstChromaW - 1) * dstUPixStride + 1)) return JNI_FALSE;
    if (!check_plane_bounds(dstV, dstVCap, dstChromaH, dstVStride, (dstChromaW - 1) * dstVPixStride + 1)) return JNI_FALSE;

    const uint8_t *srcYCropped = srcY + (size_t) cTop * (size_t) srcYStride + (size_t) cLeft * (size_t) srcYPixStride;
    const uint8_t *srcUCropped = srcU + (size_t) cTopChroma * (size_t) srcUStride + (size_t) cLeftChroma * (size_t) srcUPixStride;
    const uint8_t *srcVCropped = srcV + (size_t) cTopChroma * (size_t) srcVStride + (size_t) cLeftChroma * (size_t) srcVPixStride;

    if (srcWidth == dstWidth && srcHeight == dstHeight) {
        if (useVib) {
            for (int y = 0; y < dstHeight; y++) {
                const uint8_t *sy = srcYCropped + (size_t) y * (size_t) srcYStride;
                uint8_t *dy = dstY + (size_t) y * (size_t) dstYStride;
                for (int x = 0; x < dstWidth; x++) {
                    dy[x] = g_vib_y8_lut[sy[x * srcYPixStride]];
                }
            }
            for (int cy = 0; cy < dstChromaH; cy++) {
                const uint8_t *su = srcUCropped + (size_t) cy * (size_t) srcUStride;
                const uint8_t *sv = srcVCropped + (size_t) cy * (size_t) srcVStride;
                uint8_t *du = dstU + (size_t) cy * (size_t) dstUStride;
                uint8_t *dv = dstV + (size_t) cy * (size_t) dstVStride;
                for (int cx = 0; cx < dstChromaW; cx++) {
                    du[cx * dstUPixStride] = g_vib_uv8_lut[su[cx * srcUPixStride]];
                    dv[cx * dstVPixStride] = g_vib_uv8_lut[sv[cx * srcVPixStride]];
                }
            }
            return JNI_TRUE;
        }
        for (int y = 0; y < dstHeight; y++) {
            const uint8_t *sy = srcYCropped + (size_t) y * (size_t) srcYStride;
            uint8_t *dy = dstY + (size_t) y * (size_t) dstYStride;
            if (srcYPixStride == 1) {
                memcpy(dy, sy, (size_t) dstWidth);
            } else {
                for (int x = 0; x < dstWidth; x++) {
                    dy[x] = sy[x * srcYPixStride];
                }
            }
        }
        int srcNv12 = (srcUPixStride == 2 && srcVPixStride == 2 && srcVCropped == srcUCropped + 1);
        for (int cy = 0; cy < dstChromaH; cy++) {
            const uint8_t *su = srcUCropped + (size_t) cy * (size_t) srcUStride;
            const uint8_t *sv = srcVCropped + (size_t) cy * (size_t) srcVStride;
            uint8_t *du = dstU + (size_t) cy * (size_t) dstUStride;
            uint8_t *dv = dstV + (size_t) cy * (size_t) dstVStride;
            if (srcNv12) {
                write_uv_row_from_nv12(su, du, dstUPixStride, dv, dstVPixStride, dstChromaW);
            } else if (srcUPixStride == 1 && srcVPixStride == 1 && dstUPixStride == 1 && dstVPixStride == 1) {
                memcpy(du, su, (size_t) dstChromaW);
                memcpy(dv, sv, (size_t) dstChromaW);
            } else {
                for (int cx = 0; cx < dstChromaW; cx++) {
                    du[cx * dstUPixStride] = su[cx * srcUPixStride];
                    dv[cx * dstVPixStride] = sv[cx * srcVPixStride];
                }
            }
        }
        return JNI_TRUE;
    }

    uint32_t xStep = (uint32_t) ((((uint64_t) srcWidth) << 16) / (uint64_t) dstWidth);
    uint32_t yStep = (uint32_t) ((((uint64_t) srcHeight) << 16) / (uint64_t) dstHeight);
    for (int y = 0; y < dstHeight; y++) {
        uint32_t syFp = ((uint32_t) y * yStep) + (yStep >> 1);
        int y0 = (int) (syFp >> 16);
        if (y0 >= srcHeight) y0 = srcHeight - 1;
        int y1 = (y0 + 1 < srcHeight) ? (y0 + 1) : y0;
        uint32_t wy = (syFp >> 8) & 0xFFu;
        uint32_t iwy = 256u - wy;
        const uint8_t *row0 = srcYCropped + (size_t) y0 * (size_t) srcYStride;
        const uint8_t *row1 = srcYCropped + (size_t) y1 * (size_t) srcYStride;
        uint8_t *dy = dstY + (size_t) y * (size_t) dstYStride;
        for (int x = 0; x < dstWidth; x++) {
            uint32_t sxFp = ((uint32_t) x * xStep) + (xStep >> 1);
            int x0 = (int) (sxFp >> 16);
            if (x0 >= srcWidth) x0 = srcWidth - 1;
            int x1 = (x0 + 1 < srcWidth) ? (x0 + 1) : x0;
            uint32_t wx = (sxFp >> 8) & 0xFFu;
            uint32_t iwx = 256u - wx;
            uint32_t top = (uint32_t) row0[x0 * srcYPixStride] * iwx + (uint32_t) row0[x1 * srcYPixStride] * wx;
            uint32_t bot = (uint32_t) row1[x0 * srcYPixStride] * iwx + (uint32_t) row1[x1 * srcYPixStride] * wx;
            uint8_t y8 = (uint8_t) ((top * iwy + bot * wy + 32768u) >> 16);
            dy[x] = useVib ? g_vib_y8_lut[y8] : y8;
        }
    }

    uint32_t cxStep = (uint32_t) ((((uint64_t) srcChromaW) << 16) / (uint64_t) dstChromaW);
    uint32_t cyStep = (uint32_t) ((((uint64_t) srcChromaH) << 16) / (uint64_t) dstChromaH);
    for (int cy = 0; cy < dstChromaH; cy++) {
        uint32_t syFp = ((uint32_t) cy * cyStep) + (cyStep >> 1);
        int y0 = (int) (syFp >> 16);
        if (y0 >= srcChromaH) y0 = srcChromaH - 1;
        int y1 = (y0 + 1 < srcChromaH) ? (y0 + 1) : y0;
        uint32_t wy = (syFp >> 8) & 0xFFu;
        uint32_t iwy = 256u - wy;
        const uint8_t *uRow0 = srcUCropped + (size_t) y0 * (size_t) srcUStride;
        const uint8_t *uRow1 = srcUCropped + (size_t) y1 * (size_t) srcUStride;
        const uint8_t *vRow0 = srcVCropped + (size_t) y0 * (size_t) srcVStride;
        const uint8_t *vRow1 = srcVCropped + (size_t) y1 * (size_t) srcVStride;
        uint8_t *du = dstU + (size_t) cy * (size_t) dstUStride;
        uint8_t *dv = dstV + (size_t) cy * (size_t) dstVStride;
        for (int cx = 0; cx < dstChromaW; cx++) {
            uint32_t sxFp = ((uint32_t) cx * cxStep) + (cxStep >> 1);
            int x0 = (int) (sxFp >> 16);
            if (x0 >= srcChromaW) x0 = srcChromaW - 1;
            int x1 = (x0 + 1 < srcChromaW) ? (x0 + 1) : x0;
            uint32_t wx = (sxFp >> 8) & 0xFFu;
            uint32_t iwx = 256u - wx;
            uint32_t uTop = (uint32_t) uRow0[x0 * srcUPixStride] * iwx + (uint32_t) uRow0[x1 * srcUPixStride] * wx;
            uint32_t uBot = (uint32_t) uRow1[x0 * srcUPixStride] * iwx + (uint32_t) uRow1[x1 * srcUPixStride] * wx;
            uint32_t vTop = (uint32_t) vRow0[x0 * srcVPixStride] * iwx + (uint32_t) vRow0[x1 * srcVPixStride] * wx;
            uint32_t vBot = (uint32_t) vRow1[x0 * srcVPixStride] * iwx + (uint32_t) vRow1[x1 * srcVPixStride] * wx;
            uint8_t u8 = (uint8_t) ((uTop * iwy + uBot * wy + 32768u) >> 16);
            uint8_t v8 = (uint8_t) ((vTop * iwy + vBot * wy + 32768u) >> 16);
            du[cx * dstUPixStride] = useVib ? g_vib_uv8_lut[u8] : u8;
            dv[cx * dstVPixStride] = useVib ? g_vib_uv8_lut[v8] : v8;
        }
    }
    return JNI_TRUE;
}

/**
 * Pure 10-bit P010 -> 10-bit P010 copy or bilinear scale (for resized 10-bit HEVC with zero RGB!).
 */
JNIEXPORT jboolean JNICALL
Java_com_editerya_data_NativeTurboYuv_nativeCopyOrScaleP010ToP010(
    JNIEnv *env,
    jclass clazz,
    jobject srcYBuf,
    jint srcYStride,
    jint srcYPixStride,
    jobject srcUBuf,
    jint srcUStride,
    jint srcUPixStride,
    jobject srcVBuf,
    jint srcVStride,
    jint srcVPixStride,
    jint srcWidth,
    jint srcHeight,
    jint cropLeft,
    jint cropTop,
    jobject dstYBuf,
    jint dstYStride,
    jint dstYPixStride,
    jobject dstUBuf,
    jint dstUStride,
    jint dstUPixStride,
    jobject dstVBuf,
    jint dstVStride,
    jint dstVPixStride,
    jint dstWidth,
    jint dstHeight
) {
    (void) clazz;
    if (srcWidth <= 0 || srcHeight <= 0 || dstWidth <= 0 || dstHeight <= 0) return JNI_FALSE;
    if ((srcWidth & 1) != 0 || (srcHeight & 1) != 0 || (dstWidth & 1) != 0 || (dstHeight & 1) != 0) return JNI_FALSE;
    if (cropLeft < 0 || cropTop < 0) return JNI_FALSE;
    if (srcYPixStride < 2 || srcUPixStride < 2 || srcVPixStride < 2) return JNI_FALSE;
    if (dstYPixStride < 2 || dstUPixStride < 2 || dstVPixStride < 2) return JNI_FALSE;

    const uint8_t *srcY = (const uint8_t *) (*env)->GetDirectBufferAddress(env, srcYBuf);
    jlong srcYCap = (*env)->GetDirectBufferCapacity(env, srcYBuf);
    const uint8_t *srcU = (const uint8_t *) (*env)->GetDirectBufferAddress(env, srcUBuf);
    jlong srcUCap = (*env)->GetDirectBufferCapacity(env, srcUBuf);
    const uint8_t *srcV = (const uint8_t *) (*env)->GetDirectBufferAddress(env, srcVBuf);
    jlong srcVCap = (*env)->GetDirectBufferCapacity(env, srcVBuf);

    uint8_t *dstY = (uint8_t *) (*env)->GetDirectBufferAddress(env, dstYBuf);
    jlong dstYCap = (*env)->GetDirectBufferCapacity(env, dstYBuf);
    uint8_t *dstU = (uint8_t *) (*env)->GetDirectBufferAddress(env, dstUBuf);
    jlong dstUCap = (*env)->GetDirectBufferCapacity(env, dstUBuf);
    uint8_t *dstV = (uint8_t *) (*env)->GetDirectBufferAddress(env, dstVBuf);
    jlong dstVCap = (*env)->GetDirectBufferCapacity(env, dstVBuf);

    int srcChromaW = srcWidth / 2;
    int srcChromaH = srcHeight / 2;
    int dstChromaW = dstWidth / 2;
    int dstChromaH = dstHeight / 2;
    int cLeft = cropLeft & ~1;
    int cTop = cropTop & ~1;
    int cLeftChroma = cLeft / 2;
    int cTopChroma = cTop / 2;

    if (!check_plane_bounds(srcY, srcYCap, cTop + srcHeight, srcYStride, (cLeft + srcWidth - 1) * srcYPixStride + 2)) return JNI_FALSE;
    if (!check_plane_bounds(srcU, srcUCap, cTopChroma + srcChromaH, srcUStride, (cLeftChroma + srcChromaW - 1) * srcUPixStride + 2)) return JNI_FALSE;
    if (!check_plane_bounds(srcV, srcVCap, cTopChroma + srcChromaH, srcVStride, (cLeftChroma + srcChromaW - 1) * srcVPixStride + 2)) return JNI_FALSE;
    if (!check_plane_bounds(dstY, dstYCap, dstHeight, dstYStride, (dstWidth - 1) * dstYPixStride + 2)) return JNI_FALSE;
    if (!check_plane_bounds(dstU, dstUCap, dstChromaH, dstUStride, (dstChromaW - 1) * dstUPixStride + 2)) return JNI_FALSE;
    if (!check_plane_bounds(dstV, dstVCap, dstChromaH, dstVStride, (dstChromaW - 1) * dstVPixStride + 2)) return JNI_FALSE;

    const uint8_t *srcYCropped = srcY + (size_t) cTop * (size_t) srcYStride + (size_t) cLeft * (size_t) srcYPixStride;
    const uint8_t *srcUCropped = srcU + (size_t) cTopChroma * (size_t) srcUStride + (size_t) cLeftChroma * (size_t) srcUPixStride;
    const uint8_t *srcVCropped = srcV + (size_t) cTopChroma * (size_t) srcVStride + (size_t) cLeftChroma * (size_t) srcVPixStride;

    if (srcWidth == dstWidth && srcHeight == dstHeight) {
        for (int y = 0; y < dstHeight; y++) {
            const uint8_t *sy = srcYCropped + (size_t) y * (size_t) srcYStride;
            uint8_t *dy = dstY + (size_t) y * (size_t) dstYStride;
            if (srcYPixStride == 2 && dstYPixStride == 2) {
                memcpy(dy, sy, (size_t) dstWidth * 2u);
            } else {
                for (int x = 0; x < dstWidth; x++) {
                    write_le16(dy + (size_t) x * (size_t) dstYPixStride, read_le16(sy + (size_t) x * (size_t) srcYPixStride));
                }
            }
        }
        int sameInterleaved = (srcUPixStride == 4 && srcVPixStride == 4 && srcVCropped == srcUCropped + 2 &&
                               dstUPixStride == 4 && dstVPixStride == 4 && dstV == dstU + 2);
        for (int cy = 0; cy < dstChromaH; cy++) {
            const uint8_t *su = srcUCropped + (size_t) cy * (size_t) srcUStride;
            const uint8_t *sv = srcVCropped + (size_t) cy * (size_t) srcVStride;
            uint8_t *du = dstU + (size_t) cy * (size_t) dstUStride;
            uint8_t *dv = dstV + (size_t) cy * (size_t) dstVStride;
            if (sameInterleaved) {
                memcpy(du, su, (size_t) dstChromaW * 4u);
            } else {
                for (int cx = 0; cx < dstChromaW; cx++) {
                    write_le16(du + (size_t) cx * (size_t) dstUPixStride, read_le16(su + (size_t) cx * (size_t) srcUPixStride));
                    write_le16(dv + (size_t) cx * (size_t) dstVPixStride, read_le16(sv + (size_t) cx * (size_t) srcVPixStride));
                }
            }
        }
        return JNI_TRUE;
    }

    // 10-bit bilinear scaling preserving full 10-bit precision in upper 10 bits (mask 0xFFC0)
    uint32_t xStep = (uint32_t) ((((uint64_t) srcWidth) << 16) / (uint64_t) dstWidth);
    uint32_t yStep = (uint32_t) ((((uint64_t) srcHeight) << 16) / (uint64_t) dstHeight);
    for (int y = 0; y < dstHeight; y++) {
        uint32_t syFp = ((uint32_t) y * yStep) + (yStep >> 1);
        int y0 = (int) (syFp >> 16);
        if (y0 >= srcHeight) y0 = srcHeight - 1;
        int y1 = (y0 + 1 < srcHeight) ? (y0 + 1) : y0;
        uint32_t wy = (syFp >> 8) & 0xFFu;
        uint32_t iwy = 256u - wy;
        const uint8_t *row0 = srcYCropped + (size_t) y0 * (size_t) srcYStride;
        const uint8_t *row1 = srcYCropped + (size_t) y1 * (size_t) srcYStride;
        uint8_t *dy = dstY + (size_t) y * (size_t) dstYStride;
        for (int x = 0; x < dstWidth; x++) {
            uint32_t sxFp = ((uint32_t) x * xStep) + (xStep >> 1);
            int x0 = (int) (sxFp >> 16);
            if (x0 >= srcWidth) x0 = srcWidth - 1;
            int x1 = (x0 + 1 < srcWidth) ? (x0 + 1) : x0;
            uint32_t wx = (sxFp >> 8) & 0xFFu;
            uint32_t iwx = 256u - wx;
            uint32_t p00 = read_le16(row0 + (size_t) x0 * (size_t) srcYPixStride);
            uint32_t p10 = read_le16(row0 + (size_t) x1 * (size_t) srcYPixStride);
            uint32_t p01 = read_le16(row1 + (size_t) x0 * (size_t) srcYPixStride);
            uint32_t p11 = read_le16(row1 + (size_t) x1 * (size_t) srcYPixStride);
            uint32_t top = (p00 * iwx + p10 * wx + 128u) >> 8;
            uint32_t bot = (p01 * iwx + p11 * wx + 128u) >> 8;
            uint32_t v16 = ((top * iwy + bot * wy + 128u) >> 8) & 0xFFC0u;
            write_le16(dy + (size_t) x * (size_t) dstYPixStride, (uint16_t) v16);
        }
    }

    uint32_t cxStep = (uint32_t) ((((uint64_t) srcChromaW) << 16) / (uint64_t) dstChromaW);
    uint32_t cyStep = (uint32_t) ((((uint64_t) srcChromaH) << 16) / (uint64_t) dstChromaH);
    for (int cy = 0; cy < dstChromaH; cy++) {
        uint32_t syFp = ((uint32_t) cy * cyStep) + (cyStep >> 1);
        int y0 = (int) (syFp >> 16);
        if (y0 >= srcChromaH) y0 = srcChromaH - 1;
        int y1 = (y0 + 1 < srcChromaH) ? (y0 + 1) : y0;
        uint32_t wy = (syFp >> 8) & 0xFFu;
        uint32_t iwy = 256u - wy;
        const uint8_t *uRow0 = srcUCropped + (size_t) y0 * (size_t) srcUStride;
        const uint8_t *uRow1 = srcUCropped + (size_t) y1 * (size_t) srcUStride;
        const uint8_t *vRow0 = srcVCropped + (size_t) y0 * (size_t) srcVStride;
        const uint8_t *vRow1 = srcVCropped + (size_t) y1 * (size_t) srcVStride;
        uint8_t *du = dstU + (size_t) cy * (size_t) dstUStride;
        uint8_t *dv = dstV + (size_t) cy * (size_t) dstVStride;
        for (int cx = 0; cx < dstChromaW; cx++) {
            uint32_t sxFp = ((uint32_t) cx * cxStep) + (cxStep >> 1);
            int x0 = (int) (sxFp >> 16);
            if (x0 >= srcChromaW) x0 = srcChromaW - 1;
            int x1 = (x0 + 1 < srcChromaW) ? (x0 + 1) : x0;
            uint32_t wx = (sxFp >> 8) & 0xFFu;
            uint32_t iwx = 256u - wx;

            uint32_t u00 = read_le16(uRow0 + (size_t) x0 * (size_t) srcUPixStride);
            uint32_t u10 = read_le16(uRow0 + (size_t) x1 * (size_t) srcUPixStride);
            uint32_t u01 = read_le16(uRow1 + (size_t) x0 * (size_t) srcUPixStride);
            uint32_t u11 = read_le16(uRow1 + (size_t) x1 * (size_t) srcUPixStride);
            uint32_t uVal = ((((u00 * iwx + u10 * wx + 128u) >> 8) * iwy + ((u01 * iwx + u11 * wx + 128u) >> 8) * wy + 128u) >> 8) & 0xFFC0u;

            uint32_t v00 = read_le16(vRow0 + (size_t) x0 * (size_t) srcVPixStride);
            uint32_t v10 = read_le16(vRow0 + (size_t) x1 * (size_t) srcVPixStride);
            uint32_t v01 = read_le16(vRow1 + (size_t) x0 * (size_t) srcVPixStride);
            uint32_t v11 = read_le16(vRow1 + (size_t) x1 * (size_t) srcVPixStride);
            uint32_t vVal = ((((v00 * iwx + v10 * wx + 128u) >> 8) * iwy + ((v01 * iwx + v11 * wx + 128u) >> 8) * wy + 128u) >> 8) & 0xFFC0u;

            write_le16(du + (size_t) cx * (size_t) dstUPixStride, (uint16_t) uVal);
            write_le16(dv + (size_t) cx * (size_t) dstVPixStride, (uint16_t) vVal);
        }
    }
    return JNI_TRUE;
}
