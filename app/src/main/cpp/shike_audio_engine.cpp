#include "shike_audio_engine.h"

#include <android/log.h>
#include <algorithm>
#include <cmath>
#include <cstring>

#define LOG_TAG "ShiKeAudioJNI"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace shike_audio {

namespace {

constexpr size_t kResidualCompactThreshold = 4096;

void compactResidual(std::vector<int16_t>& buf, size_t& readPos, size_t advance) {
    if (advance == 0) {
        return;
    }
    readPos += advance;
    if (readPos >= buf.size()) {
        buf.clear();
        readPos = 0;
    } else if (readPos >= kResidualCompactThreshold) {
        buf.erase(buf.begin(), buf.begin() + static_cast<std::ptrdiff_t>(readPos));
        readPos = 0;
    }
}

} // namespace

EngineContext::~EngineContext() {
    resetResources();
}

void EngineContext::resetResources() {
    if (linkedAgc_ != nullptr) {
        WebRtcAgc_Free(linkedAgc_);
        linkedAgc_ = nullptr;
    }
    channelsState_.clear();
}

bool EngineContext::validateInitParams(
    int sampleRateHz, int channels, int modeOrdinal, int sceneOrdinal
) const {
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
    return true;
}

bool EngineContext::init(
    int sampleRateHz, int channels, int modeOrdinal,
    int sceneOrdinal, bool enableHpf, bool enableAgc
) {
    initialized_ = false;
    resetResources();
    if (!validateInitParams(sampleRateHz, channels, modeOrdinal, sceneOrdinal)) return false;

    sampleRateHz_ = sampleRateHz;
    channels_ = channels;
    mode_ = static_cast<NoiseMode>(modeOrdinal);
    scene_ = static_cast<RecordingScene>(sceneOrdinal);
    enableHpf_ = enableHpf;
    enableAgc_ = enableAgc;
    frameLen10ms_ = sampleRateHz / 100;
    factor16k_ = sampleRateHz / kNsSampleRate;
    sceneEstimator_.reset(scene_);
    vadGainSmooth_ = 1.0f;
    vadHangoverFrames_ = 0;
    agcUpdateFrameCounter_ = 0;
    agcLinearGainSmooth_ = 1.0f;
    interleavedScratch_.reserve(static_cast<size_t>(frameLen10ms_) * static_cast<size_t>(channels_) * 16);

    if (mode_ == kModeOff) {
        hpfCutoffHz_ = 0.0;
        currentAgcGainDb_ = 0;
        initialized_ = true;
        return true;
    }
    hpfCutoffHz_ = enableHpf_ ? resolveHpfCutoffHz() : 0.0;
    currentAgcGainDb_ = enableAgc_ ? computeTargetAgcGainDb() : 0;
    if (enableAgc_ && !initAgc()) { resetResources(); return false; }

    const int nsPolicy = (scene_ == kSceneNearField) ? 0 : 1;
    channelsState_.reserve(static_cast<size_t>(channels_));
    for (int c = 0; c < channels_; ++c) {
        auto st = std::make_unique<ChannelState>();
        if (!initChannel(*st, c, nsPolicy)) { resetResources(); return false; }
        channelsState_.push_back(std::move(st));
    }
    initialized_ = true;
    return true;
}

bool EngineContext::initAgc() {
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
    return true;
}

