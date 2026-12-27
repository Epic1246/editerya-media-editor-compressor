#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <pthread.h>
#include <sched.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/auxv.h>
#include <sys/resource.h>
#include <sys/syscall.h>
#include <unistd.h>

/* Portable Linux UAPI sched_attr (VER1 = 56 bytes, Linux 5.3+ uclamp support) */
struct fflab_sched_attr {
    uint32_t size;
    uint32_t sched_policy;
    uint64_t sched_flags;
    int32_t  sched_nice;
    uint32_t sched_priority;
    uint64_t sched_runtime;
    uint64_t sched_deadline;
    uint64_t sched_period;
    uint32_t sched_util_min;
    uint32_t sched_util_max;
};

#define FFLAB_SCHED_ATTR_SIZE_VER1 56U
#define FFLAB_SCHED_NORMAL 0U
#define FFLAB_SCHED_BATCH 3U
#define FFLAB_SCHED_IDLE 5U
#define FFLAB_SCHED_FLAG_KEEP_POLICY 0x08ULL
#define FFLAB_SCHED_FLAG_KEEP_PARAMS 0x10ULL
#define FFLAB_SCHED_FLAG_KEEP_ALL (FFLAB_SCHED_FLAG_KEEP_POLICY | FFLAB_SCHED_FLAG_KEEP_PARAMS)
#define FFLAB_SCHED_FLAG_UTIL_CLAMP_MAX 0x40ULL
#define FFLAB_UCLAMP_MAX_CAPACITY 1024U

/* Android Bionic / Scudo mallopt extensions (API 26+ symbol resolved via dlsym for minSdk 24) */
#ifndef M_DECAY_TIME
#define M_DECAY_TIME (-100)
#endif
#ifndef M_PURGE
#define M_PURGE (-101)
#endif

#if defined(__ANDROID__)
typedef int (*bionic_mallopt_fn)(int, int);
static pthread_once_t g_mallopt_once = PTHREAD_ONCE_INIT;
static bionic_mallopt_fn g_mallopt_fn = NULL;

static void resolve_mallopt_once(void) {
    g_mallopt_fn = (bionic_mallopt_fn) dlsym(RTLD_DEFAULT, "mallopt");
}
#endif

#if defined(__aarch64__)
#include <asm/hwcap.h>
#ifndef HWCAP_ASIMD
#define HWCAP_ASIMD (1UL << 1)
#endif
#ifndef HWCAP_ASIMDDP
#define HWCAP_ASIMDDP (1UL << 20)
#endif
#ifndef HWCAP_SVE
#define HWCAP_SVE (1UL << 22)
#endif
#ifndef HWCAP2_SVE2
#define HWCAP2_SVE2 (1UL << 1)
#endif
#ifndef HWCAP2_I8MM
#define HWCAP2_I8MM (1UL << 13)
#endif
#endif

static pthread_mutex_t g_stderr_capture_lock = PTHREAD_MUTEX_INITIALIZER;
static int g_saved_stderr_fd = -1;
static int g_capture_read_fd = -1;

/**
 * Queries Linux `SYS_sched_getaffinity` for [tid] (0 = calling thread).
 * IMPORTANT: Unlike the libc wrapper `sched_getaffinity()`, the raw Linux syscall returns
 * the POSITIVE number of bytes copied into [out] on success (and -1 on error), NOT 0!
 */
static int raw_get_affinity(pid_t tid, cpu_set_t *out) {
    CPU_ZERO(out);
    long rc = syscall(SYS_sched_getaffinity, tid, sizeof(cpu_set_t), out);
    return (rc >= 0 && CPU_COUNT(out) > 0) ? 0 : -1;
}

static int raw_get_sched_attr(pid_t tid, struct fflab_sched_attr *out) {
#if defined(SYS_sched_getattr)
    memset(out, 0, sizeof(*out));
    long rc = syscall(SYS_sched_getattr, tid, out, (unsigned int) sizeof(*out), 0U);
    return rc == 0 ? 0 : -1;
#else
    (void) tid;
    (void) out;
    return -1;
#endif
}

static int is_demoted_sched_policy(uint32_t policy) {
    return (policy == FFLAB_SCHED_BATCH || policy == FFLAB_SCHED_IDLE) ? 1 : 0;
}

