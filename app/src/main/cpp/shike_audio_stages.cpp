#include "shike_audio_stages.h"

#include <algorithm>
#include <cmath>
#include <cstdlib>
#include <cstring>

namespace shike_audio {

namespace {

double processChannelHpfAndSumSq(
    ChannelState& st, const int16_t* inFrame, int frameLen10ms, bool enableHpf
) {
    double sumSq = 0.0;
    for (int i = 0; i < frameLen10ms; ++i) {
        const float raw = static_cast<float>(inFrame[i]);
        const float y = enableHpf ? st.hpf.processSample(raw) : raw;
        st.hpfFrame[static_cast<size_t>(i)] = y;
        const double norm = static_cast<double>(y) / kPcm16Scale;
        sumSq += norm * norm;
    }
    return sumSq;
}

float computeRnnoiseGateTarget(
    NoiseMode mode, const AcousticSceneEstimator& sceneEstimator,
    float frameVadProb, int& vadHangoverFrames
) {
    const float w = sceneEstimator.meetingWeight();
    const float vadTrigger = lerp(0.28f, 0.14f, w);
    float gateFloor = lerp(0.65f, 0.78f, w);
    if (mode == kModeStrong) {
        const float baseFloor = lerp(0.18f, 0.52f, w);
        const float noisyTighten = 0.08f * clamp01((sceneEstimator.noiseFloorDbfs() - (-40.0f)) / 10.0f);
        const float minFloor = lerp(0.14f, 0.44f, w);
        gateFloor = std::max(minFloor, baseFloor - noisyTighten);
    }
    if (frameVadProb >= vadTrigger) {
        vadHangoverFrames = kVadHangoverFrames;
        return 1.0f;
    }
    if (vadHangoverFrames > 0) {
        --vadHangoverFrames;
        return 1.0f;
    }
    const float ratio = (vadTrigger > 1e-4f) ? clamp01(frameVadProb / vadTrigger) : 0.0f;
    return gateFloor + (1.0f - gateFloor) * ratio;
}

float readWebRtcNsSpeechProb(NsHandle* ns) {
    float speechProb = WebRtcNs_prior_speech_probability(ns);
    if (!std::isfinite(speechProb) || speechProb < 0.0f) {
        speechProb = 0.5f;
    }
    return clamp01(speechProb);
}

} // namespace

ChannelState::~ChannelState() {
    if (ns != nullptr) { WebRtcNs_Free(ns); ns = nullptr; }
    if (rnn != nullptr) { rnnoise_destroy(rnn); rnn = nullptr; }
}

FrameFeatures extractFrameFeaturesStage(
    std::vector<std::unique_ptr<ChannelState>>& channelsState,
    int channels, int frameLen10ms, bool enableHpf, size_t consumedOffset
) {
    double chSumSq[kMaxChannels] = {0.0, 0.0};
    float chDbfs[kMaxChannels] = {-120.0f, -120.0f};
    const double invFrameLen = 1.0 / static_cast<double>(frameLen10ms);

    for (int c = 0; c < channels; ++c) {
        ChannelState& st = *channelsState[static_cast<size_t>(c)];
        const int16_t* inFrame = st.inResidual.data() + st.inReadPos + consumedOffset;
        chSumSq[c] = processChannelHpfAndSumSq(st, inFrame, frameLen10ms, enableHpf);
        const double rms = std::sqrt(chSumSq[c] * invFrameLen);
        chDbfs[c] = static_cast<float>(20.0 * std::log10(std::max(rms, 1e-6)));
    }

    const double totalMeanSq = (channels == 2)
        ? 0.5 * (chSumSq[0] + chSumSq[1]) * invFrameLen
        : chSumSq[0] * invFrameLen;

    FrameFeatures features;
    features.frameRmsDbfs = static_cast<float>(
        20.0 * std::log10(std::max(std::sqrt(totalMeanSq), 1e-6))
    );
    features.hasStereoCues = (channels == 2);
    if (!features.hasStereoCues) {
        return features;
    }

    const float ildDb = std::fabs(chDbfs[0] - chDbfs[1]);
    const float* ch0 = channelsState[0]->hpfFrame.data();
    const float* ch1 = channelsState[1]->hpfFrame.data();
    double cross = 0.0;
    for (int i = 0; i < frameLen10ms; ++i) {
        cross += (static_cast<double>(ch0[i]) / kPcm16Scale) *
                 (static_cast<double>(ch1[i]) / kPcm16Scale);
    }
    const double denom = std::sqrt(chSumSq[0] * chSumSq[1]);
    const float absCorr = (denom > 1e-12)
        ? static_cast<float>(std::min(1.0, std::fabs(cross) / denom))
        : 0.0f;

    const float ildMeeting = 1.0f - linearRamp(ildDb, 1.5f, 5.0f);
    const float corrMeeting = 1.0f - linearRamp(absCorr, 0.45f, 0.85f);
    features.frameDiffuse = ildMeeting * corrMeeting;
    return features;
}

float processWebRtcNsStage(ChannelState& st, int frameLen10ms, int factor16k) {
    if (factor16k == 1) {
        decimateTo16k(st.hpfFrame.data(), frameLen10ms, 1, 0.0f, st.nsIn16k.data());
        const int16_t* inPtr = st.nsIn16k.data();
        int16_t* outPtr = st.nsOut16k.data();
        WebRtcNs_Analyze(st.ns, inPtr);
        WebRtcNs_Process(st.ns, &inPtr, 1, &outPtr);
        std::memcpy(st.agcInFrame.data(), st.nsOut16k.data(), kNsFrameSamples * sizeof(int16_t));
        return readWebRtcNsSpeechProb(st.ns);
    }

    decimateTo16k(
        st.hpfFrame.data(), frameLen10ms, factor16k, st.prevRawForDecim, st.nsIn16k.data());
    st.prevRawForDecim = st.hpfFrame[static_cast<size_t>(frameLen10ms - 1)];

    upsample16kLinear(st.nsIn16k.data(), st.nsLowUpsampledIn.data(), factor16k, st.prevLowIn);
    const int16_t* inPtr = st.nsIn16k.data();
    int16_t* outPtr = st.nsOut16k.data();
    WebRtcNs_Analyze(st.ns, inPtr);
    WebRtcNs_Process(st.ns, &inPtr, 1, &outPtr);
    upsample16kLinear(st.nsOut16k.data(), st.nsLowUpsampledOut.data(), factor16k, st.prevLowOut);

    const float speechProb = readWebRtcNsSpeechProb(st.ns);
    st.hbGainSmooth = 0.7f * st.hbGainSmooth + 0.3f * (0.25f + 0.75f * speechProb);

    const size_t delayLen = st.hbResidualDelay.size();
    for (int i = 0; i < frameLen10ms; ++i) {
        const size_t idx = static_cast<size_t>(i);
        const float residual = st.hpfFrame[idx] - st.nsLowUpsampledIn[idx];
        const float delayedResidual = st.hbResidualDelay[st.hbDelayPos];
        st.hbResidualDelay[st.hbDelayPos] = residual;
        st.hbDelayPos = (st.hbDelayPos + 1 < delayLen) ? (st.hbDelayPos + 1) : 0;
        st.agcInFrame[idx] = clampToInt16(
            st.nsLowUpsampledOut[idx] + st.hbGainSmooth * delayedResidual);
    }
    return speechProb;
}

const float* processRnnoiseStage(
    ChannelState& st, int sampleRateHz, int frameLen10ms, float& outVadProb
) {
    if (sampleRateHz == kRnnSampleRate) {
        std::memcpy(st.rnnIn48k.data(), st.hpfFrame.data(), kRnnFrameSamples * sizeof(float));
    } else {
        const float step = static_cast<float>(frameLen10ms) / static_cast<float>(kRnnFrameSamples);
        const int maxIdx = frameLen10ms - 1;
        for (int j = 0; j < kRnnFrameSamples; ++j) {
            const float pos = static_cast<float>(j) * step;
            const int idx = static_cast<int>(pos);
            const float frac = pos - static_cast<float>(idx);
            const float s0 = st.hpfFrame[static_cast<size_t>(idx)];
            const float s1 = st.hpfFrame[static_cast<size_t>(std::min(idx + 1, maxIdx))];
            st.rnnIn48k[static_cast<size_t>(j)] = s0 + frac * (s1 - s0);
        }
    }

    outVadProb = clamp01(rnnoise_process_frame(st.rnn, st.rnnOut48k.data(), st.rnnIn48k.data()));
    if (sampleRateHz == kRnnSampleRate) {
        return st.rnnOut48k.data();
    }
    if (sampleRateHz == 32000) {
        for (int i = 0; i < frameLen10ms; ++i) {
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
    for (int i = 0; i < frameLen10ms; ++i) {
        const size_t base = static_cast<size_t>(3 * i);
        st.rnnResampledOut[static_cast<size_t>(i)] =
            (st.rnnOut48k[base] + st.rnnOut48k[base + 1] + st.rnnOut48k[base + 2]) * (1.0f / 3.0f);
    }
    return st.rnnResampledOut.data();
}

void applySceneAdaptiveRnnoisePostStage(
    std::vector<std::unique_ptr<ChannelState>>& channelsState, int channels, int frameLen10ms,
    NoiseMode mode, const AcousticSceneEstimator& sceneEstimator,
    const float* const chDenoised[kMaxChannels], float frameVadProb,
    float& vadGainSmooth, int& vadHangoverFrames
) {
    const float targetGain = computeRnnoiseGateTarget(
        mode, sceneEstimator, frameVadProb, vadHangoverFrames);
    const float startGain = vadGainSmooth;
    const float endGain = (targetGain > startGain)
        ? (0.35f * startGain + 0.65f * targetGain)
        : (0.85f * startGain + 0.15f * targetGain);
    vadGainSmooth = endGain;

    const float invLen = (frameLen10ms > 1) ? (1.0f / static_cast<float>(frameLen10ms - 1)) : 0.0f;
    const float wetMix = (mode == kModeStrong) ? 1.0f : lerp(0.82f, 0.94f, sceneEstimator.meetingWeight());
    const float dryMix = 1.0f - wetMix;

    for (int c = 0; c < channels; ++c) {
        ChannelState& st = *channelsState[static_cast<size_t>(c)];
        const float* denoised = chDenoised[c];
        for (int i = 0; i < frameLen10ms; ++i) {
            const float gain = startGain + (endGain - startGain) * (static_cast<float>(i) * invLen);
            const float sample = (mode == kModeStrong)
                ? denoised[i]
                : (wetMix * denoised[i] + dryMix * st.hpfFrame[static_cast<size_t>(i)]);
            st.agcInFrame[static_cast<size_t>(i)] = clampToInt16(sample * gain);
        }
    }
}

float computeAgcLinearGain(
    const std::vector<int16_t>& agcRefIn16k, const std::vector<int16_t>& agcRefOut16k,
    int agcRc, float currentGain, const std::vector<std::unique_ptr<ChannelState>>& channelsState,
    int channels, int frameLen10ms
) {
    float targetGain = currentGain;
    if (agcRc == 0) {
        double inSumSq = 0.0;
        double outSumSq = 0.0;
        for (int k = 0; k < kNsFrameSamples; ++k) {
            const double iv = static_cast<double>(agcRefIn16k[static_cast<size_t>(k)]);
            const double ov = static_cast<double>(agcRefOut16k[static_cast<size_t>(k)]);
            inSumSq += iv * iv;
            outSumSq += ov * ov;
        }
        if (inSumSq > 640.0) {
            targetGain = clampRange(static_cast<float>(std::sqrt(outSumSq / inSumSq)), 0.05f, 8.0f);
        }
    }

    int32_t framePeak = 0;
    for (int c = 0; c < channels; ++c) {
        const int16_t* src = channelsState[static_cast<size_t>(c)]->agcInFrame.data();
        for (int i = 0; i < frameLen10ms; ++i) {
            framePeak = std::max(framePeak, static_cast<int32_t>(std::abs(static_cast<int32_t>(src[i]))));
        }
    }
    if (framePeak > 0) {
        targetGain = std::min(targetGain, 32000.0f / static_cast<float>(framePeak));
    }
    return targetGain;
}

void applyAgcGainToChannels(
    std::vector<std::unique_ptr<ChannelState>>& channelsState, int channels,
    int frameLen10ms, float startGain, float endGain
) {
    const float invLen = (frameLen10ms > 1) ? (1.0f / static_cast<float>(frameLen10ms - 1)) : 0.0f;
    for (int c = 0; c < channels; ++c) {
        ChannelState& st = *channelsState[static_cast<size_t>(c)];
        const size_t oldOutSize = st.outResidual.size();
        st.outResidual.resize(oldOutSize + static_cast<size_t>(frameLen10ms));
        for (int i = 0; i < frameLen10ms; ++i) {
            const float gain = startGain + (endGain - startGain) * (static_cast<float>(i) * invLen);
            st.outResidual[oldOutSize + static_cast<size_t>(i)] = clampToInt16(
                static_cast<float>(st.agcInFrame[static_cast<size_t>(i)]) * gain
            );
        }
    }
}

} // namespace shike_audio
