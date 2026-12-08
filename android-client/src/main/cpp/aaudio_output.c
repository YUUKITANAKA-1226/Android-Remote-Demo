#include <jni.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

/* Minimal POSIX/libc/libdl declarations to avoid requiring Android NDK sysroot headers. */
extern void *malloc(size_t size);
extern void free(void *ptr);
extern void *memset(void *s, int c, size_t n);
extern void *memcpy(void *dst, const void *src, size_t n);
extern void *dlopen(const char *filename, int flag);
extern void *dlsym(void *handle, const char *symbol);
extern int sched_yield(void);

struct timespec {
    long tv_sec;
    long tv_nsec;
};
extern int clock_gettime(int clk_id, struct timespec *tp);

#define RTLD_NOW 2
#define CLOCK_MONOTONIC 1

/* Stable Android NDK AAudio C ABI constants (API 26+). */
#define AAUDIO_OK 0
#define AAUDIO_DIRECTION_OUTPUT 0
#define AAUDIO_FORMAT_PCM_I16 1
#define AAUDIO_SHARING_MODE_EXCLUSIVE 0
#define AAUDIO_SHARING_MODE_SHARED 1
#define AAUDIO_PERFORMANCE_MODE_LOW_LATENCY 12
#define AAUDIO_USAGE_GAME 14
#define AAUDIO_CONTENT_TYPE_MUSIC 2
#define AAUDIO_CALLBACK_RESULT_CONTINUE 0
#define AAUDIO_CALLBACK_RESULT_STOP 1

typedef int32_t aaudio_result_t;
typedef int32_t aaudio_direction_t;
typedef int32_t aaudio_format_t;
typedef int32_t aaudio_sharing_mode_t;
typedef int32_t aaudio_performance_mode_t;
typedef int32_t aaudio_usage_t;
typedef int32_t aaudio_content_type_t;
typedef int32_t aaudio_data_callback_result_t;
typedef struct AAudioStreamStruct AAudioStream;
typedef struct AAudioStreamBuilderStruct AAudioStreamBuilder;

typedef aaudio_data_callback_result_t (*AAudioStream_dataCallback)(
    AAudioStream *stream, void *userData, void *audioData, int32_t numFrames);
typedef void (*AAudioStream_errorCallback)(
    AAudioStream *stream, void *userData, aaudio_result_t error);

typedef struct {
    aaudio_result_t (*createStreamBuilder)(AAudioStreamBuilder **builder);
    void (*builderSetDirection)(AAudioStreamBuilder *, aaudio_direction_t);
    void (*builderSetSharingMode)(AAudioStreamBuilder *, aaudio_sharing_mode_t);
    void (*builderSetPerformanceMode)(AAudioStreamBuilder *, aaudio_performance_mode_t);
    void (*builderSetSampleRate)(AAudioStreamBuilder *, int32_t);
    void (*builderSetChannelCount)(AAudioStreamBuilder *, int32_t);
    void (*builderSetFormat)(AAudioStreamBuilder *, aaudio_format_t);
    void (*builderSetUsage)(AAudioStreamBuilder *, aaudio_usage_t);
    void (*builderSetContentType)(AAudioStreamBuilder *, aaudio_content_type_t);
    void (*builderSetDataCallback)(AAudioStreamBuilder *, AAudioStream_dataCallback, void *);
    void (*builderSetErrorCallback)(AAudioStreamBuilder *, AAudioStream_errorCallback, void *);
    aaudio_result_t (*builderOpenStream)(AAudioStreamBuilder *, AAudioStream **);
    aaudio_result_t (*builderDelete)(AAudioStreamBuilder *);
    aaudio_result_t (*streamRequestStart)(AAudioStream *);
    aaudio_result_t (*streamRequestStop)(AAudioStream *);
    aaudio_result_t (*streamClose)(AAudioStream *);
    int32_t (*streamGetFramesPerBurst)(AAudioStream *);
    int32_t (*streamSetBufferSizeInFrames)(AAudioStream *, int32_t);
    int32_t (*streamGetBufferSizeInFrames)(AAudioStream *);
    int32_t (*streamGetBufferCapacityInFrames)(AAudioStream *);
    aaudio_sharing_mode_t (*streamGetSharingMode)(AAudioStream *);
    aaudio_performance_mode_t (*streamGetPerformanceMode)(AAudioStream *);
    int32_t (*streamGetSampleRate)(AAudioStream *);
    int32_t (*streamGetXRunCount)(AAudioStream *);
    int64_t (*streamGetFramesWritten)(AAudioStream *);
    aaudio_result_t (*streamGetTimestamp)(AAudioStream *, int, int64_t *, int64_t *);
    bool (*streamIsMMapUsed)(AAudioStream *); /* Optional: present on Android 11+ / OEM builds */
} AAudioApi;