static int is_uclamp_max_clamped(const struct fflab_sched_attr *attr) {
    return (attr->size >= FFLAB_SCHED_ATTR_SIZE_VER1 &&
            attr->sched_util_max > 0U &&
            attr->sched_util_max < FFLAB_UCLAMP_MAX_CAPACITY) ? 1 : 0;
}

/**
 * Pins the target thread [tid] (0 = current thread) to the intersection of [cpuIds] and the
 * CPUs currently permitted by the kernel/cgroup cpuset. Intersecting with the live allowed mask
 * guarantees compatibility across all Android OEMs, hotplugged cores, and cgroup transitions
 * without ever failing with EINVAL or pinning onto an offline core.
 *
 * Returns 0 on success, or negative errno on failure.
 */
JNIEXPORT jint JNICALL
Java_com_editerya_service_NativeCpuAffinity_nativeSetThreadAffinity(
        JNIEnv *env,
        jclass clazz,
        jint tid,
        jintArray cpuIds) {
    (void) clazz;
    if (cpuIds == NULL) {
        return -EINVAL;
    }

    jsize len = (*env)->GetArrayLength(env, cpuIds);
    if (len <= 0) {
        return -EINVAL;
    }

    cpu_set_t allowed;
    int hasAllowed = 0;
    if (raw_get_affinity((pid_t) tid, &allowed) == 0) {
        hasAllowed = 1;
    } else if (tid != 0 && raw_get_affinity((pid_t) 0, &allowed) == 0) {
        hasAllowed = 1;
    }

    jint *ids = (*env)->GetIntArrayElements(env, cpuIds, NULL);
    if (ids == NULL) {
        return -ENOMEM;
    }

    cpu_set_t desired;
    CPU_ZERO(&desired);
    for (jsize i = 0; i < len; i++) {
        jint cpu = ids[i];
        if (cpu >= 0 && cpu < CPU_SETSIZE) {
            if (!hasAllowed || CPU_ISSET(cpu, &allowed)) {
                CPU_SET(cpu, &desired);
            }
        }
    }
    (*env)->ReleaseIntArrayElements(env, cpuIds, ids, JNI_ABORT);

    if (CPU_COUNT(&desired) == 0) {
        return -EINVAL;
    }

    if (syscall(SYS_sched_setaffinity, (pid_t) tid, sizeof(cpu_set_t), &desired) != 0) {
        return -errno;
    }
    return 0;
}

/**
 * Restores a thread's affinity mask across all online/allowed CPUs [0..cpuCount-1].
 * Returns 0 on success, or negative errno on failure.
 */
JNIEXPORT jint JNICALL
Java_com_editerya_service_NativeCpuAffinity_nativeResetThreadAffinity(
        JNIEnv *env,
        jclass clazz,
        jint tid,
        jint cpuCount) {
    (void) env;
    (void) clazz;
    if (cpuCount <= 0) {
        return -EINVAL;
    }

    cpu_set_t all;
    CPU_ZERO(&all);
    int limit = cpuCount < CPU_SETSIZE ? cpuCount : CPU_SETSIZE;
    for (int cpu = 0; cpu < limit; cpu++) {
        CPU_SET(cpu, &all);
    }

    if (syscall(SYS_sched_setaffinity, (pid_t) tid, sizeof(cpu_set_t), &all) != 0) {
        return -errno;
    }
    return 0;
}

/**
 * Returns the CPU IDs currently allowed for this process by the Linux scheduler / Android cgroup.
 */
JNIEXPORT jintArray JNICALL
Java_com_editerya_service_NativeCpuAffinity_nativeGetProcessAllowedCpus(
        JNIEnv *env,
        jclass clazz) {
    (void) clazz;
    cpu_set_t allowed;
    if (raw_get_affinity((pid_t) 0, &allowed) != 0) {
        return (*env)->NewIntArray(env, 0);
    }

    int count = CPU_COUNT(&allowed);
    if (count <= 0) {
        return (*env)->NewIntArray(env, 0);
    }

    jint buf[CPU_SETSIZE];
    int outIdx = 0;
    for (int cpu = 0; cpu < CPU_SETSIZE && outIdx < count; cpu++) {
        if (CPU_ISSET(cpu, &allowed)) {
            buf[outIdx++] = (jint) cpu;
        }
    }

    jintArray result = (*env)->NewIntArray(env, outIdx);
    if (result != NULL && outIdx > 0) {
        (*env)->SetIntArrayRegion(env, result, 0, outIdx, buf);
    }
    return result;
}

