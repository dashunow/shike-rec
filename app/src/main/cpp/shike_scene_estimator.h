#pragma once

#include <atomic>

#include "shike_dsp_common.h"

namespace shike_audio {

class AcousticSceneEstimator {
public:
    void reset(RecordingScene scene);

    void update(
        float frameRmsDbfs,
        float frameVadProb,
        float frameDiffuse,
        bool hasStereoCues
    );

    int getDetectedSceneCode() const {
        return detectedSceneCode_.load(std::memory_order_acquire);
    }

    float meetingWeight() const {
        return meetingWeight_;
    }

    float noiseFloorDbfs() const {
        return noiseFloorDbfs_;
    }

private:
    void updateNoiseFloor(float frameRmsDbfs);
    void updateSpeechFeatures(
        float frameRmsDbfs,
        float frameDiffuse,
        bool hasStereoCues,
        bool diffuseFinite
    );
    void updateAutoSceneStateMachine();

    RecordingScene scene_ = kSceneAuto;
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
};

} // namespace shike_audio
