#pragma once

#include <cstddef>
#include <cstdint>
#include <memory>
#include <vector>

extern "C" {
#include "rnnoise.h"
#include "noise_suppression.h"
}

#include "shike_dsp_common.h"
#include "shike_scene_estimator.h"

namespace shike_audio {

struct ChannelState {
    ChannelState() = default;
    ChannelState(const ChannelState&) = delete;
    ChannelState& operator=(const ChannelState&) = delete;
    ~ChannelState();

    BiquadHpf hpf;
    NsHandle* ns = nullptr;
    DenoiseState* rnn = nullptr;

    // 任意长度帧对齐缓冲区（读游标 + 按阈值紧凑化，稳态零 memmove）
    std::vector<int16_t> inResidual;
    size_t inReadPos = 0;
    std::vector<int16_t> outResidual;
    size_t outReadPos = 0;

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
};

struct FrameFeatures {
    float frameRmsDbfs = -120.0f;
    float frameDiffuse = 0.5f;
    bool hasStereoCues = false;
};

FrameFeatures extractFrameFeaturesStage(
    std::vector<std::unique_ptr<ChannelState>>& channelsState,
    int channels,
    int frameLen10ms,
    bool enableHpf,
    size_t consumedOffset
);

float processWebRtcNsStage(ChannelState& st, int frameLen10ms, int factor16k);

const float* processRnnoiseStage(
    ChannelState& st,
    int sampleRateHz,
    int frameLen10ms,
    float& outVadProb
);

void applySceneAdaptiveRnnoisePostStage(
    std::vector<std::unique_ptr<ChannelState>>& channelsState,
    int channels,
    int frameLen10ms,
    NoiseMode mode,
    const AcousticSceneEstimator& sceneEstimator,
    const float* const chDenoised[kMaxChannels],
    float frameVadProb,
    float& vadGainSmooth,
    int& vadHangoverFrames
);

float computeAgcLinearGain(
    const std::vector<int16_t>& agcRefIn16k,
    const std::vector<int16_t>& agcRefOut16k,
    int agcRc,
    float currentGain,
    const std::vector<std::unique_ptr<ChannelState>>& channelsState,
    int channels,
    int frameLen10ms
);

void applyAgcGainToChannels(
    std::vector<std::unique_ptr<ChannelState>>& channelsState,
    int channels,
    int frameLen10ms,
    float startGain,
    float endGain
);

} // namespace shike_audio
