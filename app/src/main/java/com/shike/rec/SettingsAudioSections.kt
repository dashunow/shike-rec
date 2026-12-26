package com.shike.rec

import android.app.Activity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.TextView
import com.google.android.material.materialswitch.MaterialSwitch

/**
 * 设置页音频与盲录模块：降噪与增益、采集标准与实机麦克风检测、物理按键快捷方式。
 */
internal class SettingsAudioSections(private val activity: Activity) {

    private lateinit var headerNoise: LinearLayout
    private lateinit var tvNoiseHeaderSummary: TextView
    private lateinit var arrowNoise: ImageView
    private lateinit var contentNoise: LinearLayout
    private lateinit var switchNeuralNoise: MaterialSwitch
    private lateinit var switchHighPassFilter: MaterialSwitch
    private lateinit var switchAgc: MaterialSwitch
    private lateinit var rgNoiseLevel: RadioGroup
    private lateinit var rgRecordingScene: RadioGroup

    private lateinit var headerMic: LinearLayout
    private lateinit var tvMicHeaderSummary: TextView
    private lateinit var arrowMic: ImageView
    private lateinit var contentMic: LinearLayout
    private lateinit var tvHardwareCapabilities: TextView
    private lateinit var rgMicProfile: RadioGroup

    private lateinit var headerGesture: LinearLayout
    private lateinit var tvGestureHeaderSummary: TextView
    private lateinit var arrowGesture: ImageView
    private lateinit var contentGesture: LinearLayout
    private lateinit var switchVolumeKey: MaterialSwitch
    private lateinit var rgTriggerMode: RadioGroup
    private lateinit var tvTriggerModeHint: TextView
    private lateinit var layoutComboWindow: LinearLayout
    private lateinit var rgComboWindow: RadioGroup
    private lateinit var layoutLongPressThreshold: LinearLayout
    private lateinit var rgLongPressThreshold: RadioGroup
    private lateinit var switchVibration: MaterialSwitch

    private var cachedHardwareInfo: MicHardwareInfo? = null
    private var lastNonOffNoiseLevel: NoiseReductionLevel = NoiseReductionLevel.STRONG

    fun bindViews(root: View) {
        headerNoise = root.findViewById(R.id.headerNoise)
        tvNoiseHeaderSummary = root.findViewById(R.id.tvNoiseHeaderSummary)
        arrowNoise = root.findViewById(R.id.arrowNoise)
        contentNoise = root.findViewById(R.id.contentNoise)
        switchNeuralNoise = root.findViewById(R.id.switchNeuralNoise)
        switchHighPassFilter = root.findViewById(R.id.switchHighPassFilter)
        switchAgc = root.findViewById(R.id.switchAgc)
        rgNoiseLevel = root.findViewById(R.id.rgNoiseLevel)
        rgRecordingScene = root.findViewById(R.id.rgRecordingScene)

        headerMic = root.findViewById(R.id.headerMic)
        tvMicHeaderSummary = root.findViewById(R.id.tvMicHeaderSummary)
        arrowMic = root.findViewById(R.id.arrowMic)
        contentMic = root.findViewById(R.id.contentMic)
        tvHardwareCapabilities = root.findViewById(R.id.tvHardwareCapabilities)
        rgMicProfile = root.findViewById(R.id.rgMicProfile)

        headerGesture = root.findViewById(R.id.headerGesture)
        tvGestureHeaderSummary = root.findViewById(R.id.tvGestureHeaderSummary)
        arrowGesture = root.findViewById(R.id.arrowGesture)
        contentGesture = root.findViewById(R.id.contentGesture)
        switchVolumeKey = root.findViewById(R.id.switchVolumeKey)
        rgTriggerMode = root.findViewById(R.id.rgTriggerMode)
        tvTriggerModeHint = root.findViewById(R.id.tvTriggerModeHint)
        layoutComboWindow = root.findViewById(R.id.layoutComboWindow)
        rgComboWindow = root.findViewById(R.id.rgComboWindow)
        layoutLongPressThreshold = root.findViewById(R.id.layoutLongPressThreshold)
        rgLongPressThreshold = root.findViewById(R.id.rgLongPressThreshold)
        switchVibration = root.findViewById(R.id.switchVibration)
    }

