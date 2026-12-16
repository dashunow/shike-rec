package com.shike.rec

import android.content.Context
import android.net.Uri
import android.view.KeyEvent

enum class TriggerMode(
    val label: String,
    val keyCode: Int,
    val isDoublePress: Boolean
) {
    VOLUME_UP_DOUBLE_PRESS(
        label = "双击音量上键（推荐 · 不影响长按调音量）",
        keyCode = KeyEvent.KEYCODE_VOLUME_UP,
        isDoublePress = true
    ),
    VOLUME_UP_LONG_PRESS(
        label = "长按音量上键",
        keyCode = KeyEvent.KEYCODE_VOLUME_UP,
        isDoublePress = false
    ),
    VOLUME_DOWN_LONG_PRESS(
        label = "长按音量下键",
        keyCode = KeyEvent.KEYCODE_VOLUME_DOWN,
        isDoublePress = false
    ),
    VOLUME_DOWN_DOUBLE_PRESS(
        label = "双击音量下键",
        keyCode = KeyEvent.KEYCODE_VOLUME_DOWN,
        isDoublePress = true
    )
}

enum class NoiseReductionLevel(
    val modeOrdinal: Int
) {
    OFF(modeOrdinal = 0),
    LIGHT(modeOrdinal = 1),
    STANDARD(modeOrdinal = 2),
    STRONG(modeOrdinal = 3)
}

enum class RecordingScene(
    val sceneOrdinal: Int,
    val label: String,
    val shortLabel: String,
    val summary: String
) {
    AUTO(
        sceneOrdinal = 0,
        label = "智能自适应（默认）",
        shortLabel = "智能自适应",
        summary = "自动感知远场会议与小范围沟通，实时平滑调节增益、降噪与门控"
    ),
    MEETING(
        sceneOrdinal = 1,
        label = "远场会议",
        shortLabel = "远场会议",
        summary = "广角拾音 + 远场人声动态增强 + 满配降噪防吞弱音，适合会议室多人发言"
    ),
    NEAR_FIELD(
        sceneOrdinal = 2,
        label = "小范围沟通",
        shortLabel = "近场沟通",
        summary = "聚焦近场人声 + 温和增益防抽吸感 + 满配降噪保真，适合 1–2 米面对面沟通"
    );

    fun initialDetectedScene(): DetectedScene = when (this) {
        MEETING -> DetectedScene.MEETING
        NEAR_FIELD -> DetectedScene.NEAR_FIELD
        AUTO -> DetectedScene.ANALYZING
    }
}

enum class DetectedScene(
    val code: Int,
    val shortLabel: String
) {
    ANALYZING(0, "感知中"),
    MEETING(1, "远场"),
    NEAR_FIELD(2, "近场");

    companion object {
        fun fromCode(code: Int): DetectedScene =
            entries.firstOrNull { it.code == code } ?: ANALYZING
    }
}

enum class ArchiveFormat(
    val ext: String,
    val mimeType: String,
    val shortLabel: String
) {
    M4A(
        ext = "m4a",
        mimeType = "audio/mp4",
        shortLabel = "M4A"
    ),
    WAV(
        ext = "wav",
        mimeType = "audio/wav",
        shortLabel = "WAV 无损"
    ),
    OGG(
        ext = "ogg",
        mimeType = "audio/ogg",
        shortLabel = "OGG 高效"
    )
}

object ShiKePrefs {
    private const val PREF_NAME = "shike_prefs"
    private const val KEY_VOLUME_KEY_ENABLED = "volume_key_enabled"
    private const val KEY_TRIGGER_MODE = "trigger_mode"
    private const val KEY_LONG_PRESS_MS = "long_press_threshold_ms"
    private const val KEY_MIC_PROFILE = "mic_profile"
    private const val KEY_VIBRATION_ENABLED = "vibration_enabled"
    private const val KEY_NOISE_REDUCTION_LEVEL = "noise_reduction_level"
    private const val KEY_RECORDING_SCENE = "recording_scene"
    private const val KEY_ARCHIVE_FORMAT = "archive_format"
    private const val KEY_HIGH_PASS_FILTER_ENABLED = "high_pass_filter_enabled"
    private const val KEY_AGC_ENABLED = "agc_enabled"
    private const val KEY_CUSTOM_TREE_URI = "custom_tree_uri"
    private const val KEY_CUSTOM_FOLDER_DISPLAY_NAME = "custom_folder_display_name"
    const val CURRENT_ONBOARDING_VERSION = 1
    private const val KEY_ACCEPTED_ONBOARDING_VERSION = "accepted_onboarding_version"

    private const val LONG_PRESS_MIN_MS = 350L
    private const val LONG_PRESS_MAX_MS = 1500L

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    private inline fun <reified T : Enum<T>> readEnum(
        context: Context,
        key: String,
        default: T
    ): T {
        val raw = prefs(context).getString(key, null) ?: return default
        return runCatching { enumValueOf<T>(raw) }.getOrDefault(default)
    }

