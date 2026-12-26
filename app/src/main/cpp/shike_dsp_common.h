#pragma once

#include <algorithm>
#include <cmath>
#include <cstdint>

namespace shike_audio {

constexpr int kNsSampleRate = 16000;
constexpr int kNsFrameSamples = 160;    // 10ms @ 16kHz
constexpr int kNsDelaySamples16k = 96;  // WebRtcNs STFT overlap-add delay (256 - 160)
constexpr int kRnnSampleRate = 48000;
constexpr int kRnnFrameSamples = 480;   // 10ms @ 48kHz
constexpr int kMaxChannels = 2;
constexpr double kPcm16Scale = 32768.0;
constexpr double kPi = 3.14159265358979323846;

// 25 frames @ 10ms = 250ms hangover protecting word tails & trailing consonants
constexpr int kVadHangoverFrames = 25;
// 50 frames @ 10ms = 500ms AGC step interval (±1 dB per step, click-free)
constexpr int kAgcUpdateIntervalFrames = 50;
// Hysteresis hold duration: 150 frames @ 10ms = 1.5s
constexpr int kSceneSwitchHoldFrames = 150;
// Pause hysteresis counter during extended silence (> 500ms since last active speech)
constexpr int kExtendedSilenceFrames = 50;

enum NoiseMode : int {
    kModeOff = 0,
    kModeLight = 1,
    kModeStandard = 2,
    kModeStrong = 3,
};

enum RecordingScene : int {
    kSceneAuto = 0,
    kSceneMeeting = 1,
    kSceneNearField = 2,
};

enum DetectedSceneCode : int {
    kDetectedAnalyzing = 0,
    kDetectedMeeting = 1,
    kDetectedNearField = 2,
};

inline float clamp01(float value) {
    if (!std::isfinite(value)) {
        return (!std::isnan(value) && value > 0.0f) ? 1.0f : 0.0f;
    }
    return std::max(0.0f, std::min(1.0f, value));
}

inline float clampRange(float value, float lo, float hi) {
    if (!std::isfinite(value)) {
        return (!std::isnan(value) && value > 0.0f) ? hi : lo;
    }
    return std::max(lo, std::min(hi, value));
}

inline float lerp(float a, float b, float t) {
    return a + (b - a) * t;
}

inline float linearRamp(float x, float x0, float x1) {
    if (x1 <= x0) return (x >= x1) ? 1.0f : 0.0f;
    return clamp01((x - x0) / (x1 - x0));
}

inline int16_t clampToInt16(float value) {
    if (std::isnan(value)) return 0;
    if (value >= 32767.0f) return 32767;
    if (value <= -32768.0f) return -32768;
    return static_cast<int16_t>(std::lrintf(value));
}

// 将 16k/32k/48kHz 帧抗混叠抽取至 16kHz (160 samples)
template <typename SampleT>
inline void decimateTo16k(
    const SampleT* src,
    int srcLen,
    int factor,
    float boundarySample,
    int16_t* dst16k
) {
    if (factor == 1) {
        for (int k = 0; k < kNsFrameSamples; ++k) {
            dst16k[k] = clampToInt16(static_cast<float>(src[k]));
        }
        return;
    }
    if (factor == 2) {
        for (int k = 0; k < kNsFrameSamples; ++k) {
            const float xm1 = (k == 0) ? boundarySample : static_cast<float>(src[2 * k - 1]);
            const float x0 = static_cast<float>(src[2 * k]);
            const float xp1 = static_cast<float>(src[2 * k + 1]);
            dst16k[k] = clampToInt16(0.25f * xm1 + 0.50f * x0 + 0.25f * xp1);
        }
        return;
    }
    for (int k = 0; k < kNsFrameSamples; ++k) {
        const int center = 3 * k + 1;
        const float xm2 = (center - 2 < 0) ? boundarySample : static_cast<float>(src[center - 2]);
        const float xm1 = static_cast<float>(src[center - 1]);
        const float x0 = static_cast<float>(src[center]);
        const float xp1 = static_cast<float>(src[center + 1]);
        const float xp2 = (center + 2 < srcLen)
            ? static_cast<float>(src[center + 2])
            : static_cast<float>(src[srcLen - 1]);
        dst16k[k] = clampToInt16(
            0.15f * xm2 + 0.20f * xm1 + 0.30f * x0 + 0.20f * xp1 + 0.15f * xp2);
    }
}

struct BiquadHpf {
    double b0 = 1.0;
    double b1 = 0.0;
    double b2 = 0.0;
    double a1 = 0.0;
    double a2 = 0.0;
    double z1 = 0.0;
    double z2 = 0.0;

    void configure(int sampleRateHz, double cutoffHz) {
        const double omega = 2.0 * kPi * cutoffHz / static_cast<double>(sampleRateHz);
        const double cosW = std::cos(omega);
        const double sinW = std::sin(omega);
        const double q = 1.0 / std::sqrt(2.0);
        const double alpha = sinW / (2.0 * q);
        const double a0 = 1.0 + alpha;

        b0 = (1.0 + cosW) / (2.0 * a0);
        b1 = -(1.0 + cosW) / a0;
        b2 = (1.0 + cosW) / (2.0 * a0);
        a1 = (-2.0 * cosW) / a0;
        a2 = (1.0 - alpha) / a0;
        z1 = 0.0;
        z2 = 0.0;
    }

    inline float processSample(float input) {
        const double x = static_cast<double>(input);
        const double y = b0 * x + z1;
        z1 = b1 * x - a1 * y + z2;
        z2 = b2 * x - a2 * y;
        return static_cast<float>(y);
    }
};

// 将 16kHz (160 samples) 线性插值上采样至 32kHz (320) 或 48kHz (480)
inline void upsample16kLinear(
    const int16_t* src16k,
    float* dst,
    int factor,
    float& prevBoundarySample
) {
    if (factor == 2) {
        for (int k = 0; k < kNsFrameSamples; ++k) {
            const float cur = static_cast<float>(src16k[k]);
            const float next = static_cast<float>(src16k[std::min(k + 1, kNsFrameSamples - 1)]);
            dst[2 * k] = cur;
            dst[2 * k + 1] = 0.5f * (cur + next);
        }
    } else if (factor == 3) {
        for (int k = 0; k < kNsFrameSamples; ++k) {
            const float prev = (k == 0) ? prevBoundarySample : static_cast<float>(src16k[k - 1]);
            const float cur = static_cast<float>(src16k[k]);
            const float next = (k + 1 < kNsFrameSamples) ? static_cast<float>(src16k[k + 1]) : cur;
            dst[3 * k] = (1.0f / 3.0f) * prev + (2.0f / 3.0f) * cur;
            dst[3 * k + 1] = cur;
            dst[3 * k + 2] = (2.0f / 3.0f) * cur + (1.0f / 3.0f) * next;
        }
        prevBoundarySample = static_cast<float>(src16k[kNsFrameSamples - 1]);
    }
}

inline float computeVisualAmplitude(const int16_t* pcm, int usableShorts) {
    if (usableShorts <= 0) return 0.0f;
    double sumSq = 0.0;
    for (int i = 0; i < usableShorts; ++i) {
        const double norm = static_cast<double>(pcm[i]) / kPcm16Scale;
        sumSq += norm * norm;
    }
    const double rms = std::sqrt(sumSq / static_cast<double>(usableShorts));
    const float visual = static_cast<float>(std::sqrt(rms));
    if (std::isnan(visual)) return 0.0f;
    return std::max(0.0f, std::min(1.0f, visual));
}

} // namespace shike_audio