    fun setup(
        settingsContainer: LinearLayout,
        isSyncing: () -> Boolean,
        withSyncGuard: (() -> Unit) -> Unit,
        onResyncAll: () -> Unit
    ) {
        SettingsSectionWidgets.setSectionExpandedImmediate(contentNoise, arrowNoise, expanded = true)
        headerNoise.setOnClickListener {
            SettingsSectionWidgets.toggleSection(settingsContainer, contentNoise, arrowNoise)
        }
        headerMic.setOnClickListener {
            SettingsSectionWidgets.toggleSection(settingsContainer, contentMic, arrowMic)
        }
        headerGesture.setOnClickListener {
            SettingsSectionWidgets.toggleSection(settingsContainer, contentGesture, arrowGesture)
        }
        setupNoiseControls(isSyncing, withSyncGuard, onResyncAll)
        setupMicControls(isSyncing)
        setupGestureControls(isSyncing)
    }

    private fun setupNoiseControls(
        isSyncing: () -> Boolean,
        withSyncGuard: (() -> Unit) -> Unit,
        onResyncAll: () -> Unit
    ) {
        SettingsSectionWidgets.applyPorcelainSwitchTint(activity, switchNeuralNoise)
        SettingsSectionWidgets.applyPorcelainSwitchTint(activity, switchHighPassFilter)
        SettingsSectionWidgets.applyPorcelainSwitchTint(activity, switchAgc)

        val currentLevel = ShiKePrefs.getNoiseReductionLevel(activity)
        if (currentLevel != NoiseReductionLevel.OFF) {
            lastNonOffNoiseLevel = currentLevel
        }

        SettingsSectionWidgets.bindRadioGroup(
            activity = activity,
            group = rgNoiseLevel,
            options = RecordingSpecCatalog.noiseRadioOptions,
            selectedValue = currentLevel,
            guard = isSyncing
        ) { level ->
            if (level != NoiseReductionLevel.OFF) lastNonOffNoiseLevel = level
            ShiKePrefs.setNoiseReductionLevel(activity, level)
            withSyncGuard { switchNeuralNoise.isChecked = level != NoiseReductionLevel.OFF }
            refreshNoiseHeaderSummary()
        }

        SettingsSectionWidgets.bindRadioGroup(
            activity = activity,
            group = rgRecordingScene,
            options = RecordingSpecCatalog.sceneRadioOptions,
            selectedValue = ShiKePrefs.getRecordingScene(activity),
            guard = isSyncing
        ) { scene ->
            ShiKePrefs.setRecordingScene(activity, scene)
            refreshNoiseHeaderSummary()
        }

        switchNeuralNoise.isChecked = currentLevel != NoiseReductionLevel.OFF
        switchNeuralNoise.setOnCheckedChangeListener { _, isChecked ->
            if (isSyncing()) return@setOnCheckedChangeListener
            val targetLevel = if (isChecked) lastNonOffNoiseLevel else NoiseReductionLevel.OFF
            ShiKePrefs.setNoiseReductionLevel(activity, targetLevel)
            onResyncAll()
            refreshNoiseHeaderSummary()
        }
        switchHighPassFilter.isChecked = ShiKePrefs.isHighPassFilterEnabled(activity)
        switchHighPassFilter.setOnCheckedChangeListener { _, isChecked ->
            if (!isSyncing()) ShiKePrefs.setHighPassFilterEnabled(activity, isChecked)
        }
        switchAgc.isChecked = ShiKePrefs.isAgcEnabled(activity)
        switchAgc.setOnCheckedChangeListener { _, isChecked ->
            if (!isSyncing()) ShiKePrefs.setAgcEnabled(activity, isChecked)
        }
    }

