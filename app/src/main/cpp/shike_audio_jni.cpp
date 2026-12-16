#include <jni.h>
#include <android/log.h>
#define LOG_TAG "ShiKeAudioJNI"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <memory>
#include <vector>

extern "C" {
#include "rnnoise.h"
#include "noise_suppression.h"
#include "agc.h"
}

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
    if (std::isnan(value)) return 0.0f;
    return std::max(0.0f, std::min(1.0f, value));
}

inline float clampRange(float value, float lo, float hi) {
    if (std::isnan(value)) return lo;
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

struct ChannelState {
    ChannelState() = default;
    ChannelState(const ChannelState&) = delete;
    ChannelState& operator=(const ChannelState&) = delete;

    BiquadHpf hpf;
    NsHandle* ns = nullptr;
    DenoiseState* rnn = nullptr;

    // 任意长度帧对齐缓冲区（输入残留 + 已处理输出队列，init 时预分配容量）
    std::vector<int16_t> inResidual;
    std::vector<int16_t> outResidual;

    // 跨 10ms 帧边界平滑状态
    float prevRawForDecim = 0.0f;
    float prevLowIn = 0.0f;
    float prevLowOut = 0.0f;
    float hbGainSmooth = 1.0f;
    std::vector<float> hbResidualDelay;
    size_t hbDelayPos = 0;

    // 预分配每帧工作区（稳态零堆分配）
    std::vector<float> hpfFrame;
    std::vector<int16_t> nsIn16k;
    std::vector<int16_t> nsOut16k;
    std::vector<float> nsLowUpsampledIn;
    std::vector<float> nsLowUpsampledOut;
    std::vector<float> rnnIn48k;
    std::vector<float> rnnOut48k;
    std::vector<float> rnnResampledOut;
    std::vector<int16_t> agcInFrame;

    ~ChannelState() {
        if (ns != nullptr) {
            WebRtcNs_Free(ns);
            ns = nullptr;
        }
        if (rnn != nullptr) {
            rnnoise_destroy(rnn);
            rnn = nullptr;
        }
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

class EngineContext {
public:
    ~EngineContext() {
        if (linkedAgc_ != nullptr) {
            WebRtcAgc_Free(linkedAgc_);
            linkedAgc_ = nullptr;
        }
    }

    bool init(
        int sampleRateHz,
        int channels,
        int modeOrdinal,
        int sceneOrdinal,
        bool enableHpf,
        bool enableAgc
    ) {
        if (sampleRateHz != 16000 && sampleRateHz != 32000 && sampleRateHz != 48000) {
            LOGE("Unsupported sample rate: %d", sampleRateHz);
            return false;
        }
        if (channels < 1 || channels > kMaxChannels) {
            LOGE("Unsupported channel count: %d", channels);
            return false;
        }
        if (modeOrdinal < kModeOff || modeOrdinal > kModeStrong) {
            LOGE("Unsupported mode ordinal: %d", modeOrdinal);
            return false;
        }
        if (sceneOrdinal < kSceneAuto || sceneOrdinal > kSceneNearField) {
            LOGE("Unsupported scene ordinal: %d", sceneOrdinal);
            return false;
        }

        sampleRateHz_ = sampleRateHz;
        channels_ = channels;
        mode_ = static_cast<NoiseMode>(modeOrdinal);
        scene_ = static_cast<RecordingScene>(sceneOrdinal);
        enableHpf_ = enableHpf;
        enableAgc_ = enableAgc;
        frameLen10ms_ = sampleRateHz / 100;
        factor16k_ = sampleRateHz / kNsSampleRate;

        // 重置场景感知器与动态控制状态
        resetAcousticState();

        if (linkedAgc_ != nullptr) {
            WebRtcAgc_Free(linkedAgc_);
            linkedAgc_ = nullptr;
        }
        channelsState_.clear();
        interleavedScratch_.reserve(static_cast<size_t>(frameLen10ms_) * static_cast<size_t>(channels_) * 16);

        if (mode_ == kModeOff) {
            hpfCutoffHz_ = 0.0;
            currentAgcGainDb_ = 0;
            return true;
        }

        channelsState_.reserve(static_cast<size_t>(channels_));
        for (int c = 0; c < channels_; ++c) {
            channelsState_.push_back(std::make_unique<ChannelState>());
        }

        hpfCutoffHz_ = enableHpf_ ? resolveHpfCutoffHz() : 0.0;
        currentAgcGainDb_ = enableAgc_ ? computeTargetAgcGainDb() : 0;
        const int nsPolicy = (scene_ == kSceneNearField) ? 0 : 1;

        if (enableAgc_) {
            linkedAgc_ = WebRtcAgc_Create();
            if (linkedAgc_ == nullptr ||
                WebRtcAgc_Init(linkedAgc_, 0, 255, kAgcModeFixedDigital, kNsSampleRate) != 0) {
                LOGE("WebRtcAgc init failed");
                return false;
            }
            if (!applyAgcConfig(linkedAgc_, currentAgcGainDb_)) {
                LOGE("WebRtcAgc_set_config failed");
                return false;
            }
            agcRefIn16k_.assign(static_cast<size_t>(kNsFrameSamples), 0);
            agcRefOut16k_.assign(static_cast<size_t>(kNsFrameSamples), 0);
        }

        for (int c = 0; c < channels_; ++c) {
            ChannelState& st = *channelsState_[static_cast<size_t>(c)];
            if (enableHpf_) {
                st.hpf.configure(sampleRateHz_, hpfCutoffHz_);
            }

            st.hpfFrame.assign(static_cast<size_t>(frameLen10ms_), 0.0f);
            st.agcInFrame.assign(static_cast<size_t>(frameLen10ms_), 0);
            st.inResidual.reserve(static_cast<size_t>(frameLen10ms_) * 16);
            st.outResidual.reserve(static_cast<size_t>(frameLen10ms_) * 16);
            // 预置 10ms 零延迟填充，确保任意长度输入块均可无断层对齐输出
            st.outResidual.assign(static_cast<size_t>(frameLen10ms_), 0);

            if (mode_ == kModeLight) {
                st.ns = WebRtcNs_Create();
                if (st.ns == nullptr ||
                    WebRtcNs_Init(st.ns, kNsSampleRate) != 0 ||
                    WebRtcNs_set_policy(st.ns, nsPolicy) != 0) {
                    LOGE("WebRtcNs init failed for channel %d", c);
                    return false;
                }
                st.nsIn16k.assign(static_cast<size_t>(kNsFrameSamples), 0);
                st.nsOut16k.assign(static_cast<size_t>(kNsFrameSamples), 0);
                if (factor16k_ > 1) {
                    st.nsLowUpsampledIn.assign(static_cast<size_t>(frameLen10ms_), 0.0f);
                    st.nsLowUpsampledOut.assign(static_cast<size_t>(frameLen10ms_), 0.0f);
                    st.hbResidualDelay.assign(
                        static_cast<size_t>(kNsDelaySamples16k * factor16k_),
                        0.0f
                    );
                    st.hbDelayPos = 0;
                }
            } else {
                st.rnn = rnnoise_create(nullptr);
                if (st.rnn == nullptr) {
                    LOGE("rnnoise_create failed for channel %d", c);
                    return false;
                }
                st.rnnIn48k.assign(static_cast<size_t>(kRnnFrameSamples), 0.0f);
                st.rnnOut48k.assign(static_cast<size_t>(kRnnFrameSamples), 0.0f);
                st.rnnResampledOut.assign(static_cast<size_t>(frameLen10ms_), 0.0f);
            }
        }

        return true;
    }

    bool isOffMode() const {
        return mode_ == kModeOff;
    }

    int getDetectedSceneCode() const {
        return detectedSceneCode_.load(std::memory_order_acquire);
    }

    float processInterleaved(int16_t* pcm, int totalShorts) {
        const int usableFrames = totalShorts / channels_;
        if (usableFrames <= 0) {
            return 0.0f;
        }
        const int usableShorts = usableFrames * channels_;

        // OFF 模式完整原声旁路：绝不修改任何 PCM 采样点
        if (mode_ == kModeOff) {
            return computeVisualAmplitude(pcm, usableShorts);
        }

        // 1. 解交错追加到各声道输入残留区
        for (int c = 0; c < channels_; ++c) {
            ChannelState& st = *channelsState_[static_cast<size_t>(c)];
            const size_t oldSize = st.inResidual.size();
            st.inResidual.resize(oldSize + static_cast<size_t>(usableFrames));
            for (int f = 0; f < usableFrames; ++f) {
                st.inResidual[oldSize + static_cast<size_t>(f)] = pcm[f * channels_ + c];
            }
        }

        // 2. 跨声道同步按完整 10ms 帧推进，支持立体声 ILD / 相关性联合场景感知
        size_t consumed = 0;
        const size_t totalIn = channelsState_[0]->inResidual.size();
        const size_t frameStep = static_cast<size_t>(frameLen10ms_);
        while (totalIn - consumed >= frameStep) {
            process10msMultiChannelFrame(consumed);
            consumed += frameStep;
        }

        // 3. 清理已消费输入并按请求帧数回写交错缓冲区，严格不越界
        for (int c = 0; c < channels_; ++c) {
            ChannelState& st = *channelsState_[static_cast<size_t>(c)];
            if (consumed > 0) {
                st.inResidual.erase(
                    st.inResidual.begin(),
                    st.inResidual.begin() + static_cast<std::ptrdiff_t>(consumed)
                );
            }

            const size_t available = st.outResidual.size();
            const int toCopy = std::min(usableFrames, static_cast<int>(available));
            for (int f = 0; f < toCopy; ++f) {
                pcm[f * channels_ + c] = st.outResidual[static_cast<size_t>(f)];
            }
            for (int f = toCopy; f < usableFrames; ++f) {
                pcm[f * channels_ + c] = 0;
            }
            if (toCopy > 0) {
                st.outResidual.erase(
                    st.outResidual.begin(),
                    st.outResidual.begin() + static_cast<std::ptrdiff_t>(toCopy)
                );
            }
        }

        return computeVisualAmplitude(pcm, usableShorts);
    }

    std::vector<int16_t>& getInterleavedScratch(int minShorts) {
        if (static_cast<int>(interleavedScratch_.size()) < minShorts) {
            interleavedScratch_.resize(static_cast<size_t>(minShorts));
        }
        return interleavedScratch_;
    }

private:
    void resetAcousticState() {
        if (scene_ == kSceneMeeting) {
            meetingWeight_ = 1.0f;
            detectedSceneCode_.store(kDetectedMeeting, std::memory_order_release);
        } else if (scene_ == kSceneNearField) {
            meetingWeight_ = 0.0f;
            detectedSceneCode_.store(kDetectedNearField, std::memory_order_release);
        } else {
            meetingWeight_ = 0.5f;
            detectedSceneCode_.store(kDetectedAnalyzing, std::memory_order_release);
        }

        hasNoiseEstimate_ = false;
        noiseFloorDbfs_ = -55.0f;
        speechLevelDbfs_ = -26.0f;
        speechSpreadDb_ = 3.0f;
        quietSpeechRatio_ = 0.5f;
        stereoDiffuseScore_ = 0.5f;

        totalFrames_ = 0;
        activeSpeechFrames_ = 0;
        silenceRunFrames_ = 0;
        switchHoldFrames_ = 0;

        vadGainSmooth_ = 1.0f;
        vadHangoverFrames_ = 0;
        agcUpdateFrameCounter_ = 0;
        agcLinearGainSmooth_ = 1.0f;
    }

    double resolveHpfCutoffHz() const {
        if (scene_ == kSceneNearField) return 85.0;
        if (scene_ == kSceneMeeting) return 100.0;
        return (mode_ == kModeStrong) ? 95.0 : 90.0;
    }

    int16_t computeTargetAgcGainDb() const {
        float meetingQuietGain = 15.0f;
        float meetingNoisyGain = 9.0f;
        float nearFieldGain = 6.0f;

        if (mode_ == kModeStandard) {
            meetingQuietGain = 14.0f;
            meetingNoisyGain = 9.0f;
            nearFieldGain = 5.0f;
        } else if (mode_ == kModeLight) {
            meetingQuietGain = 11.0f;
            meetingNoisyGain = 7.0f;
            nearFieldGain = 4.0f;
        }

        // 高噪会议防抽吸：噪声底从 -45 dBFS 上升到 -30 dBFS 时线性压低远场 AGC 增益
        const float noiseThrottleT = clamp01((noiseFloorDbfs_ - (-45.0f)) / 15.0f);
        const float meetingGain = lerp(meetingQuietGain, meetingNoisyGain, noiseThrottleT);
        const float clampedNearField = std::min(7.0f, nearFieldGain);
        const float blended = lerp(clampedNearField, meetingGain, meetingWeight_);
        return static_cast<int16_t>(std::lrintf(blended));
    }

    static bool applyAgcConfig(void* agcHandle, int16_t compressionGainDb) {
        WebRtcAgcConfig agcCfg;
        agcCfg.targetLevelDbfs = 3;
        agcCfg.compressionGaindB = compressionGainDb;
        agcCfg.limiterEnable = kAgcTrue;
        return WebRtcAgc_set_config(agcHandle, agcCfg) == 0;
    }

    void process10msMultiChannelFrame(size_t inOffset) {
        // 第 1 级：每声道独立二阶 Butterworth 高通（受 enableHpf_ 控制）+ 降噪前声学特征提取
        double chSumSq[kMaxChannels] = {0.0, 0.0};
        float chDbfs[kMaxChannels] = {-120.0f, -120.0f};
        const double invFrameLen = 1.0 / static_cast<double>(frameLen10ms_);

        for (int c = 0; c < channels_; ++c) {
            ChannelState& st = *channelsState_[static_cast<size_t>(c)];
            const int16_t* inFrame = st.inResidual.data() + inOffset;
            double sumSq = 0.0;
            if (enableHpf_) {
                for (int i = 0; i < frameLen10ms_; ++i) {
                    const float y = st.hpf.processSample(static_cast<float>(inFrame[i]));
                    st.hpfFrame[static_cast<size_t>(i)] = y;
                    const double norm = static_cast<double>(y) / kPcm16Scale;
                    sumSq += norm * norm;
                }
            } else {
                for (int i = 0; i < frameLen10ms_; ++i) {
                    const float y = static_cast<float>(inFrame[i]);
                    st.hpfFrame[static_cast<size_t>(i)] = y;
                    const double norm = static_cast<double>(y) / kPcm16Scale;
                    sumSq += norm * norm;
                }
            }
            chSumSq[c] = sumSq;
            const double rms = std::sqrt(sumSq * invFrameLen);
            chDbfs[c] = static_cast<float>(20.0 * std::log10(std::max(rms, 1e-6)));
        }

        // 合并帧 RMS（dBFS）与立体声弥散线索（ILD + 归一化互相关）
        double totalMeanSq = chSumSq[0] * invFrameLen;
        if (channels_ == 2) {
            totalMeanSq = 0.5 * (chSumSq[0] + chSumSq[1]) * invFrameLen;
        }
        const float frameRmsDbfs = static_cast<float>(
            20.0 * std::log10(std::max(std::sqrt(totalMeanSq), 1e-6))
        );

        float frameDiffuse = 0.5f;
        const bool hasStereoCues = (channels_ == 2);
        if (hasStereoCues) {
            const float ildDb = std::fabs(chDbfs[0] - chDbfs[1]);
            const float* ch0 = channelsState_[0]->hpfFrame.data();
            const float* ch1 = channelsState_[1]->hpfFrame.data();
            double cross = 0.0;
            for (int i = 0; i < frameLen10ms_; ++i) {
                cross += (static_cast<double>(ch0[i]) / kPcm16Scale) *
                         (static_cast<double>(ch1[i]) / kPcm16Scale);
            }
            const double denom = std::sqrt(chSumSq[0] * chSumSq[1]);
            const float absCorr = (denom > 1e-12)
                ? static_cast<float>(std::min(1.0, std::fabs(cross) / denom))
                : 0.0f;

            // 低 ILD + 中低相关性 => 远场弥散声场；高 ILD 或高直达相关性 => 近场直达声
            const float ildMeeting = 1.0f - linearRamp(ildDb, 1.5f, 5.0f);
            const float corrMeeting = 1.0f - linearRamp(absCorr, 0.45f, 0.85f);
            frameDiffuse = ildMeeting * corrMeeting;
        }

        // 第 2 级：降噪核心（WebRTC NS 或 RNNoise），同时获取本帧语音概率 vadProb
        float chVad[kMaxChannels] = {0.0f, 0.0f};
        const float* chDenoised[kMaxChannels] = {nullptr, nullptr};

        if (mode_ == kModeLight) {
            for (int c = 0; c < channels_; ++c) {
                chVad[c] = processWebRtcNs(*channelsState_[static_cast<size_t>(c)]);
            }
        } else {
            for (int c = 0; c < channels_; ++c) {
                chDenoised[c] = processRnnoiseCore(*channelsState_[static_cast<size_t>(c)], chVad[c]);
            }
        }

        const float frameVadProb = (channels_ == 2) ? std::max(chVad[0], chVad[1]) : chVad[0];

        // 第 3 级：实时声学场景感知器更新（静音冻结，绝不漂移）
        updateSceneEstimator(frameRmsDbfs, frameVadProb, frameDiffuse, hasStereoCues);

        // 第 4 级：RNNoise 场景联动湿干比 / 防吞弱音软门控（立体声联动防声像偏移，逐采样斜坡零拉链声）
        if (mode_ == kModeStandard || mode_ == kModeStrong) {
            applySceneAdaptiveRnnoisePost(chDenoised, frameVadProb);
        }

        // 第 5 级：SNR 联动防抽吸无爆音动态 AGC（10ms 真实 16kHz 时基 + 立体声联动防声像偏移）
        if (enableAgc_ && linkedAgc_ != nullptr) {
            ++agcUpdateFrameCounter_;
            if (agcUpdateFrameCounter_ >= kAgcUpdateIntervalFrames) {
                agcUpdateFrameCounter_ = 0;
                const int16_t targetDb = computeTargetAgcGainDb();
                if (targetDb != currentAgcGainDb_) {
                    if (targetDb > currentAgcGainDb_) {
                        ++currentAgcGainDb_;
                    } else {
                        --currentAgcGainDb_;
                    }
                    applyAgcConfig(linkedAgc_, currentAgcGainDb_);
                }
            }

            int refChannel = 0;
            if (channels_ == 2) {
                double e0 = 0.0;
                double e1 = 0.0;
                const int16_t* p0 = channelsState_[0]->agcInFrame.data();
                const int16_t* p1 = channelsState_[1]->agcInFrame.data();
                for (int i = 0; i < frameLen10ms_; ++i) {
                    e0 += static_cast<double>(p0[i]) * static_cast<double>(p0[i]);
                    e1 += static_cast<double>(p1[i]) * static_cast<double>(p1[i]);
                }
                if (e1 > e0) {
                    refChannel = 1;
                }
            }

            const int16_t* refSrc = channelsState_[static_cast<size_t>(refChannel)]->agcInFrame.data();
            if (factor16k_ == 1) {
                std::memcpy(agcRefIn16k_.data(), refSrc, kNsFrameSamples * sizeof(int16_t));
            } else if (factor16k_ == 2) {
                for (int k = 0; k < kNsFrameSamples; ++k) {
                    const int center = 2 * k;
                    const float xm1 = (center > 0) ? static_cast<float>(refSrc[center - 1]) : static_cast<float>(refSrc[0]);
                    const float x0 = static_cast<float>(refSrc[center]);
                    const float xp1 = static_cast<float>(refSrc[center + 1]);
                    agcRefIn16k_[static_cast<size_t>(k)] = clampToInt16(0.25f * xm1 + 0.50f * x0 + 0.25f * xp1);
                }
            } else {
                for (int k = 0; k < kNsFrameSamples; ++k) {
                    const int center = 3 * k + 1;
                    const float xm2 = (center >= 2) ? static_cast<float>(refSrc[center - 2]) : static_cast<float>(refSrc[0]);
                    const float xm1 = static_cast<float>(refSrc[center - 1]);
                    const float x0 = static_cast<float>(refSrc[center]);
                    const float xp1 = static_cast<float>(refSrc[center + 1]);
                    const float xp2 = (center + 2 < frameLen10ms_) ? static_cast<float>(refSrc[center + 2]) : static_cast<float>(refSrc[frameLen10ms_ - 1]);
                    agcRefIn16k_[static_cast<size_t>(k)] = clampToInt16(0.15f * xm2 + 0.20f * xm1 + 0.30f * x0 + 0.20f * xp1 + 0.15f * xp2);
                }
            }

            const int16_t* inPtr = agcRefIn16k_.data();
            int16_t* outPtr = agcRefOut16k_.data();
            int32_t outMicLevel = 0;
            uint8_t saturationWarning = 0;
            const int rc = WebRtcAgc_Process(
                linkedAgc_,
                &inPtr,
                1,
                kNsFrameSamples,
                &outPtr,
                0,
                &outMicLevel,
                0,
                &saturationWarning
            );

            if (rc == 0 && channels_ == 1 && factor16k_ == 1) {
                ChannelState& st = *channelsState_[0];
                st.outResidual.insert(st.outResidual.end(), agcRefOut16k_.begin(), agcRefOut16k_.end());
                return;
            }

            float targetGain = agcLinearGainSmooth_;
            if (rc == 0) {
                double inSumSq = 0.0;
                double outSumSq = 0.0;
                for (int k = 0; k < kNsFrameSamples; ++k) {
                    const double iv = static_cast<double>(agcRefIn16k_[static_cast<size_t>(k)]);
                    const double ov = static_cast<double>(agcRefOut16k_[static_cast<size_t>(k)]);
                    inSumSq += iv * iv;
                    outSumSq += ov * ov;
                }
                if (inSumSq > 640.0) {
                    targetGain = clampRange(static_cast<float>(std::sqrt(outSumSq / inSumSq)), 0.05f, 8.0f);
                }
            }

            int32_t framePeak = 0;
            for (int c = 0; c < channels_; ++c) {
                const int16_t* src = channelsState_[static_cast<size_t>(c)]->agcInFrame.data();
                for (int i = 0; i < frameLen10ms_; ++i) {
                    const int32_t av = std::abs(static_cast<int32_t>(src[i]));
                    if (av > framePeak) framePeak = av;
                }
            }
            if (framePeak > 0) {
                targetGain = std::min(targetGain, 32000.0f / static_cast<float>(framePeak));
            }

            const float startGain = agcLinearGainSmooth_;
            const float endGain = targetGain;
            agcLinearGainSmooth_ = endGain;
            const float invLen = (frameLen10ms_ > 1) ? (1.0f / static_cast<float>(frameLen10ms_ - 1)) : 0.0f;

            for (int c = 0; c < channels_; ++c) {
                ChannelState& st = *channelsState_[static_cast<size_t>(c)];
                const size_t oldOutSize = st.outResidual.size();
                st.outResidual.resize(oldOutSize + static_cast<size_t>(frameLen10ms_));
                for (int i = 0; i < frameLen10ms_; ++i) {
                    const float gain = startGain + (endGain - startGain) * (static_cast<float>(i) * invLen);
                    st.outResidual[oldOutSize + static_cast<size_t>(i)] = clampToInt16(
                        static_cast<float>(st.agcInFrame[static_cast<size_t>(i)]) * gain
                    );
                }
            }
            return;
        }

        // 未开启 AGC 时直接输出 agcInFrame
        for (int c = 0; c < channels_; ++c) {
            ChannelState& st = *channelsState_[static_cast<size_t>(c)];
            st.outResidual.insert(
                st.outResidual.end(),
                st.agcInFrame.begin(),
                st.agcInFrame.end()
            );
        }
    }

    void updateSceneEstimator(
        float frameRmsDbfs,
        float frameVadProb,
        float frameDiffuse,
        bool hasStereoCues
    ) {
        ++totalFrames_;

        // 1. 噪声底追踪（所有非 OFF 模式均更新，服务于动态 AGC 与高噪门控）
        // 仅在非语音帧 (vadProb < 0.25) 更新：快降慢升，避免语音拖尾抬高噪声底
        if (frameVadProb < 0.25f) {
            const float clampedNoise = clampRange(frameRmsDbfs, -85.0f, -15.0f);
            if (!hasNoiseEstimate_) {
                noiseFloorDbfs_ = clampedNoise;
                hasNoiseEstimate_ = true;
            } else {
                const float alphaNoise = (clampedNoise < noiseFloorDbfs_) ? 0.08f : 0.008f;
                noiseFloorDbfs_ += alphaNoise * (clampedNoise - noiseFloorDbfs_);
            }
        }

        // 2. 活跃语音特征追踪（仅在 vadProb > 0.55 且非纯静音帧更新；静音期严格冻结！）
        const bool isActiveSpeech = (frameVadProb > 0.55f && frameRmsDbfs > -60.0f);
        if (isActiveSpeech) {
            ++activeSpeechFrames_;
            silenceRunFrames_ = 0;

            const float clampedSpeech = clampRange(frameRmsDbfs, -60.0f, 0.0f);
            if (activeSpeechFrames_ == 1) {
                speechLevelDbfs_ = clampedSpeech;
                speechSpreadDb_ = 3.0f;
            } else {
                const float spreadInstant = std::fabs(clampedSpeech - speechLevelDbfs_);
                speechSpreadDb_ += 0.015f * (spreadInstant - speechSpreadDb_);

                const float alphaSpeech = (activeSpeechFrames_ <= 30) ? 0.06f : 0.010f;
                speechLevelDbfs_ += alphaSpeech * (clampedSpeech - speechLevelDbfs_);
            }

            const float alphaRatio = (activeSpeechFrames_ <= 30) ? 0.06f : 0.010f;
            const float isQuietSpeech = (clampedSpeech < -28.0f) ? 1.0f : 0.0f;
            quietSpeechRatio_ += alphaRatio * (isQuietSpeech - quietSpeechRatio_);

            if (hasStereoCues) {
                const float alphaDiffuse = (activeSpeechFrames_ <= 30) ? 0.06f : 0.015f;
                stereoDiffuseScore_ += alphaDiffuse * (frameDiffuse - stereoDiffuseScore_);
            }

            if (scene_ == kSceneAuto) {
                const float snrDb = speechLevelDbfs_ - noiseFloorDbfs_;
                const float levelScore = 1.0f - linearRamp(speechLevelDbfs_, -34.0f, -18.0f);
                const float quietScore = linearRamp(quietSpeechRatio_, 0.15f, 0.65f);
                const float snrScore = 1.0f - linearRamp(snrDb, 10.0f, 28.0f);
                const float spreadScore = linearRamp(speechSpreadDb_, 2.5f, 7.5f);

                float targetWeight = 0.5f;
                if (hasStereoCues) {
                    targetWeight = 0.25f * levelScore +
                                   0.20f * quietScore +
                                   0.15f * snrScore +
                                   0.15f * spreadScore +
                                   0.25f * stereoDiffuseScore_;
                } else {
                    targetWeight = 0.34f * levelScore +
                                   0.28f * quietScore +
                                   0.20f * snrScore +
                                   0.18f * spreadScore;
                }
                targetWeight = clamp01(targetWeight);

                // 仅在活跃语音帧推进 meetingWeight_，静音期间零漂移
                const float alphaWeight = (activeSpeechFrames_ <= 60) ? 0.04f : 0.012f;
                meetingWeight_ = clamp01(meetingWeight_ + alphaWeight * (targetWeight - meetingWeight_));
            }
        } else {
            if (silenceRunFrames_ < 100000) {
                ++silenceRunFrames_;
            }
        }

        // 3. AUTO 模式滞回状态机
        if (scene_ != kSceneAuto) {
            return;
        }

        const int curCode = detectedSceneCode_.load(std::memory_order_relaxed);
        if (curCode == kDetectedAnalyzing) {
            const bool enoughSpeech = (activeSpeechFrames_ >= 120);
            const bool enoughTotalWithEvidence =
                (totalFrames_ >= 250 &&
                 activeSpeechFrames_ >= 40 &&
                 std::fabs(meetingWeight_ - 0.5f) >= 0.08f);

            if (enoughSpeech) {
                if (meetingWeight_ >= 0.55f) {
                    detectedSceneCode_.store(kDetectedMeeting, std::memory_order_release);
                    switchHoldFrames_ = 0;
                } else if (meetingWeight_ <= 0.45f) {
                    detectedSceneCode_.store(kDetectedNearField, std::memory_order_release);
                    switchHoldFrames_ = 0;
                } else if (activeSpeechFrames_ >= 180) {
                    const int decided = (meetingWeight_ >= 0.50f) ? kDetectedMeeting : kDetectedNearField;
                    detectedSceneCode_.store(decided, std::memory_order_release);
                    switchHoldFrames_ = 0;
                }
            } else if (enoughTotalWithEvidence) {
                const int decided = (meetingWeight_ >= 0.50f) ? kDetectedMeeting : kDetectedNearField;
                detectedSceneCode_.store(decided, std::memory_order_release);
                switchHoldFrames_ = 0;
            }
        } else if (curCode == kDetectedNearField) {
            if (meetingWeight_ > 0.60f) {
                if (silenceRunFrames_ < kExtendedSilenceFrames) {
                    ++switchHoldFrames_;
                    if (switchHoldFrames_ >= kSceneSwitchHoldFrames) {
                        detectedSceneCode_.store(kDetectedMeeting, std::memory_order_release);
                        switchHoldFrames_ = 0;
                    }
                }
            } else {
                switchHoldFrames_ = 0;
            }
        } else if (curCode == kDetectedMeeting) {
            if (meetingWeight_ < 0.40f) {
                if (silenceRunFrames_ < kExtendedSilenceFrames) {
                    ++switchHoldFrames_;
                    if (switchHoldFrames_ >= kSceneSwitchHoldFrames) {
                        detectedSceneCode_.store(kDetectedNearField, std::memory_order_release);
                        switchHoldFrames_ = 0;
                    }
                }
            } else {
                switchHoldFrames_ = 0;
            }
        }
    }

    void applySceneAdaptiveRnnoisePost(const float* const chDenoised[kMaxChannels], float frameVadProb) {
        const float w = meetingWeight_;
        const float vadTrigger = lerp(0.28f, 0.14f, w);
        float gateFloor = 1.0f;

        if (mode_ == kModeStrong) {
            const float baseFloor = lerp(0.18f, 0.52f, w);
            // 高噪环境 (> -40 dBFS) 适度压紧非语音底噪门限最多 -0.08（保留远场弱音安全下限）
            const float noisyTighten = 0.08f * clamp01((noiseFloorDbfs_ - (-40.0f)) / 10.0f);
            const float minFloor = lerp(0.14f, 0.44f, w);
            gateFloor = std::max(minFloor, baseFloor - noisyTighten);
        } else {
            // STANDARD: 轻柔的非语音停顿抑制（远场 0.78 .. 近场 0.65）
            gateFloor = lerp(0.65f, 0.78f, w);
        }

        // 250ms 释放保持 (Hangover)，防止字尾清辅音与轻声收尾被切掉
        float targetGain = 1.0f;
        if (frameVadProb >= vadTrigger) {
            vadHangoverFrames_ = kVadHangoverFrames;
            targetGain = 1.0f;
        } else if (vadHangoverFrames_ > 0) {
            --vadHangoverFrames_;
            targetGain = 1.0f;
        } else {
            const float ratio = (vadTrigger > 1e-4f) ? clamp01(frameVadProb / vadTrigger) : 0.0f;
            targetGain = gateFloor + (1.0f - gateFloor) * ratio;
        }

        const float startGain = vadGainSmooth_;
        const float endGain = (targetGain > startGain)
            ? (0.35f * startGain + 0.65f * targetGain)
            : (0.85f * startGain + 0.15f * targetGain);
        vadGainSmooth_ = endGain;

        const float invLen = (frameLen10ms_ > 1)
            ? (1.0f / static_cast<float>(frameLen10ms_ - 1))
            : 0.0f;

        if (mode_ == kModeStrong) {
            // 满配强力降噪：100% RNNoise 纯净输出 + 逐采样斜坡软门控
            for (int c = 0; c < channels_; ++c) {
                ChannelState& st = *channelsState_[static_cast<size_t>(c)];
                const float* denoised = chDenoised[c];
                for (int i = 0; i < frameLen10ms_; ++i) {
                    const float gain = startGain + (endGain - startGain) * (static_cast<float>(i) * invLen);
                    st.agcInFrame[static_cast<size_t>(i)] = clampToInt16(denoised[i] * gain);
                }
            }
        } else {
            // 标准降噪：场景自适应湿干比（远场 94/6 .. 近场 82/18）+ 轻柔停顿抑制
            const float wetMix = lerp(0.82f, 0.94f, w);
            const float dryMix = 1.0f - wetMix;
            for (int c = 0; c < channels_; ++c) {
                ChannelState& st = *channelsState_[static_cast<size_t>(c)];
                const float* denoised = chDenoised[c];
                for (int i = 0; i < frameLen10ms_; ++i) {
                    const float gain = startGain + (endGain - startGain) * (static_cast<float>(i) * invLen);
                    const float mixed = wetMix * denoised[i] + dryMix * st.hpfFrame[static_cast<size_t>(i)];
                    st.agcInFrame[static_cast<size_t>(i)] = clampToInt16(mixed * gain);
                }
            }
        }
    }

    float processWebRtcNs(ChannelState& st) {
        if (factor16k_ == 1) {
            for (int i = 0; i < kNsFrameSamples; ++i) {
                st.nsIn16k[static_cast<size_t>(i)] = clampToInt16(st.hpfFrame[static_cast<size_t>(i)]);
            }
            const int16_t* inPtr = st.nsIn16k.data();
            int16_t* outPtr = st.nsOut16k.data();
            WebRtcNs_Analyze(st.ns, inPtr);
            WebRtcNs_Process(st.ns, &inPtr, 1, &outPtr);
            std::memcpy(st.agcInFrame.data(), st.nsOut16k.data(), kNsFrameSamples * sizeof(int16_t));

            float speechProb = WebRtcNs_prior_speech_probability(st.ns);
            if (std::isnan(speechProb) || speechProb < 0.0f) {
                speechProb = 0.5f;
            }
            return clamp01(speechProb);
        }

        // 32kHz (2x) / 48kHz (3x) 平滑低通抽取 16kHz 低频带
        if (factor16k_ == 2) {
            for (int k = 0; k < kNsFrameSamples; ++k) {
                const float xm1 = (k == 0) ? st.prevRawForDecim : st.hpfFrame[static_cast<size_t>(2 * k - 1)];
                const float x0 = st.hpfFrame[static_cast<size_t>(2 * k)];
                const float xp1 = st.hpfFrame[static_cast<size_t>(2 * k + 1)];
                const float lowVal = 0.25f * xm1 + 0.50f * x0 + 0.25f * xp1;
                st.nsIn16k[static_cast<size_t>(k)] = clampToInt16(lowVal);
            }
        } else {
            for (int k = 0; k < kNsFrameSamples; ++k) {
                const int center = 3 * k + 1;
                const float xm2 = (center - 2 < 0)
                    ? st.prevRawForDecim
                    : st.hpfFrame[static_cast<size_t>(center - 2)];
                const float xm1 = st.hpfFrame[static_cast<size_t>(center - 1)];
                const float x0 = st.hpfFrame[static_cast<size_t>(center)];
                const float xp1 = st.hpfFrame[static_cast<size_t>(center + 1)];
                const float xp2 = (center + 2 < frameLen10ms_)
                    ? st.hpfFrame[static_cast<size_t>(center + 2)]
                    : st.hpfFrame[static_cast<size_t>(frameLen10ms_ - 1)];
                const float lowVal = 0.15f * xm2 + 0.20f * xm1 + 0.30f * x0 + 0.20f * xp1 + 0.15f * xp2;
                st.nsIn16k[static_cast<size_t>(k)] = clampToInt16(lowVal);
            }
        }
        st.prevRawForDecim = st.hpfFrame[static_cast<size_t>(frameLen10ms_ - 1)];

        upsample16kLinear(st.nsIn16k.data(), st.nsLowUpsampledIn.data(), factor16k_, st.prevLowIn);

        const int16_t* inPtr = st.nsIn16k.data();
        int16_t* outPtr = st.nsOut16k.data();
        WebRtcNs_Analyze(st.ns, inPtr);
        WebRtcNs_Process(st.ns, &inPtr, 1, &outPtr);

        upsample16kLinear(st.nsOut16k.data(), st.nsLowUpsampledOut.data(), factor16k_, st.prevLowOut);

        float speechProb = WebRtcNs_prior_speech_probability(st.ns);
        if (std::isnan(speechProb) || speechProb < 0.0f) {
            speechProb = 0.5f;
        }
        speechProb = clamp01(speechProb);
        const float targetHbGain = 0.25f + 0.75f * speechProb;
        st.hbGainSmooth = 0.7f * st.hbGainSmooth + 0.3f * targetHbGain;

        const size_t delayLen = st.hbResidualDelay.size();
        for (int i = 0; i < frameLen10ms_; ++i) {
            const size_t idx = static_cast<size_t>(i);
            const float residual = st.hpfFrame[idx] - st.nsLowUpsampledIn[idx];
            const float delayedResidual = st.hbResidualDelay[st.hbDelayPos];
            st.hbResidualDelay[st.hbDelayPos] = residual;
            st.hbDelayPos = (st.hbDelayPos + 1 < delayLen) ? (st.hbDelayPos + 1) : 0;
            const float recon = st.nsLowUpsampledOut[idx] + st.hbGainSmooth * delayedResidual;
            st.agcInFrame[idx] = clampToInt16(recon);
        }

        return speechProb;
    }

    const float* processRnnoiseCore(ChannelState& st, float& outVadProb) {
        // 输入重采样到 48kHz (480 samples)
        if (sampleRateHz_ == kRnnSampleRate) {
            std::memcpy(st.rnnIn48k.data(), st.hpfFrame.data(), kRnnFrameSamples * sizeof(float));
        } else {
            const float step = static_cast<float>(frameLen10ms_) / static_cast<float>(kRnnFrameSamples);
            const int maxIdx = frameLen10ms_ - 1;
            for (int j = 0; j < kRnnFrameSamples; ++j) {
                const float pos = static_cast<float>(j) * step;
                const int idx = static_cast<int>(pos);
                const float frac = pos - static_cast<float>(idx);
                const float s0 = st.hpfFrame[static_cast<size_t>(idx)];
                const float s1 = st.hpfFrame[static_cast<size_t>(std::min(idx + 1, maxIdx))];
                st.rnnIn48k[static_cast<size_t>(j)] = s0 + frac * (s1 - s0);
            }
        }

        const float rawVad = rnnoise_process_frame(st.rnn, st.rnnOut48k.data(), st.rnnIn48k.data());
        outVadProb = clamp01(rawVad);

        // 输出重采样回原采样率
        if (sampleRateHz_ == kRnnSampleRate) {
            return st.rnnOut48k.data();
        }
        if (sampleRateHz_ == 32000) {
            for (int i = 0; i < frameLen10ms_; ++i) {
                const float pos = static_cast<float>(i) * 1.5f;
                const int idx = static_cast<int>(pos);
                const int nextIdx = std::min(idx + 1, kRnnFrameSamples - 1);
                const float frac = pos - static_cast<float>(idx);
                const float y0 = st.rnnOut48k[static_cast<size_t>(idx)];
                const float y1 = st.rnnOut48k[static_cast<size_t>(nextIdx)];
                st.rnnResampledOut[static_cast<size_t>(i)] = y0 + frac * (y1 - y0);
            }
            return st.rnnResampledOut.data();
        }
        // 16kHz: 3x 抗混叠均值抽取
        for (int i = 0; i < frameLen10ms_; ++i) {
            const size_t base = static_cast<size_t>(3 * i);
            st.rnnResampledOut[static_cast<size_t>(i)] =
                (st.rnnOut48k[base] + st.rnnOut48k[base + 1] + st.rnnOut48k[base + 2]) * (1.0f / 3.0f);
        }
        return st.rnnResampledOut.data();
    }

    static float computeVisualAmplitude(const int16_t* pcm, int usableShorts) {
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

    int sampleRateHz_ = 48000;
    int channels_ = 2;
    NoiseMode mode_ = kModeStrong;
    RecordingScene scene_ = kSceneAuto;
    bool enableHpf_ = true;
    bool enableAgc_ = true;
    int frameLen10ms_ = 480;
    int factor16k_ = 3;
    double hpfCutoffHz_ = 95.0;

    // 场景感知与自适应状态
    std::atomic<int> detectedSceneCode_{kDetectedAnalyzing};
    float meetingWeight_ = 0.5f;
    bool hasNoiseEstimate_ = false;
    float noiseFloorDbfs_ = -55.0f;
    float speechLevelDbfs_ = -26.0f;
    float speechSpreadDb_ = 3.0f;
    float quietSpeechRatio_ = 0.5f;
    float stereoDiffuseScore_ = 0.5f;

    int totalFrames_ = 0;
    int activeSpeechFrames_ = 0;
    int silenceRunFrames_ = 0;
    int switchHoldFrames_ = 0;

    // 软门控与动态 AGC 状态
    float vadGainSmooth_ = 1.0f;
    int vadHangoverFrames_ = 0;
    int agcUpdateFrameCounter_ = 0;
    int16_t currentAgcGainDb_ = 10;
    void* linkedAgc_ = nullptr;
    float agcLinearGainSmooth_ = 1.0f;
    std::vector<int16_t> agcRefIn16k_;
    std::vector<int16_t> agcRefOut16k_;

    std::vector<std::unique_ptr<ChannelState>> channelsState_;
    std::vector<int16_t> interleavedScratch_;
};

} // namespace shike_audio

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
