#pragma once

#include <cstddef>
#include <cstdint>
#include <memory>
#include <vector>

extern "C" {
#include "agc.h"
}

#include "shike_audio_stages.h"
#include "shike_dsp_common.h"
#include "shike_scene_estimator.h"

namespace shike_audio {

class EngineContext {
public:
    ~EngineContext();

    bool init(
        int sampleRateHz,
        int channels,
        int modeOrdinal,
        int sceneOrdinal,
        bool enableHpf,
        bool enableAgc
    );

    bool isInitialized() const {
        return initialized_;
    }

    bool isOffMode() const {
        return mode_ == kModeOff;
    }

    int getDetectedSceneCode() const {
        return sceneEstimator_.getDetectedSceneCode();
    }

    float processInterleaved(int16_t* pcm, int totalShorts);

    std::vector<int16_t>& getInterleavedScratch(int minShorts) {
        if (minShorts > 0 && static_cast<int>(interleavedScratch_.size()) < minShorts) {
            interleavedScratch_.resize(static_cast<size_t>(minShorts));
        }
        return interleavedScratch_;
    }

private:
    void resetResources();
    bool validateInitParams(int sampleRateHz, int channels, int modeOrdinal, int sceneOrdinal) const;
    bool initAgc();
    bool initChannel(ChannelState& st, int channelIndex, int nsPolicy);
    double resolveHpfCutoffHz() const {
        if (scene_ == kSceneNearField) return 85.0;
        if (scene_ == kSceneMeeting) return 100.0;
        return (mode_ == kModeStrong) ? 95.0 : 90.0;
    }
    int16_t computeTargetAgcGainDb() const;
    static bool applyAgcConfig(void* agcHandle, int16_t compressionGainDb);

    void deinterleaveInput(const int16_t* pcm, int usableFrames);
    void writeInterleavedOutput(int16_t* pcm, int usableFrames, size_t consumed);
    void process10msMultiChannelFrame(size_t consumedOffset);
    void processLinkedAgcFrame();
    void updateAgcConfigIfDue();

    bool initialized_ = false;
    int sampleRateHz_ = 48000;
    int channels_ = 2;
    NoiseMode mode_ = kModeStrong;
    RecordingScene scene_ = kSceneAuto;
    bool enableHpf_ = true;
    bool enableAgc_ = true;
    int frameLen10ms_ = 480;
    int factor16k_ = 3;
    double hpfCutoffHz_ = 95.0;

    AcousticSceneEstimator sceneEstimator_;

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