/**
 * Returns the CPU IDs currently allowed for a specific thread [tid] (0 = current thread).
 */
JNIEXPORT jintArray JNICALL
Java_com_editerya_service_NativeCpuAffinity_nativeGetThreadAllowedCpus(
        JNIEnv *env,
        jclass clazz,
        jint tid) {
    (void) clazz;
    if (tid < 0) {
        return (*env)->NewIntArray(env, 0);
    }
    cpu_set_t allowed;
    if (raw_get_affinity((pid_t) tid, &allowed) != 0) {
        return (*env)->NewIntArray(env, 0);
    }

    int count = CPU_COUNT(&allowed);
    if (count <= 0) {
        return (*env)->NewIntArray(env, 0);
    }

    jint buf[CPU_SETSIZE];
    int outIdx = 0;
    for (int cpu = 0; cpu < CPU_SETSIZE && outIdx < count; cpu++) {
        if (CPU_ISSET(cpu, &allowed)) {
            buf[outIdx++] = (jint) cpu;
        }
    }

    jintArray result = (*env)->NewIntArray(env, outIdx);
    if (result != NULL && outIdx > 0) {
        (*env)->SetIntArrayRegion(env, result, 0, outIdx, buf);
    }
    return result;
}

/**
 * Zero-allocation fast predicate checking whether thread [tid] (0 = calling thread) has been
 * demoted or throttled by an OEM/Android scheduler:
 *  - `nice > 0`
 *  - `sched_getaffinity` narrower than [cpuCount]
 *  - `sched_policy` demoted to `SCHED_BATCH` or `SCHED_IDLE`
 *  - per-task `sched_util_max` (`uclamp.max`) clamped below 1024
 */
JNIEXPORT jboolean JNICALL
Java_com_editerya_service_NativeCpuAffinity_nativeNeedsComputeNormalization(
        JNIEnv *env,
        jclass clazz,
        jint tid,
        jint cpuCount) {
    (void) env;
    (void) clazz;
    if (tid < 0) {
        return JNI_FALSE;
    }

    errno = 0;
    int prio = getpriority(PRIO_PROCESS, (id_t) tid);
    if (errno == 0 && prio > 0) {
        return JNI_TRUE;
    }

    if (cpuCount > 1) {
        int limit = cpuCount < CPU_SETSIZE ? cpuCount : CPU_SETSIZE;
        cpu_set_t allowed;
        if (raw_get_affinity((pid_t) tid, &allowed) == 0) {
            int count = CPU_COUNT(&allowed);
            if (count > 0 && count < limit) {
                return JNI_TRUE;
            }
        }
    }

    struct fflab_sched_attr attr;
    if (raw_get_sched_attr((pid_t) tid, &attr) == 0) {
        if (is_demoted_sched_policy(attr.sched_policy) || is_uclamp_max_clamped(&attr)) {
            return JNI_TRUE;
        }
    }

    return JNI_FALSE;
}

/**
 * Returns `[policy, nice, util_min, util_max]` for [tid] (0 = calling thread) using Linux
 * `SYS_sched_getattr` + `getpriority` (`-1` when unavailable). Used exclusively by one-shot
 * `-benchmark` diagnostics (never called during normal encodes).
 */
JNIEXPORT jintArray JNICALL
Java_com_editerya_service_NativeCpuAffinity_nativeGetThreadSchedInfo(
        JNIEnv *env,
        jclass clazz,
        jint tid) {
    (void) clazz;
    jint out[4] = {-1, 999, -1, -1};
    if (tid >= 0) {
        errno = 0;
        int prio = getpriority(PRIO_PROCESS, (id_t) tid);
        if (errno == 0) {
            out[1] = (jint) prio;
        }
        struct fflab_sched_attr attr;
        if (raw_get_sched_attr((pid_t) tid, &attr) == 0) {
            out[0] = (jint) attr.sched_policy;
            if (attr.size >= FFLAB_SCHED_ATTR_SIZE_VER1) {
                out[2] = (jint) attr.sched_util_min;
                out[3] = (jint) attr.sched_util_max;
            }
        }
    }
    jintArray result = (*env)->NewIntArray(env, 4);
    if (result != NULL) {
        (*env)->SetIntArrayRegion(env, result, 0, 4, out);
    }
    return result;
}

