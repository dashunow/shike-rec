package com.shike.rec

import android.Manifest
import android.app.Activity
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.provider.Settings
import android.transition.AutoTransition
import android.transition.TransitionManager
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.android.material.materialswitch.MaterialSwitch

/**
 * 设置页六大极简折叠模块控制器：
 * 环境体检、存储目录、降噪与增益、采集标准、物理按键快捷、关于拾刻。
 */
internal class SettingsSectionsController(
    private val activity: Activity,
    private val onPickFolder: () -> Unit,
    private val onFolderChanged: () -> Unit
) {

    private lateinit var pillTopEnvStatus: LinearLayout
    private lateinit var dotTopEnv: View
    private lateinit var tvTopEnvCount: TextView

    private lateinit var settingsContainer: LinearLayout

    // 模块 1：环境体检
    private lateinit var headerPermissions: LinearLayout
    private lateinit var tvPermHeaderSummary: TextView
    private lateinit var arrowPermissions: ImageView
    private lateinit var contentPermissions: LinearLayout
    private lateinit var pillPermMic: LinearLayout
    private lateinit var dotPermMic: View
    private lateinit var pillPermNotify: LinearLayout
    private lateinit var dotPermNotify: View
    private lateinit var pillPermAccessibility: LinearLayout
    private lateinit var dotPermAccessibility: View
    private lateinit var pillPermBattery: LinearLayout
    private lateinit var dotPermBattery: View
    private lateinit var btnQuickGrantMissing: TextView
    private lateinit var btnAppPerms: LinearLayout

    // 模块 2：存储目录
    private lateinit var headerStorage: LinearLayout
    private lateinit var tvStorageHeaderSummary: TextView
    private lateinit var arrowStorage: ImageView
    private lateinit var contentStorage: LinearLayout
    private lateinit var rgArchiveFormat: RadioGroup
    private lateinit var tvStorageDetail: TextView
    private lateinit var btnChooseFolder: TextView
    private lateinit var btnResetFolder: TextView

    // 模块 3：降噪与增益
    private lateinit var headerNoise: LinearLayout
    private lateinit var tvNoiseHeaderSummary: TextView
    private lateinit var arrowNoise: ImageView
    private lateinit var contentNoise: LinearLayout
    private lateinit var switchNeuralNoise: MaterialSwitch
    private lateinit var switchHighPassFilter: MaterialSwitch
    private lateinit var switchAgc: MaterialSwitch
    private lateinit var rgNoiseLevel: RadioGroup
    private lateinit var rgRecordingScene: RadioGroup

    // 模块 4：采集标准
    private lateinit var headerMic: LinearLayout
    private lateinit var tvMicHeaderSummary: TextView
    private lateinit var arrowMic: ImageView
    private lateinit var contentMic: LinearLayout
    private lateinit var tvHardwareCapabilities: TextView
    private lateinit var rgMicProfile: RadioGroup

    // 模块 5：物理按键快捷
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

    // 模块 6：关于拾刻
    private lateinit var headerAbout: LinearLayout
    private lateinit var tvAboutHeaderSummary: TextView
    private lateinit var arrowAbout: ImageView
    private lateinit var contentAbout: LinearLayout
    private lateinit var dotAboutZeroNet: View
    private lateinit var tvAboutZeroNetStatus: TextView
    private lateinit var btnAboutTerms: LinearLayout
    private lateinit var btnAboutPrivacy: LinearLayout
    private lateinit var btnAboutLicenses: LinearLayout
    private lateinit var btnAboutHomepage: LinearLayout
    private lateinit var tvAboutHomepageDisplay: TextView
    private lateinit var tvAboutFooterVersion: TextView
    private lateinit var tvAboutFooterCopyright: TextView

    private var activeAboutDocDialog: Dialog? = null
    private var userToggledPermissions = false
    private var cachedHardwareInfo: MicHardwareInfo? = null
    private var isSyncingNoiseControls = false
    private var isSyncingGestureControls = false
    private var lastNonOffNoiseLevel: NoiseReductionLevel = NoiseReductionLevel.STRONG

    fun bindViews(root: View) {
        pillTopEnvStatus = root.findViewById(R.id.pillTopEnvStatus)
        dotTopEnv = root.findViewById(R.id.dotTopEnv)
        tvTopEnvCount = root.findViewById(R.id.tvTopEnvCount)

        settingsContainer = root.findViewById(R.id.settingsContainer)

        headerPermissions = root.findViewById(R.id.headerPermissions)
        tvPermHeaderSummary = root.findViewById(R.id.tvPermHeaderSummary)
        arrowPermissions = root.findViewById(R.id.arrowPermissions)
        contentPermissions = root.findViewById(R.id.contentPermissions)
        pillPermMic = root.findViewById(R.id.pillPermMic)
        dotPermMic = root.findViewById(R.id.dotPermMic)
        pillPermNotify = root.findViewById(R.id.pillPermNotify)
        dotPermNotify = root.findViewById(R.id.dotPermNotify)
        pillPermAccessibility = root.findViewById(R.id.pillPermAccessibility)
        dotPermAccessibility = root.findViewById(R.id.dotPermAccessibility)
        pillPermBattery = root.findViewById(R.id.pillPermBattery)
        dotPermBattery = root.findViewById(R.id.dotPermBattery)
        btnQuickGrantMissing = root.findViewById(R.id.btnQuickGrantMissing)
        btnAppPerms = root.findViewById(R.id.btnAppPerms)

        headerStorage = root.findViewById(R.id.headerStorage)
        tvStorageHeaderSummary = root.findViewById(R.id.tvStorageHeaderSummary)
        arrowStorage = root.findViewById(R.id.arrowStorage)
        contentStorage = root.findViewById(R.id.contentStorage)
        rgArchiveFormat = root.findViewById(R.id.rgArchiveFormat)
        tvStorageDetail = root.findViewById(R.id.tvStorageDetail)
        btnChooseFolder = root.findViewById(R.id.btnChooseFolder)
        btnResetFolder = root.findViewById(R.id.btnResetFolder)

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

        headerAbout = root.findViewById(R.id.headerAbout)
        tvAboutHeaderSummary = root.findViewById(R.id.tvAboutHeaderSummary)
        arrowAbout = root.findViewById(R.id.arrowAbout)
        contentAbout = root.findViewById(R.id.contentAbout)
        dotAboutZeroNet = root.findViewById(R.id.dotAboutZeroNet)
        tvAboutZeroNetStatus = root.findViewById(R.id.tvAboutZeroNetStatus)
        btnAboutTerms = root.findViewById(R.id.btnAboutTerms)
        btnAboutPrivacy = root.findViewById(R.id.btnAboutPrivacy)
        btnAboutLicenses = root.findViewById(R.id.btnAboutLicenses)
        btnAboutHomepage = root.findViewById(R.id.btnAboutHomepage)
        tvAboutHomepageDisplay = root.findViewById(R.id.tvAboutHomepageDisplay)
        tvAboutFooterVersion = root.findViewById(R.id.tvAboutFooterVersion)
        tvAboutFooterCopyright = root.findViewById(R.id.tvAboutFooterCopyright)
    }

    fun setup(onTopEnvClick: () -> Unit) {
        pillTopEnvStatus.setOnClickListener {
            onTopEnvClick()
            setSectionExpandedImmediate(contentPermissions, arrowPermissions, expanded = true)
        }
        setupAccordions()
        setupPermissionActions()
        setupStorageAndFormatControls()
        setupNoiseControls()
        setupMicControls()
        setupGestureControls()
        setupAboutControls()
        refreshAboutSection()
    }

    fun refreshAll() {
        syncSelections()
        refreshPermissionSection()
        refreshStorageSection()
        refreshNoiseHeaderSummary()
        refreshMicHeaderSummary()
        refreshGestureHeaderSummary()
        refreshAboutSection()
    }

    fun refreshStorageSection() {
        val rawPath = RecordingStorage.getDisplayStoragePath(activity)
        val shortPath = PorcelainFormatters.conciseStoragePath(rawPath)
        val hasCustom = RecordingStorage.hasCustomDirectory(activity)
        tvStorageHeaderSummary.text = shortPath
        tvStorageDetail.text = if (hasCustom) "自定义：$shortPath" else "默认：$shortPath"
        btnResetFolder.isEnabled = hasCustom
        btnResetFolder.alpha = if (hasCustom) 1.0f else 0.45f
    }

    fun onRequestPermissionsResult(requestCode: Int) {
        refreshPermissionSection()
        if (requestCode == SystemEnvHelper.REQ_CODE_RUNTIME_PERMISSIONS &&
            !AudioRecorderService.hasRecordPermission(activity)
        ) {
            val canAskAgain = ActivityCompat.shouldShowRequestPermissionRationale(
                activity,
                Manifest.permission.RECORD_AUDIO
            )
            if (!canAskAgain) {
                Toast.makeText(activity, "请在系统权限设置中开启麦克风", Toast.LENGTH_SHORT).show()
                openAppDetailsSettings()
            }
        }
    }

    fun onDestroy() {
        dismissAboutDocDialog()
    }

    private fun setupAccordions() {
        setSectionExpandedImmediate(contentNoise, arrowNoise, expanded = true)
        setSectionExpandedImmediate(contentAbout, arrowAbout, expanded = false)
        headerPermissions.setOnClickListener {
            userToggledPermissions = true
            toggleSection(contentPermissions, arrowPermissions)
        }
        headerStorage.setOnClickListener { toggleSection(contentStorage, arrowStorage) }
        headerNoise.setOnClickListener { toggleSection(contentNoise, arrowNoise) }
        headerMic.setOnClickListener { toggleSection(contentMic, arrowMic) }
        headerGesture.setOnClickListener { toggleSection(contentGesture, arrowGesture) }
        headerAbout.setOnClickListener { toggleSection(contentAbout, arrowAbout) }
    }

    private fun toggleSection(content: View, arrow: ImageView) {
        val expand = content.visibility != View.VISIBLE
        TransitionManager.beginDelayedTransition(
            settingsContainer,
            AutoTransition().apply { duration = 180L }
        )
        content.visibility = if (expand) View.VISIBLE else View.GONE
        arrow.animate()
            .rotation(if (expand) 180f else 0f)
            .setDuration(180L)
            .start()
    }

    private fun setSectionExpandedImmediate(content: View, arrow: ImageView, expanded: Boolean) {
        content.visibility = if (expanded) View.VISIBLE else View.GONE
        arrow.rotation = if (expanded) 180f else 0f
    }

    private fun setupPermissionActions() {
        val requestRuntime = View.OnClickListener {
            if (!SystemEnvHelper.requestMissingRuntimePermissions(activity)) {
                Toast.makeText(activity, "麦克风与通知已开启", Toast.LENGTH_SHORT).show()
            }
        }
        pillPermMic.setOnClickListener(requestRuntime)
        pillPermNotify.setOnClickListener(requestRuntime)
        pillPermAccessibility.setOnClickListener {
            PorcelainFormatters.startActivitySafely(
                activity,
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS),
                "无法打开无障碍设置"
            )
        }
        pillPermBattery.setOnClickListener { openBatteryWhitelist() }
        btnQuickGrantMissing.setOnClickListener {
            val health = SystemEnvHelper.inspectEnvHealth(activity)
            when {
                !health.hasMic || !health.hasNotify ->
                    SystemEnvHelper.requestMissingRuntimePermissions(activity)
                !health.hasAccessibility ->
                    PorcelainFormatters.startActivitySafely(
                        activity,
                        Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS),
                        "无法打开无障碍设置"
                    )
                !health.ignoringBattery ->
                    openBatteryWhitelist()
            }
        }
        btnAppPerms.setOnClickListener { openAppDetailsSettings() }
    }

    private fun setupStorageAndFormatControls() {
        val formatLabels = listOf(
            ArchiveFormat.M4A to "M4A · 通用 1.4M/分",
            ArchiveFormat.WAV to "WAV · 无损 11M/分",
            ArchiveFormat.OGG to "OGG · 小体积 0.7M/分"
        )
        bindRadioGroup(
            group = rgArchiveFormat,
            options = formatLabels,
            selectedValue = ShiKePrefs.getArchiveFormat(activity)
        ) { selected ->
            ShiKePrefs.setArchiveFormat(activity, selected)
            refreshStorageSection()
        }

        btnChooseFolder.setOnClickListener { onPickFolder() }
        btnResetFolder.setOnClickListener {
            RecordingStorage.resetToDefaultDirectory(activity)
            refreshStorageSection()
            onFolderChanged()
            Toast.makeText(activity, "已恢复默认目录", Toast.LENGTH_SHORT).show()
        }
    }

    private fun setupNoiseControls() {
        applyPorcelainSwitchTint(switchNeuralNoise)
        applyPorcelainSwitchTint(switchHighPassFilter)
        applyPorcelainSwitchTint(switchAgc)

        val currentLevel = ShiKePrefs.getNoiseReductionLevel(activity)
        if (currentLevel != NoiseReductionLevel.OFF) {
            lastNonOffNoiseLevel = currentLevel
        }

        val noiseLabels = listOf(
            NoiseReductionLevel.STRONG to "强降噪 · RNNoise 满配",
            NoiseReductionLevel.STANDARD to "标准 · 均衡自然",
            NoiseReductionLevel.LIGHT to "轻降噪 · 低功耗",
            NoiseReductionLevel.OFF to "原声 · 关闭降噪"
        )
        bindRadioGroup(
            group = rgNoiseLevel,
            options = noiseLabels,
            selectedValue = currentLevel,
            guard = { isSyncingNoiseControls }
        ) { level ->
            if (level != NoiseReductionLevel.OFF) {
                lastNonOffNoiseLevel = level
            }
            ShiKePrefs.setNoiseReductionLevel(activity, level)
            isSyncingNoiseControls = true
            switchNeuralNoise.isChecked = level != NoiseReductionLevel.OFF
            isSyncingNoiseControls = false
            refreshNoiseHeaderSummary()
        }

        val sceneLabels = listOf(
            RecordingScene.AUTO to "自适应",
            RecordingScene.MEETING to "远场",
            RecordingScene.NEAR_FIELD to "近场"
        )
        bindRadioGroup(
            group = rgRecordingScene,
            options = sceneLabels,
            selectedValue = ShiKePrefs.getRecordingScene(activity),
            guard = { isSyncingNoiseControls }
        ) { scene ->
            ShiKePrefs.setRecordingScene(activity, scene)
            refreshNoiseHeaderSummary()
        }

        switchNeuralNoise.isChecked = currentLevel != NoiseReductionLevel.OFF
        switchNeuralNoise.setOnCheckedChangeListener { _, isChecked ->
            if (isSyncingNoiseControls) return@setOnCheckedChangeListener
            val targetLevel = if (isChecked) lastNonOffNoiseLevel else NoiseReductionLevel.OFF
            ShiKePrefs.setNoiseReductionLevel(activity, targetLevel)
            syncSelections()
            refreshNoiseHeaderSummary()
        }

        switchHighPassFilter.isChecked = ShiKePrefs.isHighPassFilterEnabled(activity)
        switchHighPassFilter.setOnCheckedChangeListener { _, isChecked ->
            ShiKePrefs.setHighPassFilterEnabled(activity, isChecked)
        }

        switchAgc.isChecked = ShiKePrefs.isAgcEnabled(activity)
        switchAgc.setOnCheckedChangeListener { _, isChecked ->
            ShiKePrefs.setAgcEnabled(activity, isChecked)
        }
    }

    private fun setupMicControls() {
        val hw = getOrInspectHardware()
        val currentProfile = ShiKePrefs.getMicProfile(activity)
        renderHardwareInspection(hw, currentProfile)

        val profileOptions = listOf(
            MicCaptureProfile.STUDIO_MAX to "高音质 · 48kHz · 双麦",
            MicCaptureProfile.HIGH_CLARITY_STEREO to "清晰 · 48kHz · 128k",
            MicCaptureProfile.VOICE_BALANCED to "均衡 · 32kHz · 单麦",
            MicCaptureProfile.ULTRA_SAVER to "省电 · 16kHz · 小体积"
        )
        bindRadioGroup(
            group = rgMicProfile,
            options = profileOptions,
            selectedValue = currentProfile
        ) { profile ->
            ShiKePrefs.setMicProfile(activity, profile)
            renderHardwareInspection(getOrInspectHardware(), profile)
            refreshMicHeaderSummary()
        }
    }

    private fun setupGestureControls() {
        applyPorcelainSwitchTint(switchVolumeKey)
        applyPorcelainSwitchTint(switchVibration)

        switchVolumeKey.isChecked = ShiKePrefs.isVolumeKeyEnabled(activity)
        switchVolumeKey.setOnCheckedChangeListener { _, isChecked ->
            if (isSyncingGestureControls) return@setOnCheckedChangeListener
            ShiKePrefs.setVolumeKeyEnabled(activity, isChecked)
            refreshGestureHeaderSummary()
        }

        val currentMode = ShiKePrefs.getTriggerMode(activity)
        val triggerOptions = listOf(
            TriggerMode.VOLUME_UP_DOUBLE_PRESS to "双击音量上键（推荐）",
            TriggerMode.VOLUME_UP_POWER_COMBO to "音量上键 + 电源键（组合键）",
            TriggerMode.VOLUME_DOWN_POWER_COMBO to "音量下键 + 电源键（组合键）",
            TriggerMode.VOLUME_UP_DOWN_COMBO to "音量上键 + 音量下键（组合键）",
            TriggerMode.VOLUME_UP_LONG_PRESS to "长按音量上键",
            TriggerMode.VOLUME_DOWN_LONG_PRESS to "长按音量下键",
            TriggerMode.VOLUME_DOWN_DOUBLE_PRESS to "双击音量下键"
        )
        bindRadioGroup(
            group = rgTriggerMode,
            options = triggerOptions,
            selectedValue = currentMode,
            guard = { isSyncingGestureControls }
        ) { selected ->
            ShiKePrefs.setTriggerMode(activity, selected)
            updateTriggerDetailControls(selected)
            refreshGestureHeaderSummary()
        }
        updateTriggerDetailControls(currentMode)

        val comboWindows = listOf(400L to "400ms", 600L to "600ms", 900L to "900ms")
        bindRadioGroup(
            group = rgComboWindow,
            options = comboWindows,
            selectedValue = ShiKePrefs.getComboWindowMs(activity),
            padStartDp = 6,
            padEndDp = 16,
            guard = { isSyncingGestureControls }
        ) { ms ->
            ShiKePrefs.setComboWindowMs(activity, ms)
        }

        val thresholds = listOf(500L to "500ms", 600L to "600ms", 800L to "800ms")
        bindRadioGroup(
            group = rgLongPressThreshold,
            options = thresholds,
            selectedValue = ShiKePrefs.getLongPressThresholdMs(activity),
            padStartDp = 6,
            padEndDp = 16,
            guard = { isSyncingGestureControls }
        ) { ms ->
            ShiKePrefs.setLongPressThresholdMs(activity, ms)
        }

        switchVibration.isChecked = ShiKePrefs.isVibrationEnabled(activity)
        switchVibration.setOnCheckedChangeListener { _, isChecked ->
            if (isSyncingGestureControls) return@setOnCheckedChangeListener
            ShiKePrefs.setVibrationEnabled(activity, isChecked)
            refreshGestureHeaderSummary()
        }
    }

    private fun setupAboutControls() {
        btnAboutTerms.setOnClickListener { openAboutLegalDoc(LegalDocType.TERMS_OF_USE) }
        btnAboutPrivacy.setOnClickListener { openAboutLegalDoc(LegalDocType.PRIVACY_OFFLINE) }
        btnAboutLicenses.setOnClickListener { openAboutLegalDoc(LegalDocType.OPEN_SOURCE_NOTICES) }
        btnAboutHomepage.setOnClickListener {
            val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            clipboard?.setPrimaryClip(
                ClipData.newPlainText("ShiKe Homepage", LegalDocs.PROJECT_HOMEPAGE_URL)
            )
            Toast.makeText(activity, "已复制开源主页地址", Toast.LENGTH_SHORT).show()
        }
    }

    private fun openAboutLegalDoc(docType: LegalDocType) {
        dismissAboutDocDialog()
        activeAboutDocDialog = PorcelainDialogs.showLegalDocumentDialog(activity, docType)
    }

    private fun dismissAboutDocDialog() {
        runCatching { activeAboutDocDialog?.dismiss() }
        activeAboutDocDialog = null
    }

    private fun refreshAboutSection() {
        val versionName = SystemEnvHelper.getAppVersionName(activity)
        val isZeroNet = SystemEnvHelper.isZeroNetworkPermissionVerified(activity)

        tvAboutHeaderSummary.text = "V$versionName · 纯本地无网"
        dotAboutZeroNet.setBackgroundResource(
            if (isZeroNet) R.drawable.bg_dot_ready else R.drawable.bg_dot_warn
        )
        tvAboutZeroNetStatus.text = if (isZeroNet) {
            "本机权限自检通过：未声明 INTERNET 联网权限 · 支持全程断网/飞行模式运行"
        } else {
            "纯本地无网架构 · 支持全程断网/飞行模式运行"
        }
        tvAboutHomepageDisplay.text = LegalDocs.PROJECT_HOMEPAGE_DISPLAY
        tvAboutFooterVersion.text =
            "拾刻 ShiKe ${SystemEnvHelper.getAppVersionDisplay(activity)} · Apache-2.0 开源"
        tvAboutFooterCopyright.text = LegalDocs.COPYRIGHT_NOTICE
    }

    private fun refreshPermissionSection() {
        val health = SystemEnvHelper.inspectEnvHealth(activity)
        tvTopEnvCount.text = "${health.readyCount}/4"
        dotTopEnv.setBackgroundResource(
            if (health.isAllReady) R.drawable.bg_dot_ready else R.drawable.bg_dot_warn
        )

        tvPermHeaderSummary.text = if (health.isAllReady) "4/4 正常" else "${health.readyCount}/4 待开启"

        dotPermMic.setBackgroundResource(if (health.hasMic) R.drawable.bg_dot_ready else R.drawable.bg_dot_warn)
        dotPermNotify.setBackgroundResource(if (health.hasNotify) R.drawable.bg_dot_ready else R.drawable.bg_dot_warn)
        dotPermAccessibility.setBackgroundResource(
            if (health.hasAccessibility) R.drawable.bg_dot_ready else R.drawable.bg_dot_warn
        )
        dotPermBattery.setBackgroundResource(
            if (health.ignoringBattery) R.drawable.bg_dot_ready else R.drawable.bg_dot_warn
        )

        btnQuickGrantMissing.visibility = if (health.isAllReady) View.GONE else View.VISIBLE

        if (!userToggledPermissions) {
            setSectionExpandedImmediate(contentPermissions, arrowPermissions, expanded = true)
        }
    }

    private fun syncSelections() {
        val currentLevel = ShiKePrefs.getNoiseReductionLevel(activity)
        if (currentLevel != NoiseReductionLevel.OFF) {
            lastNonOffNoiseLevel = currentLevel
        }
        isSyncingNoiseControls = true
        try {
            switchNeuralNoise.isChecked = currentLevel != NoiseReductionLevel.OFF
            checkRadioByTag(rgNoiseLevel, currentLevel)
            checkRadioByTag(rgRecordingScene, ShiKePrefs.getRecordingScene(activity))
            checkRadioByTag(rgArchiveFormat, ShiKePrefs.getArchiveFormat(activity))
            checkRadioByTag(rgMicProfile, ShiKePrefs.getMicProfile(activity))
        } finally {
            isSyncingNoiseControls = false
        }

        val currentMode = ShiKePrefs.getTriggerMode(activity)
        isSyncingGestureControls = true
        try {
            switchVolumeKey.isChecked = ShiKePrefs.isVolumeKeyEnabled(activity)
            switchVibration.isChecked = ShiKePrefs.isVibrationEnabled(activity)
            checkRadioByTag(rgTriggerMode, currentMode)
            checkRadioByTag(rgLongPressThreshold, ShiKePrefs.getLongPressThresholdMs(activity))
            checkRadioByTag(rgComboWindow, ShiKePrefs.getComboWindowMs(activity))
            updateTriggerDetailControls(currentMode)
        } finally {
            isSyncingGestureControls = false
        }
    }

    private fun refreshNoiseHeaderSummary() {
        val scene = ShiKePrefs.getRecordingScene(activity)
        val level = ShiKePrefs.getNoiseReductionLevel(activity)
        tvNoiseHeaderSummary.text =
            "${MainActivity.conciseSceneLabel(scene)} · ${MainActivity.conciseNoiseLabel(level)}"
    }

    private fun refreshMicHeaderSummary() {
        val hw = getOrInspectHardware()
        val profile = ShiKePrefs.getMicProfile(activity)
        val mics = MicArrayConfigurator.effectiveMicCount(hw, profile)
        val micLabel = if (mics >= 2) "双麦" else "单麦"
        val khz = profile.sampleRateHz / 1000
        tvMicHeaderSummary.text = "${MainActivity.conciseProfileLabel(profile)} · ${khz}kHz · $micLabel"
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

    private fun applyPorcelainSwitchTint(sw: MaterialSwitch) {
        val vermilion = ContextCompat.getColor(activity, R.color.porcelain_vermilion)
        val trackOff = ContextCompat.getColor(activity, R.color.porcelain_switch_track_off)
        val thumb = ContextCompat.getColor(activity, R.color.porcelain_switch_thumb)
        val states = arrayOf(
            intArrayOf(android.R.attr.state_checked),
            intArrayOf(-android.R.attr.state_checked)
        )
        sw.trackTintList = ColorStateList(states, intArrayOf(vermilion, trackOff))
        sw.trackDecorationTintList = ColorStateList(states, intArrayOf(vermilion, trackOff))
        sw.thumbTintList = ColorStateList(states, intArrayOf(thumb, thumb))
    }

    private fun <T : Any> bindRadioGroup(
        group: RadioGroup,
        options: List<Pair<T, String>>,
        selectedValue: T,
        padStartDp: Int = 8,
        padEndDp: Int = 6,
        guard: (() -> Boolean)? = null,
        onSelected: (T) -> Unit
    ) {
        val primaryText = ContextCompat.getColor(activity, R.color.porcelain_ink_primary)
        val accentTint = ColorStateList.valueOf(ContextCompat.getColor(activity, R.color.porcelain_vermilion))
        val minH = PorcelainFormatters.dpToPx(activity, 44)
        val padStart = PorcelainFormatters.dpToPx(activity, padStartDp)
        val padEnd = PorcelainFormatters.dpToPx(activity, padEndDp)
        val padVert = PorcelainFormatters.dpToPx(activity, 6)

        options.forEach { (value, labelText) ->
            val rb = RadioButton(activity).apply {
                id = View.generateViewId()
                text = labelText
                tag = value
                textSize = 13f
                fontFeatureSettings = "tnum"
                minHeight = minH
                setTextColor(primaryText)
                buttonTintList = accentTint
                setPadding(padStart, padVert, padEnd, padVert)
            }
            group.addView(rb)
            if (value == selectedValue) {
                rb.isChecked = true
            }
        }

        group.setOnCheckedChangeListener { rg, checkedId ->
            if (guard?.invoke() == true) return@setOnCheckedChangeListener
            @Suppress("UNCHECKED_CAST")
            val picked = rg.findViewById<RadioButton>(checkedId)?.tag as? T ?: return@setOnCheckedChangeListener
            onSelected(picked)
        }
    }

    private fun checkRadioByTag(group: RadioGroup, targetTag: Any) {
        for (i in 0 until group.childCount) {
            val rb = group.getChildAt(i) as? RadioButton ?: continue
            if (rb.tag == targetTag) {
                if (!rb.isChecked) rb.isChecked = true
                break
            }
        }
    }

    private fun openBatteryWhitelist() {
        if (SystemEnvHelper.isIgnoringBatteryOptimizations(activity)) {
            Toast.makeText(activity, "已在后台白名单", Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${activity.packageName}")
        }
        val launched = runCatching {
            activity.startActivity(intent)
            true
        }.getOrDefault(false)
        if (!launched) {
            PorcelainFormatters.startActivitySafely(
                activity,
                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
                "无法打开电池优化设置"
            )
        }
    }

    private fun openAppDetailsSettings() {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", activity.packageName, null)
        }
        PorcelainFormatters.startActivitySafely(activity, intent, "无法打开应用详情页")
    }
}