bool EngineContext::initChannel(ChannelState& st, int channelIndex, int nsPolicy) {
    if (enableHpf_) {
        st.hpf.configure(sampleRateHz_, hpfCutoffHz_);
    }
    st.hpfFrame.assign(static_cast<size_t>(frameLen10ms_), 0.0f);
    st.agcInFrame.assign(static_cast<size_t>(frameLen10ms_), 0);
    st.inResidual.reserve(static_cast<size_t>(frameLen10ms_) * 16);
    st.inReadPos = 0;
    st.outResidual.reserve(static_cast<size_t>(frameLen10ms_) * 16);
    st.outResidual.assign(static_cast<size_t>(frameLen10ms_), 0);
    st.outReadPos = 0;

    if (mode_ == kModeLight) {
        st.ns = WebRtcNs_Create();
        if (st.ns == nullptr ||
            WebRtcNs_Init(st.ns, kNsSampleRate) != 0 ||
            WebRtcNs_set_policy(st.ns, nsPolicy) != 0) {
            LOGE("WebRtcNs init failed for channel %d", channelIndex);
            return false;
        }
        st.nsIn16k.assign(static_cast<size_t>(kNsFrameSamples), 0);
        st.nsOut16k.assign(static_cast<size_t>(kNsFrameSamples), 0);
        if (factor16k_ > 1) {
            st.nsLowUpsampledIn.assign(static_cast<size_t>(frameLen10ms_), 0.0f);
            st.nsLowUpsampledOut.assign(static_cast<size_t>(frameLen10ms_), 0.0f);
            st.hbResidualDelay.assign(static_cast<size_t>(kNsDelaySamples16k * factor16k_), 0.0f);
            st.hbDelayPos = 0;
        }
        return true;
    }

    st.rnn = rnnoise_create(nullptr);
    if (st.rnn == nullptr) {
        LOGE("rnnoise_create failed for channel %d", channelIndex);
        return false;
    }
    st.rnnIn48k.assign(static_cast<size_t>(kRnnFrameSamples), 0.0f);
    st.rnnOut48k.assign(static_cast<size_t>(kRnnFrameSamples), 0.0f);
    st.rnnResampledOut.assign(static_cast<size_t>(frameLen10ms_), 0.0f);
    return true;
}

float EngineContext::processInterleaved(int16_t* pcm, int totalShorts) {
    if (!initialized_ || pcm == nullptr || totalShorts <= 0) return 0.0f;
    const int usableFrames = totalShorts / channels_;
    if (usableFrames <= 0) return 0.0f;
    const int usableShorts = usableFrames * channels_;
    if (mode_ == kModeOff) return computeVisualAmplitude(pcm, usableShorts);

    deinterleaveInput(pcm, usableFrames);
    size_t consumed = 0;
    const size_t totalIn = channelsState_[0]->inResidual.size() - channelsState_[0]->inReadPos;
    const size_t frameStep = static_cast<size_t>(frameLen10ms_);
    while (totalIn - consumed >= frameStep) {
        process10msMultiChannelFrame(consumed);
        consumed += frameStep;
    }
    writeInterleavedOutput(pcm, usableFrames, consumed);
    return computeVisualAmplitude(pcm, usableShorts);
}

void EngineContext::deinterleaveInput(const int16_t* pcm, int usableFrames) {
    for (int c = 0; c < channels_; ++c) {
        ChannelState& st = *channelsState_[static_cast<size_t>(c)];
        const size_t oldSize = st.inResidual.size();
        st.inResidual.resize(oldSize + static_cast<size_t>(usableFrames));
        for (int f = 0; f < usableFrames; ++f) {
            st.inResidual[oldSize + static_cast<size_t>(f)] = pcm[f * channels_ + c];
        }
    }
}

void EngineContext::writeInterleavedOutput(int16_t* pcm, int usableFrames, size_t consumed) {
    for (int c = 0; c < channels_; ++c) {
        ChannelState& st = *channelsState_[static_cast<size_t>(c)];
        compactResidual(st.inResidual, st.inReadPos, consumed);

        const size_t available = st.outResidual.size() - st.outReadPos;
        const int toCopy = std::min(usableFrames, static_cast<int>(available));
        for (int f = 0; f < toCopy; ++f) {
            pcm[f * channels_ + c] = st.outResidual[st.outReadPos + static_cast<size_t>(f)];
        }
        for (int f = toCopy; f < usableFrames; ++f) {
            pcm[f * channels_ + c] = 0;
        }
        compactResidual(st.outResidual, st.outReadPos, static_cast<size_t>(toCopy));
    }
}

int16_t EngineContext::computeTargetAgcGainDb() const {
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

    const float noiseThrottleT = clamp01((sceneEstimator_.noiseFloorDbfs() - (-45.0f)) / 15.0f);
    const float meetingGain = lerp(meetingQuietGain, meetingNoisyGain, noiseThrottleT);
    const float blended = lerp(std::min(7.0f, nearFieldGain), meetingGain, sceneEstimator_.meetingWeight());
    return static_cast<int16_t>(std::lrintf(blended));
}

bool EngineContext::applyAgcConfig(void* agcHandle, int16_t compressionGainDb) {
    WebRtcAgcConfig agcCfg;
    agcCfg.targetLevelDbfs = 3;
    agcCfg.compressionGaindB = compressionGainDb;
    agcCfg.limiterEnable = kAgcTrue;
    return WebRtcAgc_set_config(agcHandle, agcCfg) == 0;
}