/**
 * Single-call compute normalization for thread [tid] (0 = calling thread):
 *  - Restores demoted priority (`nice > 0`, e.g. THREAD_PRIORITY_BACKGROUND) back to neutral `0`.
 *  - Expands any narrowed `sched_getaffinity` mask back across all online CPUs `[0..cpuCount-1]`.
 *  - Restores demoted `SCHED_BATCH`/`SCHED_IDLE` policy back to `SCHED_NORMAL` and lifts any
 *    per-task `uclamp.max < 1024` clamp back to full 1024 capacity via `SYS_sched_setattr`.
 *
 * Returns bitmask:
 *  - bit 0 (1): `nice` was > 0 and restored to 0
 *  - bit 1 (2): `sched_getaffinity` had < cpuCount and `sched_setaffinity` expanded it
 *  - bit 2 (4): `sched_getaffinity` remains < cpuCount even after `sched_setaffinity` (cpuset clamp)
 *  - bit 3 (8): `SCHED_BATCH`/`SCHED_IDLE` or `uclamp.max < 1024` was restored
 *  - bit 4 (16): `uclamp.max` remains < 1024 even after `sched_setattr` (kernel/cgroup clamp)
 */
JNIEXPORT jint JNICALL
Java_com_editerya_service_NativeCpuAffinity_nativeNormalizeThreadForCompute(
        JNIEnv *env,
        jclass clazz,
        jint tid,
        jint cpuCount) {
    (void) env;
    (void) clazz;
    if (tid < 0) {
        return 0;
    }

    jint flags = 0;

    errno = 0;
    int prio = getpriority(PRIO_PROCESS, (id_t) tid);
    if (errno == 0 && prio > 0) {
        if (setpriority(PRIO_PROCESS, (id_t) tid, 0) == 0) {
            flags |= 1;
        }
    }

    if (cpuCount > 0) {
        int limit = cpuCount < CPU_SETSIZE ? cpuCount : CPU_SETSIZE;
        cpu_set_t before;
        if (raw_get_affinity((pid_t) tid, &before) == 0) {
            int beforeCount = CPU_COUNT(&before);
            if (beforeCount > 0 && beforeCount < limit) {
                cpu_set_t all;
                CPU_ZERO(&all);
                for (int cpu = 0; cpu < limit; cpu++) {
                    CPU_SET(cpu, &all);
                }
                int rc = (int) syscall(SYS_sched_setaffinity, (pid_t) tid, sizeof(cpu_set_t), &all);
                cpu_set_t after;
                if (rc == 0 && raw_get_affinity((pid_t) tid, &after) == 0) {
                    int afterCount = CPU_COUNT(&after);
                    if (afterCount > beforeCount) {
                        flags |= 2;
                    }
                    if (afterCount < limit) {
                        flags |= 4;
                    }
                } else {
                    flags |= 4;
                }
            }
        }
    }

#if defined(SYS_sched_getattr) && defined(SYS_sched_setattr)
    struct fflab_sched_attr beforeAttr;
    if (raw_get_sched_attr((pid_t) tid, &beforeAttr) == 0) {
        int badPolicy = is_demoted_sched_policy(beforeAttr.sched_policy);
        int clampedUtil = is_uclamp_max_clamped(&beforeAttr);
        if (badPolicy || clampedUtil) {
            struct fflab_sched_attr req;
            memset(&req, 0, sizeof(req));
            req.size = beforeAttr.size >= FFLAB_SCHED_ATTR_SIZE_VER1
                ? FFLAB_SCHED_ATTR_SIZE_VER1
                : beforeAttr.size;
            if (badPolicy) {
                req.sched_policy = FFLAB_SCHED_NORMAL;
                req.sched_nice = 0;
                req.sched_priority = 0;
                if (clampedUtil) {
                    req.sched_flags = FFLAB_SCHED_FLAG_UTIL_CLAMP_MAX;
                    req.sched_util_max = FFLAB_UCLAMP_MAX_CAPACITY;
                }
            } else {
                req.sched_flags = FFLAB_SCHED_FLAG_KEEP_ALL | FFLAB_SCHED_FLAG_UTIL_CLAMP_MAX;
                req.sched_util_max = FFLAB_UCLAMP_MAX_CAPACITY;
            }
            long setRc = syscall(SYS_sched_setattr, (pid_t) tid, &req, 0U);
            struct fflab_sched_attr afterAttr;
            if (setRc == 0 && raw_get_sched_attr((pid_t) tid, &afterAttr) == 0) {
                int policyRestored = badPolicy && !is_demoted_sched_policy(afterAttr.sched_policy);
                int utilImproved = clampedUtil &&
                    afterAttr.size >= FFLAB_SCHED_ATTR_SIZE_VER1 &&
                    afterAttr.sched_util_max > beforeAttr.sched_util_max;
                if (policyRestored || utilImproved) {
                    flags |= 8;
                }
                if (is_uclamp_max_clamped(&afterAttr)) {
                    flags |= 16;
                }
            } else if (clampedUtil) {
                flags |= 16;
            }
        }
    }
#endif

    return flags;
}

