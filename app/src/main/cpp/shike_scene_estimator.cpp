#include "shike_scene_estimator.h"

namespace shike_audio {

void AcousticSceneEstimator::reset(RecordingScene scene) {
    scene_ = scene;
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
}

void AcousticSceneEstimator::update(
    float frameRmsDbfs,
    float frameVadProb,
    float frameDiffuse,
    bool hasStereoCues
) {
    ++totalFrames_;

    const bool rmsFinite = std::isfinite(frameRmsDbfs);
    const bool vadFinite = std::isfinite(frameVadProb);
    const bool diffuseFinite = std::isfinite(frameDiffuse);

    const float safeRmsDbfs = rmsFinite ? clampRange(frameRmsDbfs, -120.0f, 0.0f) : -120.0f;
    const float safeVadProb = vadFinite ? clamp01(frameVadProb) : 0.0f;
    const float safeDiffuse = diffuseFinite ? clamp01(frameDiffuse) : stereoDiffuseScore_;

    // 1. 噪声底追踪（仅在有效非语音帧更新：快降慢升，避免语音拖尾抬高噪声底）
    if (rmsFinite && vadFinite && safeVadProb < 0.25f) {
        updateNoiseFloor(safeRmsDbfs);
    }

    // 2. 活跃语音特征追踪（仅在 vadProb > 0.55 且非纯静音帧更新；静音期严格冻结）
    const bool isActiveSpeech = (rmsFinite && vadFinite && safeVadProb > 0.55f && safeRmsDbfs > -60.0f);
    if (isActiveSpeech) {
        updateSpeechFeatures(safeRmsDbfs, safeDiffuse, hasStereoCues, diffuseFinite);
    } else if (silenceRunFrames_ < 100000) {
        ++silenceRunFrames_;
    }

    // 3. AUTO 模式滞回状态机
    if (scene_ == kSceneAuto) {
        updateAutoSceneStateMachine();
    }
}

void AcousticSceneEstimator::updateNoiseFloor(float frameRmsDbfs) {
    const float clampedNoise = clampRange(frameRmsDbfs, -85.0f, -15.0f);
    if (!hasNoiseEstimate_) {
        noiseFloorDbfs_ = clampedNoise;
        hasNoiseEstimate_ = true;
        return;
    }
    const float alphaNoise = (clampedNoise < noiseFloorDbfs_) ? 0.08f : 0.008f;
    noiseFloorDbfs_ += alphaNoise * (clampedNoise - noiseFloorDbfs_);
}

void AcousticSceneEstimator::updateSpeechFeatures(
    float frameRmsDbfs,
    float frameDiffuse,
    bool hasStereoCues,
    bool diffuseFinite
) {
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

    if (hasStereoCues && diffuseFinite) {
        const float alphaDiffuse = (activeSpeechFrames_ <= 30) ? 0.06f : 0.015f;
        stereoDiffuseScore_ = clamp01(
            stereoDiffuseScore_ + alphaDiffuse * (clamp01(frameDiffuse) - stereoDiffuseScore_)
        );
    }

    if (scene_ != kSceneAuto) {
        return;
    }

    const float snrDb = speechLevelDbfs_ - noiseFloorDbfs_;
    const float levelScore = 1.0f - linearRamp(speechLevelDbfs_, -34.0f, -18.0f);
    const float quietScore = linearRamp(quietSpeechRatio_, 0.15f, 0.65f);
    const float snrScore = 1.0f - linearRamp(snrDb, 10.0f, 28.0f);
    const float spreadScore = linearRamp(speechSpreadDb_, 2.5f, 7.5f);

    float targetWeight = 0.34f * levelScore +
                         0.28f * quietScore +
                         0.20f * snrScore +
                         0.18f * spreadScore;
    if (hasStereoCues) {
        targetWeight = 0.25f * levelScore +
                       0.20f * quietScore +
                       0.15f * snrScore +
                       0.15f * spreadScore +
                       0.25f * stereoDiffuseScore_;
    }
    targetWeight = clamp01(targetWeight);

    const float alphaWeight = (activeSpeechFrames_ <= 60) ? 0.04f : 0.012f;
    meetingWeight_ = clamp01(meetingWeight_ + alphaWeight * (targetWeight - meetingWeight_));
}

void AcousticSceneEstimator::updateAutoSceneStateMachine() {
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
        return;
    }

    const bool shouldSwitchToMeeting = (curCode == kDetectedNearField && meetingWeight_ > 0.60f);
    const bool shouldSwitchToNearField = (curCode == kDetectedMeeting && meetingWeight_ < 0.40f);
    if (!shouldSwitchToMeeting && !shouldSwitchToNearField) {
        switchHoldFrames_ = 0;
        return;
    }
    if (silenceRunFrames_ >= kExtendedSilenceFrames) {
        return;
    }
    ++switchHoldFrames_;
    if (switchHoldFrames_ >= kSceneSwitchHoldFrames) {
        const int targetCode = shouldSwitchToMeeting ? kDetectedMeeting : kDetectedNearField;
        detectedSceneCode_.store(targetCode, std::memory_order_release);
        switchHoldFrames_ = 0;
    }
}

} // namespace shike_audio