    private fun setupMicControls(isSyncing: () -> Boolean) {
        val hw = getOrInspectHardware()
        val currentProfile = ShiKePrefs.getMicProfile(activity)
        renderHardwareInspection(hw, currentProfile)

        SettingsSectionWidgets.bindRadioGroup(
            activity = activity,
            group = rgMicProfile,
            options = RecordingSpecCatalog.profileRadioOptions,
            selectedValue = currentProfile,
            guard = isSyncing
        ) { profile ->
            ShiKePrefs.setMicProfile(activity, profile)
            renderHardwareInspection(getOrInspectHardware(), profile)
            refreshMicHeaderSummary()
        }
    }

    private fun setupGestureControls(isSyncing: () -> Boolean) {
        SettingsSectionWidgets.applyPorcelainSwitchTint(activity, switchVolumeKey)
        SettingsSectionWidgets.applyPorcelainSwitchTint(activity, switchVibration)

        switchVolumeKey.isChecked = ShiKePrefs.isVolumeKeyEnabled(activity)
        switchVolumeKey.setOnCheckedChangeListener { _, isChecked ->
            if (isSyncing()) return@setOnCheckedChangeListener
            ShiKePrefs.setVolumeKeyEnabled(activity, isChecked)
            refreshGestureHeaderSummary()
        }

        val currentMode = ShiKePrefs.getTriggerMode(activity)
        SettingsSectionWidgets.bindRadioGroup(
            activity = activity,
            group = rgTriggerMode,
            options = RecordingSpecCatalog.triggerModeRadioOptions,
            selectedValue = currentMode,
            guard = isSyncing
        ) { selected ->
            ShiKePrefs.setTriggerMode(activity, selected)
            updateTriggerDetailControls(selected)
            refreshGestureHeaderSummary()
        }
        updateTriggerDetailControls(currentMode)

        SettingsSectionWidgets.bindRadioGroup(
            activity = activity,
            group = rgComboWindow,
            options = RecordingSpecCatalog.comboWindowRadioOptions,
            selectedValue = ShiKePrefs.getComboWindowMs(activity),
            padStartDp = 6,
            padEndDp = 16,
            guard = isSyncing
        ) { ms -> ShiKePrefs.setComboWindowMs(activity, ms) }

        SettingsSectionWidgets.bindRadioGroup(
            activity = activity,
            group = rgLongPressThreshold,
            options = RecordingSpecCatalog.longPressThresholdRadioOptions,
            selectedValue = ShiKePrefs.getLongPressThresholdMs(activity),
            padStartDp = 6,
            padEndDp = 16,
            guard = isSyncing
        ) { ms -> ShiKePrefs.setLongPressThresholdMs(activity, ms) }

        switchVibration.isChecked = ShiKePrefs.isVibrationEnabled(activity)
        switchVibration.setOnCheckedChangeListener { _, isChecked ->
            if (isSyncing()) return@setOnCheckedChangeListener
            ShiKePrefs.setVibrationEnabled(activity, isChecked)
            refreshGestureHeaderSummary()
        }
    }

    fun syncSelections() {
        val currentLevel = ShiKePrefs.getNoiseReductionLevel(activity)
        if (currentLevel != NoiseReductionLevel.OFF) {
            lastNonOffNoiseLevel = currentLevel
        }
        val currentMode = ShiKePrefs.getTriggerMode(activity)
        switchNeuralNoise.isChecked = currentLevel != NoiseReductionLevel.OFF
        switchHighPassFilter.isChecked = ShiKePrefs.isHighPassFilterEnabled(activity)
        switchAgc.isChecked = ShiKePrefs.isAgcEnabled(activity)
        SettingsSectionWidgets.checkRadioByTag(rgNoiseLevel, currentLevel)
        SettingsSectionWidgets.checkRadioByTag(rgRecordingScene, ShiKePrefs.getRecordingScene(activity))
        SettingsSectionWidgets.checkRadioByTag(rgMicProfile, ShiKePrefs.getMicProfile(activity))
        switchVolumeKey.isChecked = ShiKePrefs.isVolumeKeyEnabled(activity)
        switchVibration.isChecked = ShiKePrefs.isVibrationEnabled(activity)
        SettingsSectionWidgets.checkRadioByTag(rgTriggerMode, currentMode)
        SettingsSectionWidgets.checkRadioByTag(rgLongPressThreshold, ShiKePrefs.getLongPressThresholdMs(activity))
        SettingsSectionWidgets.checkRadioByTag(rgComboWindow, ShiKePrefs.getComboWindowMs(activity))
        updateTriggerDetailControls(currentMode)
    }