static AAudioApi g_api;
static bool g_api_ready = false;

static bool load_aaudio_api(void) {
    if (g_api_ready) return true;

    void *lib = dlopen("libaaudio.so", RTLD_NOW);
    if (!lib) return false;

#define LOAD_SYM(field, name) \
    do { \
        g_api.field = dlsym(lib, name); \
        if (!g_api.field) return false; \
    } while (0)

    LOAD_SYM(createStreamBuilder, "AAudio_createStreamBuilder");
    LOAD_SYM(builderSetDirection, "AAudioStreamBuilder_setDirection");
    LOAD_SYM(builderSetSharingMode, "AAudioStreamBuilder_setSharingMode");
    LOAD_SYM(builderSetPerformanceMode, "AAudioStreamBuilder_setPerformanceMode");
    LOAD_SYM(builderSetSampleRate, "AAudioStreamBuilder_setSampleRate");
    LOAD_SYM(builderSetChannelCount, "AAudioStreamBuilder_setChannelCount");
    LOAD_SYM(builderSetFormat, "AAudioStreamBuilder_setFormat");
    LOAD_SYM(builderSetUsage, "AAudioStreamBuilder_setUsage");
    LOAD_SYM(builderSetContentType, "AAudioStreamBuilder_setContentType");
    LOAD_SYM(builderSetDataCallback, "AAudioStreamBuilder_setDataCallback");
    LOAD_SYM(builderSetErrorCallback, "AAudioStreamBuilder_setErrorCallback");
    LOAD_SYM(builderOpenStream, "AAudioStreamBuilder_openStream");
    LOAD_SYM(builderDelete, "AAudioStreamBuilder_delete");
    LOAD_SYM(streamRequestStart, "AAudioStream_requestStart");
    LOAD_SYM(streamRequestStop, "AAudioStream_requestStop");
    LOAD_SYM(streamClose, "AAudioStream_close");
    LOAD_SYM(streamGetFramesPerBurst, "AAudioStream_getFramesPerBurst");
    LOAD_SYM(streamSetBufferSizeInFrames, "AAudioStream_setBufferSizeInFrames");
    LOAD_SYM(streamGetBufferSizeInFrames, "AAudioStream_getBufferSizeInFrames");
    LOAD_SYM(streamGetBufferCapacityInFrames, "AAudioStream_getBufferCapacityInFrames");
    LOAD_SYM(streamGetSharingMode, "AAudioStream_getSharingMode");
    LOAD_SYM(streamGetPerformanceMode, "AAudioStream_getPerformanceMode");
    LOAD_SYM(streamGetSampleRate, "AAudioStream_getSampleRate");
    LOAD_SYM(streamGetXRunCount, "AAudioStream_getXRunCount");
    LOAD_SYM(streamGetFramesWritten, "AAudioStream_getFramesWritten");
    LOAD_SYM(streamGetTimestamp, "AAudioStream_getTimestamp");
#undef LOAD_SYM

    g_api.streamIsMMapUsed = dlsym(lib, "AAudioStream_isMMapUsed");
    g_api_ready = true;
    return true;
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)vm;
    (void)reserved;
    load_aaudio_api();
    return JNI_VERSION_1_6;
}

/* Lock-free SPSC stereo PCM-16 ring buffer (16384 frames ~= 341 ms at 48 kHz). */
#define RING_CAPACITY_FRAMES 16384u
#define RING_MASK (RING_CAPACITY_FRAMES - 1u)
#define CHANNELS 2u
#define FRAME_BYTES 4u

