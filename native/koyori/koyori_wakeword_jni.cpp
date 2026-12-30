#include <jni.h>
#include <android/log.h>

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <iterator>
#include <new>
#include <string>

#include "KoyoriCMD.h"
#include "resample24_to_16.h"
#include "resample48_to_16.h"

namespace {

constexpr const char* kLogTag = "KoyoriWake";
constexpr uint16_t kWakeIntentId = 1;
constexpr float kDefaultThreshold = 0.74f;
constexpr int kMinUtterancePeak = 300;
constexpr size_t kMinKanaBytes = 9; // At least 3 UTF-8 kana symbols (3 bytes each)

// Phonetic aliases for "ねぇみゅーず" tuned against Japanese speech synthesis & false-trigger phrases.
constexpr const char* kWakeAliases[] = {
    "ねえみゅうず",
    "ねぇみゅーず",
    "ねえみうず",
    "ねぇみうず",
    "ねえみゅず",
    "ねぇみゅず",
    "ねみゅうず",
};

struct KoyoriWakeCtx {
    KoyoriCMD<8> cmd;
    muse_ww_resampler24_t* resampler24 = nullptr;
    muse_ww_resampler48_t* resampler48 = nullptr;
    int last_rate = 0;
    bool suppressed = false;
    float threshold = kDefaultThreshold;
    int utterance_peak = 0;
    int recent_peaks[32] = {};
    unsigned ring_pos = 0;
    bool fired_in_call = false;
    float peak_score = 0.0f;
    float peak_mean = 0.0f;
    std::string last_kana;
};

void clearAmplitudeState(KoyoriWakeCtx* ctx) {
    ctx->utterance_peak = 0;
    std::fill(std::begin(ctx->recent_peaks), std::end(ctx->recent_peaks), 0);
    ctx->ring_pos = 0;
}

int currentMaxPeak(const KoyoriWakeCtx* ctx) {
    int peak = ctx->utterance_peak;
    for (int p : ctx->recent_peaks) {
        if (p > peak) peak = p;
    }
    return peak;
}

void onKoyoriResult(const koyoricmd::Result& r, void* user) {
    auto* ctx = static_cast<KoyoriWakeCtx*>(user);
    if (ctx == nullptr || ctx->suppressed) return;

    const int peak = currentMaxPeak(ctx);
    clearAmplitudeState(ctx);

    const char* kana = r.kana != nullptr ? r.kana : "";
    const size_t kana_len = std::strlen(kana);
    if (r.truncated || peak < kMinUtterancePeak || kana_len < kMinKanaBytes) {
        __android_log_print(
            ANDROID_LOG_DEBUG,
            kLogTag,
            "Ignored fragment: kana=\"%s\" score=%.3f peak=%d truncated=%d",
            kana,
            r.confidence,
            peak,
            r.truncated ? 1 : 0
        );
        return;
    }

    ctx->last_kana = kana;
    if (r.confidence > ctx->peak_score) {
        ctx->peak_score = r.confidence;
    }
    if (r.confidence > ctx->peak_mean) {
        ctx->peak_mean = r.confidence;
    }

    const bool accepted = !r.truncated && r.id == kWakeIntentId && r.confidence >= ctx->threshold;
    __android_log_print(
        ANDROID_LOG_INFO,
        kLogTag,
        "Utterance: kana=\"%s\" score=%.3f threshold=%.2f peak=%d accepted=%d",
        kana,
        r.confidence,
        ctx->threshold,
        peak,
        accepted ? 1 : 0
    );
    if (accepted) {
        ctx->fired_in_call = true;
    }
}

bool initDictionary(KoyoriWakeCtx* ctx) {
    ctx->cmd.clear();
    for (const char* alias : kWakeAliases) {
        if (!ctx->cmd.add(kWakeIntentId, alias)) {
            return false;
        }
    }
    ctx->cmd.endpointSteps(26);
    ctx->cmd.quickExact(true);
    ctx->cmd.weighted(true);
    ctx->cmd.threshold(ctx->threshold);
    ctx->cmd.onResult(onKoyoriResult, ctx);
    return true;
}

void selectRate(KoyoriWakeCtx* ctx, int rate) {
    if (ctx->last_rate == rate) return;
    if (ctx->last_rate == 24000) {
        muse_ww_resampler24_reset(ctx->resampler24);
    } else if (ctx->last_rate == 48000) {
        muse_ww_resampler48_reset(ctx->resampler48);
    }
    ctx->last_rate = rate;
}

void feed16kInternal(KoyoriWakeCtx* ctx, const int16_t* pcm, size_t samples) {
    size_t offset = 0;
    while (offset < samples) {
        const size_t step = std::min<size_t>(160, samples - offset);
        int block_peak = 0;
        for (size_t i = 0; i < step; ++i) {
            const int v = std::abs(static_cast<int>(pcm[offset + i]));
            if (v > block_peak) block_peak = v;
        }
        ctx->recent_peaks[ctx->ring_pos++ & 31u] = block_peak;
        if (ctx->cmd.inSpeech()) {
            ctx->utterance_peak = currentMaxPeak(ctx);
        }
        ctx->cmd.feed(pcm + offset, step);
        if (ctx->cmd.inSpeech()) {
            ctx->utterance_peak = currentMaxPeak(ctx);
        }
        offset += step;
    }
}

KoyoriWakeCtx* fromHandle(jlong handle) {
    return reinterpret_cast<KoyoriWakeCtx*>(static_cast<uintptr_t>(handle));
}

bool isValidThreshold(float t) {
    return std::isfinite(t) && t > 0.0f && t < 1.0f;
}

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_jp_nuits_echomuse_wakeword_KoyoriWakeWordNative_nativeCreate(
    JNIEnv* env,
    jclass clazz,
    jfloat threshold
) {
    (void)env;
    (void)clazz;
    const float initial_threshold = (threshold == 0.0f) ? kDefaultThreshold : threshold;
    if (!isValidThreshold(initial_threshold)) {
        return 0;
    }
    auto* ctx = new (std::nothrow) KoyoriWakeCtx();
    if (ctx == nullptr) {
        return 0;
    }
    ctx->threshold = initial_threshold;
    ctx->resampler24 = muse_ww_resampler24_create();
    ctx->resampler48 = muse_ww_resampler48_create();
    if (ctx->resampler24 == nullptr || ctx->resampler48 == nullptr || !initDictionary(ctx)) {
        if (ctx->resampler24 != nullptr) muse_ww_resampler24_destroy(ctx->resampler24);
        if (ctx->resampler48 != nullptr) muse_ww_resampler48_destroy(ctx->resampler48);
        delete ctx;
        return 0;
    }
    return static_cast<jlong>(reinterpret_cast<uintptr_t>(ctx));
}

JNIEXPORT void JNICALL
Java_jp_nuits_echomuse_wakeword_KoyoriWakeWordNative_nativeDestroy(
    JNIEnv* env,
    jclass clazz,
    jlong handle
) {
    (void)env;
    (void)clazz;
    KoyoriWakeCtx* ctx = fromHandle(handle);
    if (ctx == nullptr) return;
    if (ctx->resampler24 != nullptr) {
        muse_ww_resampler24_destroy(ctx->resampler24);
        ctx->resampler24 = nullptr;
    }
    if (ctx->resampler48 != nullptr) {
        muse_ww_resampler48_destroy(ctx->resampler48);
        ctx->resampler48 = nullptr;
    }
    delete ctx;
}

JNIEXPORT jboolean JNICALL
Java_jp_nuits_echomuse_wakeword_KoyoriWakeWordNative_nativeReset(
    JNIEnv* env,
    jclass clazz,
    jlong handle,
    jfloat threshold
) {
    (void)env;
    (void)clazz;
    KoyoriWakeCtx* ctx = fromHandle(handle);
    if (ctx == nullptr || ctx->resampler24 == nullptr || ctx->resampler48 == nullptr) {
        return JNI_FALSE;
    }
    if (threshold != 0.0f && !isValidThreshold(threshold)) {
        return JNI_FALSE;
    }
    if (threshold > 0.0f) {
        ctx->threshold = threshold;
        ctx->cmd.threshold(threshold);
    }
    muse_ww_resampler24_reset(ctx->resampler24);
    muse_ww_resampler48_reset(ctx->resampler48);
    ctx->last_rate = 0;
    ctx->suppressed = false;
    ctx->cmd.reset();
    clearAmplitudeState(ctx);
    ctx->fired_in_call = false;
    ctx->peak_score = 0.0f;
    ctx->peak_mean = 0.0f;
    ctx->last_kana.clear();
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_jp_nuits_echomuse_wakeword_KoyoriWakeWordNative_nativeResetWindow(
    JNIEnv* env,
    jclass clazz,
    jlong handle,
    jfloat threshold
) {
    (void)env;
    (void)clazz;
    KoyoriWakeCtx* ctx = fromHandle(handle);
    if (ctx == nullptr) return JNI_FALSE;
    if (threshold != 0.0f && !isValidThreshold(threshold)) {
        return JNI_FALSE;
    }
    if (threshold > 0.0f) {
        ctx->threshold = threshold;
        ctx->cmd.threshold(threshold);
    }
    // Discard any speech started during preparation while keeping ambient MFCC mean when idle.
    if (ctx->cmd.inSpeech()) {
        ctx->cmd.reset();
    }
    clearAmplitudeState(ctx);
    ctx->fired_in_call = false;
    ctx->peak_score = 0.0f;
    ctx->peak_mean = 0.0f;
    ctx->last_kana.clear();
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_jp_nuits_echomuse_wakeword_KoyoriWakeWordNative_nativeSetSuppressed(
    JNIEnv* env,
    jclass clazz,
    jlong handle,
    jboolean suppressed
) {
    (void)env;
    (void)clazz;
    KoyoriWakeCtx* ctx = fromHandle(handle);
    if (ctx == nullptr || ctx->resampler24 == nullptr || ctx->resampler48 == nullptr) {
        return JNI_FALSE;
    }
    const bool want = (suppressed == JNI_TRUE);
    if (ctx->suppressed == want) {
        return JNI_TRUE;
    }
    ctx->suppressed = want;
    muse_ww_resampler24_reset(ctx->resampler24);
    muse_ww_resampler48_reset(ctx->resampler48);
    ctx->last_rate = 0;
    ctx->cmd.reset();
    clearAmplitudeState(ctx);
    ctx->fired_in_call = false;
    ctx->peak_score = 0.0f;
    ctx->peak_mean = 0.0f;
    ctx->last_kana.clear();
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_jp_nuits_echomuse_wakeword_KoyoriWakeWordNative_nativeIsSuppressed(
    JNIEnv* env,
    jclass clazz,
    jlong handle
) {
    (void)env;
    (void)clazz;
    KoyoriWakeCtx* ctx = fromHandle(handle);
    return (ctx != nullptr && ctx->suppressed) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_jp_nuits_echomuse_wakeword_KoyoriWakeWordNative_nativeSetThreshold(
    JNIEnv* env,
    jclass clazz,
    jlong handle,
    jfloat threshold
) {
    (void)env;
    (void)clazz;
    KoyoriWakeCtx* ctx = fromHandle(handle);
    if (ctx == nullptr || !isValidThreshold(threshold)) {
        return JNI_FALSE;
    }
    ctx->threshold = threshold;
    return ctx->cmd.threshold(threshold) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jfloat JNICALL
Java_jp_nuits_echomuse_wakeword_KoyoriWakeWordNative_nativeGetThreshold(
    JNIEnv* env,
    jclass clazz,
    jlong handle
) {
    (void)env;
    (void)clazz;
    KoyoriWakeCtx* ctx = fromHandle(handle);
    return ctx != nullptr ? ctx->threshold : 0.0f;
}

JNIEXPORT jint JNICALL
Java_jp_nuits_echomuse_wakeword_KoyoriWakeWordNative_nativeFeed16k(
    JNIEnv* env,
    jclass clazz,
    jlong handle,
    jshortArray pcm16k,
    jint frames
) {
    (void)clazz;
    KoyoriWakeCtx* ctx = fromHandle(handle);
    if (ctx == nullptr || pcm16k == nullptr || frames < 0) {
        return -1;
    }
    if (frames == 0) {
        selectRate(ctx, 16000);
        return 0;
    }
    const jsize len = env->GetArrayLength(pcm16k);
    if (frames > len) return -1;
    if (ctx->suppressed) return 0;

    jshort* in_ptr = env->GetShortArrayElements(pcm16k, nullptr);
    if (in_ptr == nullptr) return -1;
    selectRate(ctx, 16000);

    ctx->fired_in_call = false;
    feed16kInternal(ctx, reinterpret_cast<const int16_t*>(in_ptr), static_cast<size_t>(frames));
    const int rc = ctx->fired_in_call ? 1 : 0;
    ctx->fired_in_call = false;

    env->ReleaseShortArrayElements(pcm16k, in_ptr, JNI_ABORT);
    return rc;
}

JNIEXPORT jint JNICALL
Java_jp_nuits_echomuse_wakeword_KoyoriWakeWordNative_nativeFeed24k(
    JNIEnv* env,
    jclass clazz,
    jlong handle,
    jshortArray pcm24k,
    jint frames
) {
    (void)clazz;
    KoyoriWakeCtx* ctx = fromHandle(handle);
    if (ctx == nullptr || ctx->resampler24 == nullptr || pcm24k == nullptr || frames < 0) {
        return -1;
    }
    if (frames == 0) {
        selectRate(ctx, 24000);
        return 0;
    }
    const jsize len = env->GetArrayLength(pcm24k);
    if (frames > len) return -1;
    if (ctx->suppressed) return 0;

    jshort* in_ptr = env->GetShortArrayElements(pcm24k, nullptr);
    if (in_ptr == nullptr) return -1;
    selectRate(ctx, 24000);

    int16_t stack_out[1600];
    ctx->fired_in_call = false;
    int offset = 0;
    while (offset < frames) {
        int chunk = frames - offset;
        if (chunk > 2394) chunk = 2394;
        const size_t n16 = muse_ww_resampler24_feed(
            ctx->resampler24,
            reinterpret_cast<const int16_t*>(in_ptr + offset),
            static_cast<size_t>(chunk),
            stack_out
        );
        if (n16 > 0) {
            feed16kInternal(ctx, stack_out, n16);
        }
        offset += chunk;
    }
    const int rc = ctx->fired_in_call ? 1 : 0;
    ctx->fired_in_call = false;

    env->ReleaseShortArrayElements(pcm24k, in_ptr, JNI_ABORT);
    return rc;
}

JNIEXPORT jint JNICALL
Java_jp_nuits_echomuse_wakeword_KoyoriWakeWordNative_nativeFeed48k(
    JNIEnv* env,
    jclass clazz,
    jlong handle,
    jshortArray pcm48k,
    jint frames
) {
    (void)clazz;
    KoyoriWakeCtx* ctx = fromHandle(handle);
    if (ctx == nullptr || ctx->resampler48 == nullptr || pcm48k == nullptr || frames < 0) {
        return -1;
    }
    if (frames == 0) {
        selectRate(ctx, 48000);
        return 0;
    }
    const jsize len = env->GetArrayLength(pcm48k);
    if (frames > len) return -1;
    if (ctx->suppressed) return 0;

    jshort* in_ptr = env->GetShortArrayElements(pcm48k, nullptr);
    if (in_ptr == nullptr) return -1;
    selectRate(ctx, 48000);

    int16_t stack_out[1600];
    ctx->fired_in_call = false;
    int offset = 0;
    while (offset < frames) {
        int chunk = frames - offset;
        if (chunk > 4797) chunk = 4797;
        const size_t n16 = muse_ww_resampler48_feed(
            ctx->resampler48,
            reinterpret_cast<const int16_t*>(in_ptr + offset),
            static_cast<size_t>(chunk),
            stack_out
        );
        if (n16 > 0) {
            feed16kInternal(ctx, stack_out, n16);
        }
        offset += chunk;
    }
    const int rc = ctx->fired_in_call ? 1 : 0;
    ctx->fired_in_call = false;

    env->ReleaseShortArrayElements(pcm48k, in_ptr, JNI_ABORT);
    return rc;
}

JNIEXPORT jint JNICALL
Java_jp_nuits_echomuse_wakeword_KoyoriWakeWordNative_nativeFlush(
    JNIEnv* env,
    jclass clazz,
    jlong handle
) {
    (void)env;
    (void)clazz;
    KoyoriWakeCtx* ctx = fromHandle(handle);
    if (ctx == nullptr) return -1;
    if (ctx->suppressed) return 0;

    const int peak = currentMaxPeak(ctx);
    if (peak < kMinUtterancePeak && !ctx->cmd.inSpeech()) {
        return 0;
    }
    ctx->utterance_peak = peak;
    ctx->fired_in_call = false;
    ctx->cmd.finish();
    clearAmplitudeState(ctx);
    const int rc = ctx->fired_in_call ? 1 : 0;
    ctx->fired_in_call = false;
    return rc;
}

JNIEXPORT jfloat JNICALL
Java_jp_nuits_echomuse_wakeword_KoyoriWakeWordNative_nativeTakePeakScore(
    JNIEnv* env,
    jclass clazz,
    jlong handle
) {
    (void)env;
    (void)clazz;
    KoyoriWakeCtx* ctx = fromHandle(handle);
    if (ctx == nullptr) return 0.0f;
    const float score = ctx->peak_score;
    ctx->peak_score = 0.0f;
    return score;
}

JNIEXPORT jfloat JNICALL
Java_jp_nuits_echomuse_wakeword_KoyoriWakeWordNative_nativeTakePeakWindowMean(
    JNIEnv* env,
    jclass clazz,
    jlong handle
) {
    (void)env;
    (void)clazz;
    KoyoriWakeCtx* ctx = fromHandle(handle);
    if (ctx == nullptr) return 0.0f;
    const float mean = ctx->peak_mean;
    ctx->peak_mean = 0.0f;
    return mean;
}

JNIEXPORT jstring JNICALL
Java_jp_nuits_echomuse_wakeword_KoyoriWakeWordNative_nativeTakeLastKana(
    JNIEnv* env,
    jclass clazz,
    jlong handle
) {
    (void)clazz;
    KoyoriWakeCtx* ctx = fromHandle(handle);
    if (ctx == nullptr || ctx->last_kana.empty()) {
        return env->NewStringUTF("");
    }
    std::string kana = std::move(ctx->last_kana);
    ctx->last_kana.clear();
    return env->NewStringUTF(kana.c_str());
}

} // extern "C"