/**
 * Queries the Linux ELF auxiliary vector (`getauxval(AT_HWCAP / AT_HWCAP2)`) to report the exact
 * AArch64 SIMD extensions supported by the host CPU at runtime without executing risky probes.
 *
 * Bitmask layout (matches CpuSimdProfile in CpuTopology.kt):
 *  - bit 0 (1): NEON / ASIMD
 *  - bit 1 (2): DotProd (ARMv8.2+ ASIMDDP)
 *  - bit 2 (4): I8MM (ARMv8.6+ Int8 Matrix Multiply)
 *  - bit 3 (8): SVE
 *  - bit 4 (16): SVE2
 */
JNIEXPORT jint JNICALL
Java_com_editerya_service_NativeCpuAffinity_nativeGetArm64SimdMask(
        JNIEnv *env,
        jclass clazz) {
    (void) env;
    (void) clazz;
#if defined(__aarch64__)
    unsigned long hwcap = getauxval(AT_HWCAP);
    unsigned long hwcap2 = getauxval(AT_HWCAP2);
    jint mask = 0;
    if ((hwcap & HWCAP_ASIMD) != 0UL) {
        mask |= (1 << 0);
    }
    if ((hwcap & HWCAP_ASIMDDP) != 0UL) {
        mask |= (1 << 1);
    }
    if ((hwcap2 & HWCAP2_I8MM) != 0UL) {
        mask |= (1 << 2);
    }
    if ((hwcap & HWCAP_SVE) != 0UL) {
        mask |= (1 << 3);
    }
    if ((hwcap2 & HWCAP2_SVE2) != 0UL) {
        mask |= (1 << 4);
    }
    return mask;
#else
    return 0;
#endif
}

/**
 * Temporarily redirects POSIX `stderr` (`fd 2`) into a non-blocking pipe so short one-shot
 * native probes (such as `libx265`, which writes `x265 [info]: using cpu capabilities: ...`
 * directly via `fprintf(stderr)` instead of FFmpeg's `av_log`) can be captured safely without
 * ever blocking. Must always be paired with `nativeEndStderrCapture`.
 */
JNIEXPORT jboolean JNICALL
Java_com_editerya_service_NativeCpuAffinity_nativeBeginStderrCapture(
        JNIEnv *env,
        jclass clazz) {
    (void) env;
    (void) clazz;
    pthread_mutex_lock(&g_stderr_capture_lock);
    if (g_saved_stderr_fd >= 0 || g_capture_read_fd >= 0) {
        pthread_mutex_unlock(&g_stderr_capture_lock);
        return JNI_FALSE;
    }

    int pipeFds[2] = {-1, -1};
    if (pipe(pipeFds) != 0) {
        pthread_mutex_unlock(&g_stderr_capture_lock);
        return JNI_FALSE;
    }

    int rFlags = fcntl(pipeFds[0], F_GETFL, 0);
    if (rFlags >= 0) {
        fcntl(pipeFds[0], F_SETFL, rFlags | O_NONBLOCK);
    }
    int wFlags = fcntl(pipeFds[1], F_GETFL, 0);
    if (wFlags >= 0) {
        fcntl(pipeFds[1], F_SETFL, wFlags | O_NONBLOCK);
    }

    fflush(stderr);
    int saved = dup(STDERR_FILENO);
    if (saved < 0) {
        close(pipeFds[0]);
        close(pipeFds[1]);
        pthread_mutex_unlock(&g_stderr_capture_lock);
        return JNI_FALSE;
    }

    if (dup2(pipeFds[1], STDERR_FILENO) < 0) {
        close(saved);
        close(pipeFds[0]);
        close(pipeFds[1]);
        pthread_mutex_unlock(&g_stderr_capture_lock);
        return JNI_FALSE;
    }
    close(pipeFds[1]);

    g_saved_stderr_fd = saved;
    g_capture_read_fd = pipeFds[0];
    pthread_mutex_unlock(&g_stderr_capture_lock);
    return JNI_TRUE;
}