typedef struct {
    AAudioStream *stream;
    int32_t sample_rate;
    int32_t frames_per_burst;
    int32_t buffer_size_frames;
    int32_t buffer_capacity_frames;
    int32_t sharing_mode;
    int32_t performance_mode;
    int32_t is_mmap;
    _Atomic uint64_t write_pos;
    _Atomic uint64_t read_pos;
    _Atomic uint64_t ring_underruns;
    _Atomic int32_t primed;
    _Atomic int32_t flush_req;
    _Atomic int32_t gain_q15;
    _Atomic int32_t disconnected;
    int16_t ring[RING_CAPACITY_FRAMES * CHANNELS];
} NativeAudioState;

static inline int16_t scale_sample_q15(int16_t s, int32_t gain) {
    int32_t v = ((int32_t)s * gain) >> 15;
    if (v > 32767) return 32767;
    if (v < -32768) return -32768;
    return (int16_t)v;
}

static aaudio_data_callback_result_t aaudio_data_cb(
    AAudioStream *stream, void *userData, void *audioData, int32_t numFrames) {
    (void)stream;
    NativeAudioState *st = (NativeAudioState *)userData;
    int16_t *out = (int16_t *)audioData;
    if (numFrames <= 0) return AAUDIO_CALLBACK_RESULT_CONTINUE;

    if (atomic_load_explicit(&st->flush_req, memory_order_acquire) != 0) {
        uint64_t w = atomic_load_explicit(&st->write_pos, memory_order_acquire);
        atomic_store_explicit(&st->read_pos, w, memory_order_release);
        atomic_store_explicit(&st->flush_req, 0, memory_order_release);
        memset(out, 0, (size_t)numFrames * FRAME_BYTES);
        return AAUDIO_CALLBACK_RESULT_CONTINUE;
    }

    if (atomic_load_explicit(&st->primed, memory_order_acquire) == 0) {
        memset(out, 0, (size_t)numFrames * FRAME_BYTES);
        return AAUDIO_CALLBACK_RESULT_CONTINUE;
    }

    uint64_t r = atomic_load_explicit(&st->read_pos, memory_order_relaxed);
    uint64_t w = atomic_load_explicit(&st->write_pos, memory_order_acquire);
    uint64_t avail = w >= r ? (w - r) : 0;
    uint32_t want = (uint32_t)numFrames;
    uint32_t take = avail < want ? (uint32_t)avail : want;
    int32_t gain = atomic_load_explicit(&st->gain_q15, memory_order_relaxed);

    if (take > 0) {
        uint32_t idx = (uint32_t)(r & RING_MASK);
        uint32_t first = RING_CAPACITY_FRAMES - idx;
        if (first > take) first = take;
        uint32_t second = take - first;

        if (gain >= 32768) {
            memcpy(out, &st->ring[idx * CHANNELS], (size_t)first * FRAME_BYTES);
            if (second > 0) {
                memcpy(&out[first * CHANNELS], &st->ring[0], (size_t)second * FRAME_BYTES);
            }
        } else if (gain <= 0) {
            memset(out, 0, (size_t)take * FRAME_BYTES);
        } else {
            const int16_t *src1 = &st->ring[idx * CHANNELS];
            uint32_t n1 = first * CHANNELS;
            for (uint32_t i = 0; i < n1; ++i) {
                out[i] = scale_sample_q15(src1[i], gain);
            }
            if (second > 0) {
                const int16_t *src2 = &st->ring[0];
                int16_t *dst2 = &out[n1];
                uint32_t n2 = second * CHANNELS;
                for (uint32_t i = 0; i < n2; ++i) {
                    dst2[i] = scale_sample_q15(src2[i], gain);
                }
            }
        }
        atomic_store_explicit(&st->read_pos, r + take, memory_order_release);
    }

    if (take < want) {
        memset(&out[take * CHANNELS], 0, (size_t)(want - take) * FRAME_BYTES);
        uint64_t u = atomic_load_explicit(&st->ring_underruns, memory_order_relaxed);
        atomic_store_explicit(&st->ring_underruns, u + 1, memory_order_relaxed);
    }
    return AAUDIO_CALLBACK_RESULT_CONTINUE;
}