    fun hasAcceptedOnboarding(context: Context): Boolean =
        prefs(context).getInt(KEY_ACCEPTED_ONBOARDING_VERSION, 0) >= CURRENT_ONBOARDING_VERSION

    fun setOnboardingAccepted(context: Context) {
        prefs(context).edit().putInt(KEY_ACCEPTED_ONBOARDING_VERSION, CURRENT_ONBOARDING_VERSION).apply()
    }

    fun isVolumeKeyEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_VOLUME_KEY_ENABLED, true)

    fun setVolumeKeyEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_VOLUME_KEY_ENABLED, enabled).apply()
    }

    fun getTriggerMode(context: Context): TriggerMode =
        readEnum(context, KEY_TRIGGER_MODE, TriggerMode.VOLUME_UP_DOUBLE_PRESS)

    fun setTriggerMode(context: Context, mode: TriggerMode) {
        prefs(context).edit().putString(KEY_TRIGGER_MODE, mode.name).apply()
    }

    fun getLongPressThresholdMs(context: Context): Long =
        prefs(context).getLong(KEY_LONG_PRESS_MS, 600L).coerceIn(LONG_PRESS_MIN_MS, LONG_PRESS_MAX_MS)

    fun setLongPressThresholdMs(context: Context, thresholdMs: Long) {
        prefs(context).edit().putLong(KEY_LONG_PRESS_MS, thresholdMs.coerceIn(LONG_PRESS_MIN_MS, LONG_PRESS_MAX_MS)).apply()
    }

    fun getMicProfile(context: Context): MicCaptureProfile =
        readEnum(context, KEY_MIC_PROFILE, MicArrayConfigurator.DEFAULT_PROFILE)

    fun setMicProfile(context: Context, profile: MicCaptureProfile) {
        prefs(context).edit().putString(KEY_MIC_PROFILE, profile.name).apply()
    }

    fun isVibrationEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_VIBRATION_ENABLED, true)

    fun setVibrationEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_VIBRATION_ENABLED, enabled).apply()
    }

    fun getNoiseReductionLevel(context: Context): NoiseReductionLevel =
        readEnum(context, KEY_NOISE_REDUCTION_LEVEL, NoiseReductionLevel.STRONG)

    fun setNoiseReductionLevel(context: Context, level: NoiseReductionLevel) {
        prefs(context).edit().putString(KEY_NOISE_REDUCTION_LEVEL, level.name).apply()
    }

    fun getRecordingScene(context: Context): RecordingScene =
        readEnum(context, KEY_RECORDING_SCENE, RecordingScene.AUTO)

    fun setRecordingScene(context: Context, scene: RecordingScene) {
        prefs(context).edit().putString(KEY_RECORDING_SCENE, scene.name).apply()
    }

    fun getArchiveFormat(context: Context): ArchiveFormat =
        readEnum(context, KEY_ARCHIVE_FORMAT, ArchiveFormat.M4A)

    fun setArchiveFormat(context: Context, format: ArchiveFormat) {
        prefs(context).edit().putString(KEY_ARCHIVE_FORMAT, format.name).apply()
    }

    fun isHighPassFilterEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_HIGH_PASS_FILTER_ENABLED, true)

    fun setHighPassFilterEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_HIGH_PASS_FILTER_ENABLED, enabled).apply()
    }

    fun isAgcEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AGC_ENABLED, true)

    fun setAgcEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AGC_ENABLED, enabled).apply()
    }

    fun getCustomTreeUri(context: Context): Uri? {
        val raw = prefs(context).getString(KEY_CUSTOM_TREE_URI, null) ?: return null
        return raw.takeIf { it.isNotBlank() }?.let { runCatching { Uri.parse(it) }.getOrNull() }
    }

    fun setCustomTreeUri(context: Context, uri: Uri?) {
        prefs(context).edit().apply {
            if (uri == null) {
                remove(KEY_CUSTOM_TREE_URI)
            } else {
                putString(KEY_CUSTOM_TREE_URI, uri.toString())
            }
        }.apply()
    }

    fun getCustomFolderDisplayName(context: Context): String? =
        prefs(context).getString(KEY_CUSTOM_FOLDER_DISPLAY_NAME, null)?.takeIf { it.isNotBlank() }

    fun setCustomFolderDisplayName(context: Context, name: String?) {
        prefs(context).edit().apply {
            if (name.isNullOrBlank()) {
                remove(KEY_CUSTOM_FOLDER_DISPLAY_NAME)
            } else {
                putString(KEY_CUSTOM_FOLDER_DISPLAY_NAME, name)
            }
        }.apply()
    }
}