    fun refreshSummaries() {
        refreshNoiseHeaderSummary()
        refreshMicHeaderSummary()
        refreshGestureHeaderSummary()
    }

    private fun refreshNoiseHeaderSummary() {
        val scene = ShiKePrefs.getRecordingScene(activity)
        val level = ShiKePrefs.getNoiseReductionLevel(activity)
        tvNoiseHeaderSummary.text =
            "${RecordingSpecCatalog.conciseSceneLabel(scene)} · ${RecordingSpecCatalog.conciseNoiseLabel(level)}"
    }

    private fun refreshMicHeaderSummary() {
        val hw = getOrInspectHardware()
        val profile = ShiKePrefs.getMicProfile(activity)
        val mics = MicArrayConfigurator.effectiveMicCount(hw, profile)
        val micLabel = if (mics >= 2) "双麦" else "单麦"
        val khz = profile.sampleRateHz / 1000
        tvMicHeaderSummary.text = "${RecordingSpecCatalog.conciseProfileLabel(profile)} · ${khz}kHz · $micLabel"
    }

    private fun refreshGestureHeaderSummary() {
        val enabled = ShiKePrefs.isVolumeKeyEnabled(activity)
        val mode = ShiKePrefs.getTriggerMode(activity)
        val vib = if (ShiKePrefs.isVibrationEnabled(activity)) "震动" else "静音"
        tvGestureHeaderSummary.text = if (enabled) "${mode.shortLabel} · $vib" else "已关闭 · $vib"
    }

    private fun renderHardwareInspection(hw: MicHardwareInfo, profile: MicCaptureProfile) {
        val enabledMics = MicArrayConfigurator.effectiveMicCount(hw, profile)
        val rawTag = if (hw.supportsUnprocessed) "原生无损" else "标准音源"
        tvHardwareCapabilities.text =
            "实机 ${hw.physicalMicCount} 麦 · 启用 $enabledMics 麦 · ${hw.nativeSampleRateHz}Hz · $rawTag"
    }

    private fun getOrInspectHardware(): MicHardwareInfo {
        return cachedHardwareInfo ?: MicArrayConfigurator.inspectHardware(activity).also {
            cachedHardwareInfo = it
        }
    }

    private fun updateTriggerDetailControls(mode: TriggerMode) {
        layoutLongPressThreshold.visibility = if (mode.isLongPress) View.VISIBLE else View.GONE
        layoutComboWindow.visibility = if (mode.isCombo) View.VISIBLE else View.GONE
        val hintText = when (mode) {
            TriggerMode.VOLUME_UP_POWER_COMBO ->
                "按住音量上键后短按电源键（或判定窗口内先后按下）即可盲录；部分机型同按可能唤出电源菜单或语音助手，若受影响可改用「音量上键 + 音量下键」。"
            TriggerMode.VOLUME_DOWN_POWER_COMBO ->
                "按住音量下键后短按电源键（或判定窗口内先后按下）即可盲录；部分机型同按会触发系统截屏，若受影响可改用「音量上键 + 电源键」或「音量上键 + 音量下键」。"
            TriggerMode.VOLUME_UP_DOWN_COMBO ->
                "同时按下音量上键和下键（或一体音量键极速先后轻按）即可盲录；不触发锁屏与截屏，推荐黑屏盲操使用。"
            else -> null
        }
        if (hintText != null) {
            tvTriggerModeHint.text = hintText
            tvTriggerModeHint.visibility = View.VISIBLE
        } else {
            tvTriggerModeHint.visibility = View.GONE
        }
    }
}