static void aaudio_error_cb(AAudioStream *stream, void *userData, aaudio_result_t error) {
    (void)stream;
    (void)error;
    NativeAudioState *st = (NativeAudioState *)userData;
    atomic_store_explicit(&st->disconnected, 1, memory_order_release);
}

JNIEXPORT jlong JNICALL
Java_io_pocketfit_remote_NativeAudioOutput_nativeOpen(JNIEnv *env, jclass cls, jint sampleRate) {
    (void)env;
    (void)cls;
    if (sampleRate <= 0 || !load_aaudio_api()) return 0;

    NativeAudioState *st = (NativeAudioState *)malloc(sizeof(NativeAudioState));
    if (!st) return 0;
    memset(st, 0, sizeof(NativeAudioState));
    atomic_store_explicit(&st->gain_q15, 32768, memory_order_relaxed);

    AAudioStreamBuilder *builder = NULL;
    if (g_api.createStreamBuilder(&builder) != AAUDIO_OK || !builder) {
        free(st);
        return 0;
    }

    g_api.builderSetDirection(builder, AAUDIO_DIRECTION_OUTPUT);
    g_api.builderSetSharingMode(builder, AAUDIO_SHARING_MODE_EXCLUSIVE);
    g_api.builderSetPerformanceMode(builder, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
    g_api.builderSetSampleRate(builder, sampleRate);
    g_api.builderSetChannelCount(builder, (int32_t)CHANNELS);
    g_api.builderSetFormat(builder, AAUDIO_FORMAT_PCM_I16);
    g_api.builderSetUsage(builder, AAUDIO_USAGE_GAME);
    g_api.builderSetContentType(builder, AAUDIO_CONTENT_TYPE_MUSIC);
    g_api.builderSetDataCallback(builder, aaudio_data_cb, st);
    g_api.builderSetErrorCallback(builder, aaudio_error_cb, st);

    AAudioStream *stream = NULL;
    aaudio_result_t rc = g_api.builderOpenStream(builder, &stream);
    g_api.builderDelete(builder);
    if (rc != AAUDIO_OK || !stream) {
        free(st);
        return 0;
    }

    int32_t actualRate = g_api.streamGetSampleRate(stream);
    if (actualRate != sampleRate) {
        g_api.streamClose(stream);
        free(st);
        return 0;
    }

    int32_t burst = g_api.streamGetFramesPerBurst(stream);
    if (burst > 0) {
        /* 2x burst is the standard minimal glitch-free hardware double buffer for AAudio MMAP. */
        g_api.streamSetBufferSizeInFrames(stream, burst * 2);
    }

    st->stream = stream;
    st->sample_rate = actualRate;
    st->frames_per_burst = burst;
    st->buffer_size_frames = g_api.streamGetBufferSizeInFrames(stream);
    st->buffer_capacity_frames = g_api.streamGetBufferCapacityInFrames(stream);
    st->sharing_mode = g_api.streamGetSharingMode(stream);
    st->performance_mode = g_api.streamGetPerformanceMode(stream);
    st->is_mmap = g_api.streamIsMMapUsed ? (g_api.streamIsMMapUsed(stream) ? 1 : 0) : -1;

    if (g_api.streamRequestStart(stream) != AAUDIO_OK) {
        g_api.streamClose(stream);
        free(st);
        return 0;
    }

    return (jlong)(uintptr_t)st;
}

JNIEXPORT jint JNICALL
Java_io_pocketfit_remote_NativeAudioOutput_nativeWrite(
    JNIEnv *env, jclass cls, jlong handle, jbyteArray pcm, jint offset, jint length) {
    (void)cls;
    NativeAudioState *st = (NativeAudioState *)(uintptr_t)handle;
    if (!st || length <= 0 || (length % (jint)FRAME_BYTES) != 0) return 0;

    /* Wait briefly if a flush handshake with the audio callback is in flight. */
    for (int spins = 0; spins < 50 && atomic_load_explicit(&st->flush_req, memory_order_acquire) != 0; ++spins) {
        sched_yield();
    }

    uint32_t totalFrames = (uint32_t)length / FRAME_BYTES;
    uint32_t writtenFrames = 0;
    int16_t scratch[512 * CHANNELS];

    while (writtenFrames < totalFrames) {
        uint64_t w = atomic_load_explicit(&st->write_pos, memory_order_relaxed);
        uint64_t r = atomic_load_explicit(&st->read_pos, memory_order_acquire);
        uint64_t used = w >= r ? (w - r) : RING_CAPACITY_FRAMES;
        if (used >= RING_CAPACITY_FRAMES - 1u) {
            break;
        }
        uint32_t freeSpace = (uint32_t)((RING_CAPACITY_FRAMES - 1u) - used);
        uint32_t chunk = totalFrames - writtenFrames;
        if (chunk > freeSpace) chunk = freeSpace;
        if (chunk > 512u) chunk = 512u;

        (*env)->GetByteArrayRegion(env, pcm,
            offset + (jint)(writtenFrames * FRAME_BYTES),
            (jint)(chunk * FRAME_BYTES),
            (jbyte *)scratch);
        if ((*env)->ExceptionCheck(env)) return -1;

        uint32_t idx = (uint32_t)(w & RING_MASK);
        uint32_t first = RING_CAPACITY_FRAMES - idx;
        if (first > chunk) first = chunk;
        uint32_t second = chunk - first;

        memcpy(&st->ring[idx * CHANNELS], scratch, (size_t)first * FRAME_BYTES);
        if (second > 0) {
            memcpy(&st->ring[0], &scratch[first * CHANNELS], (size_t)second * FRAME_BYTES);
        }
        atomic_store_explicit(&st->write_pos, w + chunk, memory_order_release);
        writtenFrames += chunk;
    }

    return (jint)(writtenFrames * FRAME_BYTES);
}

JNIEXPORT void JNICALL
Java_io_pocketfit_remote_NativeAudioOutput_nativeSetPrimed(JNIEnv *env, jclass cls, jlong handle, jboolean primed) {
    (void)env;
    (void)cls;
    NativeAudioState *st = (NativeAudioState *)(uintptr_t)handle;
    if (!st) return;
    atomic_store_explicit(&st->primed, primed ? 1 : 0, memory_order_release);
}

JNIEXPORT void JNICALL
Java_io_pocketfit_remote_NativeAudioOutput_nativeFlush(JNIEnv *env, jclass cls, jlong handle) {
    (void)env;
    (void)cls;
    NativeAudioState *st = (NativeAudioState *)(uintptr_t)handle;
    if (!st) return;
    atomic_store_explicit(&st->primed, 0, memory_order_release);
    atomic_store_explicit(&st->flush_req, 1, memory_order_release);
}

JNIEXPORT void JNICALL
Java_io_pocketfit_remote_NativeAudioOutput_nativeSetVolume(JNIEnv *env, jclass cls, jlong handle, jfloat gain) {
    (void)env;
    (void)cls;
    NativeAudioState *st = (NativeAudioState *)(uintptr_t)handle;
    if (!st) return;
    if (gain < 0.0f) gain = 0.0f;
    if (gain > 1.0f) gain = 1.0f;
    atomic_store_explicit(&st->gain_q15, (int32_t)(gain * 32768.0f + 0.5f), memory_order_relaxed);
}

JNIEXPORT jint JNICALL
Java_io_pocketfit_remote_NativeAudioOutput_nativeQueuedFrames(JNIEnv *env, jclass cls, jlong handle) {
    (void)env;
    (void)cls;
    NativeAudioState *st = (NativeAudioState *)(uintptr_t)handle;
    if (!st) return 0;
    uint64_t w = atomic_load_explicit(&st->write_pos, memory_order_acquire);
    uint64_t r = atomic_load_explicit(&st->read_pos, memory_order_acquire);
    return w >= r ? (jint)(w - r) : 0;
}

JNIEXPORT jint JNICALL
Java_io_pocketfit_remote_NativeAudioOutput_nativeUnderrunCount(JNIEnv *env, jclass cls, jlong handle) {
    (void)env;
    (void)cls;
    NativeAudioState *st = (NativeAudioState *)(uintptr_t)handle;
    if (!st) return 0;
    int32_t hwXRuns = g_api.streamGetXRunCount(st->stream);
    if (hwXRuns < 0) hwXRuns = 0;
    uint64_t ringUnderruns = atomic_load_explicit(&st->ring_underruns, memory_order_relaxed);
    return (jint)((uint64_t)hwXRuns + ringUnderruns);
}

JNIEXPORT jboolean JNICALL
Java_io_pocketfit_remote_NativeAudioOutput_nativeIsDisconnected(JNIEnv *env, jclass cls, jlong handle) {
    (void)env;
    (void)cls;
    NativeAudioState *st = (NativeAudioState *)(uintptr_t)handle;
    if (!st) return JNI_TRUE;
    return atomic_load_explicit(&st->disconnected, memory_order_acquire) != 0 ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_io_pocketfit_remote_NativeAudioOutput_nativeEstimatedTotalLatencyMs(JNIEnv *env, jclass cls, jlong handle) {
    (void)env;
    (void)cls;
    NativeAudioState *st = (NativeAudioState *)(uintptr_t)handle;
    if (!st || !st->stream || st->sample_rate <= 0) return -1;

    int64_t framePos = 0;
    int64_t timeNs = 0;
    if (g_api.streamGetTimestamp(st->stream, CLOCK_MONOTONIC, &framePos, &timeNs) != AAUDIO_OK || framePos <= 0) {
        return -1;
    }

    int64_t written = g_api.streamGetFramesWritten(st->stream);
    struct timespec nowTs;
    if (clock_gettime(CLOCK_MONOTONIC, &nowTs) != 0) return -1;
    int64_t nowNs = (int64_t)nowTs.tv_sec * 1000000000LL + (int64_t)nowTs.tv_nsec;

    int64_t hwPendingFrames = written - framePos;
    int64_t ageMs = (nowNs - timeNs) / 1000000LL;
    if (hwPendingFrames < 0 || hwPendingFrames > st->sample_rate || ageMs < -50 || ageMs > 250) {
        return -1;
    }
    int64_t hwMs = (hwPendingFrames * 1000LL) / st->sample_rate - ageMs;
    if (hwMs < 0) hwMs = 0;

    uint64_t w = atomic_load_explicit(&st->write_pos, memory_order_acquire);
    uint64_t r = atomic_load_explicit(&st->read_pos, memory_order_acquire);
    int64_t ringMs = w >= r ? (int64_t)((w - r) * 1000ULL / (uint64_t)st->sample_rate) : 0;
    int64_t totalMs = hwMs + ringMs;
    return totalMs <= 400 ? (jint)totalMs : -1;
}

JNIEXPORT void JNICALL
Java_io_pocketfit_remote_NativeAudioOutput_nativeGetInfo(JNIEnv *env, jclass cls, jlong handle, jintArray outInfo) {
    (void)cls;
    NativeAudioState *st = (NativeAudioState *)(uintptr_t)handle;
    if (!st || !outInfo) return;
    jint vals[6] = {
        st->sharing_mode,
        st->performance_mode,
        st->frames_per_burst,
        st->buffer_size_frames,
        st->buffer_capacity_frames,
        st->is_mmap
    };
    (*env)->SetIntArrayRegion(env, outInfo, 0, 6, vals);
}

JNIEXPORT void JNICALL
Java_io_pocketfit_remote_NativeAudioOutput_nativeClose(JNIEnv *env, jclass cls, jlong handle) {
    (void)env;
    (void)cls;
    NativeAudioState *st = (NativeAudioState *)(uintptr_t)handle;
    if (!st) return;
    atomic_store_explicit(&st->primed, 0, memory_order_release);
    if (st->stream) {
        g_api.streamRequestStop(st->stream);
        g_api.streamClose(st->stream);
        st->stream = NULL;
    }
    free(st);
}