void EngineContext::process10msMultiChannelFrame(size_t consumedOffset) {
    const FrameFeatures features = extractFrameFeaturesStage(
        channelsState_, channels_, frameLen10ms_, enableHpf_, consumedOffset);

    float chVad[kMaxChannels] = {0.0f, 0.0f};
    const float* chDenoised[kMaxChannels] = {nullptr, nullptr};
    for (int c = 0; c < channels_; ++c) {
        ChannelState& st = *channelsState_[static_cast<size_t>(c)];
        if (mode_ == kModeLight) {
            chVad[c] = processWebRtcNsStage(st, frameLen10ms_, factor16k_);
        } else {
            chDenoised[c] = processRnnoiseStage(st, sampleRateHz_, frameLen10ms_, chVad[c]);
        }
    }

    const float frameVadProb = (channels_ == 2) ? std::max(chVad[0], chVad[1]) : chVad[0];
    sceneEstimator_.update(
        features.frameRmsDbfs, frameVadProb, features.frameDiffuse, features.hasStereoCues);

    if (mode_ == kModeStandard || mode_ == kModeStrong) {
        applySceneAdaptiveRnnoisePostStage(
            channelsState_, channels_, frameLen10ms_, mode_, sceneEstimator_,
            chDenoised, frameVadProb, vadGainSmooth_, vadHangoverFrames_);
    }

    if (enableAgc_ && linkedAgc_ != nullptr) {
        processLinkedAgcFrame();
        return;
    }

    for (int c = 0; c < channels_; ++c) {
        ChannelState& st = *channelsState_[static_cast<size_t>(c)];
        st.outResidual.insert(st.outResidual.end(), st.agcInFrame.begin(), st.agcInFrame.end());
    }
}

void EngineContext::updateAgcConfigIfDue() {
    ++agcUpdateFrameCounter_;
    if (agcUpdateFrameCounter_ < kAgcUpdateIntervalFrames) {
        return;
    }
    agcUpdateFrameCounter_ = 0;
    const int16_t targetDb = computeTargetAgcGainDb();
    if (targetDb == currentAgcGainDb_) {
        return;
    }
    currentAgcGainDb_ += (targetDb > currentAgcGainDb_) ? 1 : -1;
    applyAgcConfig(linkedAgc_, currentAgcGainDb_);
}

void EngineContext::processLinkedAgcFrame() {
    updateAgcConfigIfDue();

    int refChannel = 0;
    if (channels_ == 2) {
        double e0 = 0.0, e1 = 0.0;
        const int16_t* p0 = channelsState_[0]->agcInFrame.data();
        const int16_t* p1 = channelsState_[1]->agcInFrame.data();
        for (int i = 0; i < frameLen10ms_; ++i) {
            e0 += static_cast<double>(p0[i]) * static_cast<double>(p0[i]);
            e1 += static_cast<double>(p1[i]) * static_cast<double>(p1[i]);
        }
        refChannel = (e1 > e0) ? 1 : 0;
    }

    const int16_t* refSrc = channelsState_[static_cast<size_t>(refChannel)]->agcInFrame.data();
    decimateTo16k(
        refSrc, frameLen10ms_, factor16k_, static_cast<float>(refSrc[0]), agcRefIn16k_.data());

    const int16_t* inPtr = agcRefIn16k_.data();
    int16_t* outPtr = agcRefOut16k_.data();
    int32_t outMicLevel = 0;
    uint8_t saturationWarning = 0;
    const int rc = WebRtcAgc_Process(
        linkedAgc_, &inPtr, 1, kNsFrameSamples, &outPtr, 0, &outMicLevel, 0, &saturationWarning);

    if (rc == 0 && channels_ == 1 && factor16k_ == 1) {
        ChannelState& st = *channelsState_[0];
        st.outResidual.insert(st.outResidual.end(), agcRefOut16k_.begin(), agcRefOut16k_.end());
        return;
    }

    const float startGain = agcLinearGainSmooth_;
    const float endGain = computeAgcLinearGain(
        agcRefIn16k_, agcRefOut16k_, rc, agcLinearGainSmooth_,
        channelsState_, channels_, frameLen10ms_);
    agcLinearGainSmooth_ = endGain;
    applyAgcGainToChannels(channelsState_, channels_, frameLen10ms_, startGain, endGain);
}

} // namespace shike_audio
