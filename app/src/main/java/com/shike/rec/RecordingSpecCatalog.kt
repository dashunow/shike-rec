package com.shike.rec

/**
 * 录音规格、降噪档位、场景与按键触发方式的统一文案与选项目录，
 * 避免 MainActivity 与 SettingsSectionsController 各自维护重复文案或跨页耦合。
 */
internal object RecordingSpecCatalog {

    fun conciseNoiseLabel(level: NoiseReductionLevel): String = when (level) {
        NoiseReductionLevel.STRONG -> "强降噪"
        NoiseReductionLevel.STANDARD -> "标准"
        NoiseReductionLevel.LIGHT -> "轻降噪"
        NoiseReductionLevel.OFF -> "原声"
    }

    fun conciseProfileLabel(profile: MicCaptureProfile): String = when (profile) {
        MicCaptureProfile.STUDIO_MAX -> "高音质"
        MicCaptureProfile.HIGH_CLARITY_STEREO -> "清晰"
        MicCaptureProfile.VOICE_BALANCED -> "均衡"
        MicCaptureProfile.ULTRA_SAVER -> "省电"
    }

    fun conciseFormatLabel(format: ArchiveFormat): String = when (format) {
        ArchiveFormat.M4A -> "M4A"
        ArchiveFormat.WAV -> "WAV"
        ArchiveFormat.OGG -> "OGG"
    }

    fun conciseSceneLabel(scene: RecordingScene): String = when (scene) {
        RecordingScene.AUTO -> "自适应"
        RecordingScene.MEETING -> "远场"
        RecordingScene.NEAR_FIELD -> "近场"
    }

    fun conciseDetectedSceneLabel(detected: DetectedScene): String = when (detected) {
        DetectedScene.MEETING -> "远场"
        DetectedScene.NEAR_FIELD -> "近场"
        DetectedScene.ANALYZING -> "感知"
    }

    val noisePickerOptions: List<SpecOption<NoiseReductionLevel>> = listOf(
        SpecOption(NoiseReductionLevel.STRONG, "强降噪", "RNNoise 满配 · 默认"),
        SpecOption(NoiseReductionLevel.STANDARD, "标准", "均衡自然"),
        SpecOption(NoiseReductionLevel.LIGHT, "轻降噪", "低功耗"),
        SpecOption(NoiseReductionLevel.OFF, "原声", "关闭降噪")
    )

    val profilePickerOptions: List<SpecOption<MicCaptureProfile>> = listOf(
        SpecOption(MicCaptureProfile.STUDIO_MAX, "高音质", "48kHz · 双麦"),
        SpecOption(MicCaptureProfile.HIGH_CLARITY_STEREO, "清晰", "48kHz · 128k"),
        SpecOption(MicCaptureProfile.VOICE_BALANCED, "均衡", "32kHz · 单麦"),
        SpecOption(MicCaptureProfile.ULTRA_SAVER, "省电", "16kHz · 小体积")
    )

    val formatPickerOptions: List<SpecOption<ArchiveFormat>> = listOf(
        SpecOption(ArchiveFormat.M4A, "M4A", "通用 · 1.4M/分"),
        SpecOption(ArchiveFormat.WAV, "WAV", "无损 · 11M/分"),
        SpecOption(ArchiveFormat.OGG, "OGG", "小体积 · 0.7M/分")
    )

    val scenePickerOptions: List<SpecOption<RecordingScene>> = listOf(
        SpecOption(RecordingScene.AUTO, "自适应", "自动感知远近场"),
        SpecOption(RecordingScene.MEETING, "远场", "多人会议增强"),
        SpecOption(RecordingScene.NEAR_FIELD, "近场", "面对面沟通")
    )

    val formatRadioOptions: List<Pair<ArchiveFormat, String>> = listOf(
        ArchiveFormat.M4A to "M4A · 通用 1.4M/分",
        ArchiveFormat.WAV to "WAV · 无损 11M/分",
        ArchiveFormat.OGG to "OGG · 小体积 0.7M/分"
    )

    val noiseRadioOptions: List<Pair<NoiseReductionLevel, String>> = listOf(
        NoiseReductionLevel.STRONG to "强降噪 · RNNoise 满配",
        NoiseReductionLevel.STANDARD to "标准 · 均衡自然",
        NoiseReductionLevel.LIGHT to "轻降噪 · 低功耗",
        NoiseReductionLevel.OFF to "原声 · 关闭降噪"
    )

    val sceneRadioOptions: List<Pair<RecordingScene, String>> = listOf(
        RecordingScene.AUTO to "自适应",
        RecordingScene.MEETING to "远场",
        RecordingScene.NEAR_FIELD to "近场"
    )

    val profileRadioOptions: List<Pair<MicCaptureProfile, String>> = listOf(
        MicCaptureProfile.STUDIO_MAX to "高音质 · 48kHz · 双麦",
        MicCaptureProfile.HIGH_CLARITY_STEREO to "清晰 · 48kHz · 128k",
        MicCaptureProfile.VOICE_BALANCED to "均衡 · 32kHz · 单麦",
        MicCaptureProfile.ULTRA_SAVER to "省电 · 16kHz · 小体积"
    )

    val triggerModeRadioOptions: List<Pair<TriggerMode, String>> = listOf(
        TriggerMode.VOLUME_UP_DOUBLE_PRESS to "双击音量上键（推荐）",
        TriggerMode.VOLUME_UP_POWER_COMBO to "音量上键 + 电源键（组合键）",
        TriggerMode.VOLUME_DOWN_POWER_COMBO to "音量下键 + 电源键（组合键）",
        TriggerMode.VOLUME_UP_DOWN_COMBO to "音量上键 + 音量下键（组合键）",
        TriggerMode.VOLUME_UP_LONG_PRESS to "长按音量上键",
        TriggerMode.VOLUME_DOWN_LONG_PRESS to "长按音量下键",
        TriggerMode.VOLUME_DOWN_DOUBLE_PRESS to "双击音量下键"
    )

    val comboWindowRadioOptions: List<Pair<Long, String>> = listOf(
        400L to "400ms",
        600L to "600ms",
        900L to "900ms"
    )

    val longPressThresholdRadioOptions: List<Pair<Long, String>> = listOf(
        500L to "500ms",
        600L to "600ms",
        800L to "800ms"
    )
}