/**
 * Restores POSIX `stderr` (`fd 2`), drains up to 16 KB captured from the non-blocking pipe,
 * and returns it as a Java String.
 */
JNIEXPORT jstring JNICALL
Java_com_editerya_service_NativeCpuAffinity_nativeEndStderrCapture(
        JNIEnv *env,
        jclass clazz) {
    (void) clazz;
    pthread_mutex_lock(&g_stderr_capture_lock);
    int saved = g_saved_stderr_fd;
    int readFd = g_capture_read_fd;
    g_saved_stderr_fd = -1;
    g_capture_read_fd = -1;

    if (saved >= 0) {
        fflush(stderr);
        dup2(saved, STDERR_FILENO);
        close(saved);
    }
    pthread_mutex_unlock(&g_stderr_capture_lock);

    char buffer[16384];
    size_t total = 0;
    if (readFd >= 0) {
        while (total < sizeof(buffer) - 1) {
            ssize_t n = read(readFd, buffer + total, (sizeof(buffer) - 1) - total);
            if (n <= 0) {
                break;
            }
            total += (size_t) n;
        }
        close(readFd);
    }
    buffer[total] = '\0';
    // Strip any embedded NUL bytes to keep NewStringUTF valid.
    for (size_t i = 0; i < total; i++) {
        if (buffer[i] == '\0') {
            buffer[i] = ' ';
        }
    }
    return (*env)->NewStringUTF(env, buffer);
}

/**
 * Tunes Android Bionic's Scudo/jemalloc page-decay policy during heavy software video decode/encode.
 *
 * Android's Zygote configures app processes with `M_DECAY_TIME = 0` (immediate `madvise(MADV_DONTNEED)`
 * on freed blocks), whereas standalone CLI tools like Termux keep lazy page decay. During 1080p/4K
 * decoding and encoding, FFmpeg constantly frees and reallocates multi-megabyte AVFrame buffers;
 * immediate purging causes thousands of extra `madvise`/page-fault kernel transitions (`stime`).
 *
 * - `encodingActive == JNI_TRUE`: enables lazy page decay (`M_DECAY_TIME = 1`) so hot frame buffers
 *   are reused without kernel page-fault storms.
 * - `encodingActive == JNI_FALSE`: restores immediate decay (`M_DECAY_TIME = 0`) and purges cached
 *   pages (`M_PURGE`) so native memory is immediately returned to Android OS after the job ends.
 */
JNIEXPORT jboolean JNICALL
Java_com_editerya_service_NativeCpuAffinity_nativeSetAllocatorEncodingMode(
        JNIEnv *env,
        jclass clazz,
        jboolean encodingActive) {
    (void) env;
    (void) clazz;
#if defined(__ANDROID__)
    pthread_once(&g_mallopt_once, resolve_mallopt_once);
    if (g_mallopt_fn == NULL) {
        return JNI_FALSE;
    }
    if (encodingActive == JNI_TRUE) {
        int ok = g_mallopt_fn(M_DECAY_TIME, 1);
        return ok == 1 ? JNI_TRUE : JNI_FALSE;
    } else {
        int okDecay = g_mallopt_fn(M_DECAY_TIME, 0);
        int okPurge = g_mallopt_fn(M_PURGE, 0);
        return (okDecay == 1 || okPurge == 1) ? JNI_TRUE : JNI_FALSE;
    }
#else
    (void) encodingActive;
    return JNI_FALSE;
#endif
}
