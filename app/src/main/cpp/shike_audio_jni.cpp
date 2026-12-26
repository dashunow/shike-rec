#include <jni.h>
#include <algorithm>
#include <memory>
#include <vector>

#include "shike_audio_engine.h"

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_shike_rec_NativeAudioEngine_nativeCreate(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jint sampleRateHz,
    jint channels,
    jint modeOrdinal,
    jint sceneOrdinal,
    jboolean enableHpf,
    jboolean enableAgc
) {
    auto ctx = std::make_unique<shike_audio::EngineContext>();
    if (!ctx->init(
            static_cast<int>(sampleRateHz),
            static_cast<int>(channels),
            static_cast<int>(modeOrdinal),
            static_cast<int>(sceneOrdinal),
            enableHpf != JNI_FALSE,
            enableAgc != JNI_FALSE)) {
        return 0L;
    }
    return reinterpret_cast<jlong>(ctx.release());
}

JNIEXPORT jfloat JNICALL
Java_com_shike_rec_NativeAudioEngine_nativeProcessInterleavedPcm16(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jshortArray pcmArray,
    jint sampleCount
) {
    if (handle == 0L || pcmArray == nullptr) {
        return -1.0f;
    }
    if (sampleCount <= 0) {
        return 0.0f;
    }

    const jsize arrayLen = env->GetArrayLength(pcmArray);
    const int count = std::min(static_cast<int>(sampleCount), static_cast<int>(arrayLen));
    if (count <= 0) {
        return 0.0f;
    }

    auto* ctx = reinterpret_cast<shike_audio::EngineContext*>(handle);
    std::vector<int16_t>& scratch = ctx->getInterleavedScratch(count);
    env->GetShortArrayRegion(pcmArray, 0, count, scratch.data());
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return -1.0f;
    }

    const float level = ctx->processInterleaved(scratch.data(), count);
    if (!ctx->isOffMode()) {
        env->SetShortArrayRegion(pcmArray, 0, count, scratch.data());
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return -1.0f;
        }
    }
    return level;
}

JNIEXPORT jint JNICALL
Java_com_shike_rec_NativeAudioEngine_nativeGetDetectedSceneCode(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle
) {
    if (handle == 0L) {
        return static_cast<jint>(shike_audio::kDetectedAnalyzing);
    }
    auto* ctx = reinterpret_cast<shike_audio::EngineContext*>(handle);
    return static_cast<jint>(ctx->getDetectedSceneCode());
}

JNIEXPORT void JNICALL
Java_com_shike_rec_NativeAudioEngine_nativeDestroy(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle
) {
    if (handle != 0L) {
        auto* ctx = reinterpret_cast<shike_audio::EngineContext*>(handle);
        delete ctx;
    }
}

} // extern "C"
