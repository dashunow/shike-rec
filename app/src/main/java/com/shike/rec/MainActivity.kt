package com.shike.rec

import android.app.Dialog
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding

class MainActivity : AppCompatActivity() {

    private lateinit var rootContainer: LinearLayout
    private lateinit var btnOpenSettings: LinearLayout
    private lateinit var dotSettingsStatus: View
    private lateinit var tvPermissionAlertBar: TextView

    private lateinit var capsuleView: PorcelainCapsuleView

    private lateinit var pillSpecNoise: TextView
    private lateinit var pillSpecProfile: TextView
    private lateinit var pillSpecFormat: TextView
    private lateinit var pillSpecScene: LinearLayout
    private lateinit var dotLiveScene: View
    private lateinit var tvSpecScene: TextView

    private val mainHandler = Handler(Looper.getMainLooper())
    private var latestSnapshot = RecordingStateHolder.snapshot
    private var hasRenderedState = false
    private var activeRecordingNoise: NoiseReductionLevel? = null
    private var activeRecordingFormat: ArchiveFormat? = null

    private var activeSpecDialog: Dialog? = null
    private var activeOnboardingDialog: Dialog? = null
    private var activeLegalDocDialog: Dialog? = null

    private val timerTicker = object : Runnable {
        override fun run() {
            if (latestSnapshot.isRecording && latestSnapshot.startElapsedRealtime > 0L) {
                val elapsedSec = ((SystemClock.elapsedRealtime() - latestSnapshot.startElapsedRealtime) / 1000L)
                    .coerceAtLeast(0L)
                capsuleView.setTimerText(PorcelainFormatters.formatHmsDuration(elapsedSec))
                mainHandler.postDelayed(this, 500L)
            }
        }
    }

    private val stateListener: (RecordingSnapshot) -> Unit = { snap ->
        val prev = latestSnapshot
        latestSnapshot = snap
        renderRecordingState(prev, snap)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            ProcessPlaybackAudioRouteStore.reset()
        }
        SystemEnvHelper.configureSystemBars(this)
        setContentView(R.layout.activity_main)

        bindViews()
        applyEdgeToEdgeInsets()
        initInteractions()
        expandCompactTouchTargets()
        renderSpecPills(latestSnapshot)
        ensureOnboardingGate()
    }

    private fun bindViews() {
        rootContainer = findViewById(R.id.rootContainer)
        btnOpenSettings = findViewById(R.id.btnOpenSettings)
        dotSettingsStatus = findViewById(R.id.dotSettingsStatus)
        tvPermissionAlertBar = findViewById(R.id.tvPermissionAlertBar)

        capsuleView = findViewById(R.id.capsuleView)

        pillSpecNoise = findViewById(R.id.pillSpecNoise)
        pillSpecProfile = findViewById(R.id.pillSpecProfile)
        pillSpecFormat = findViewById(R.id.pillSpecFormat)
        pillSpecScene = findViewById(R.id.pillSpecScene)
        dotLiveScene = findViewById(R.id.dotLiveScene)
        tvSpecScene = findViewById(R.id.tvSpecScene)
    }

    private fun applyEdgeToEdgeInsets() {
        val baseStart = rootContainer.paddingStart
        val baseTop = rootContainer.paddingTop
        val baseEnd = rootContainer.paddingEnd
        val baseBottom = rootContainer.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.updatePadding(
                left = baseStart + bars.left,
                top = baseTop + bars.top,
                right = baseEnd + bars.right,
                bottom = baseBottom + bars.bottom
            )
            insets
        }
    }

    private fun expandCompactTouchTargets() {
        PorcelainFormatters.expandTouchTarget(btnOpenSettings, 48)
        PorcelainFormatters.expandTouchTarget(tvPermissionAlertBar, 48)
    }

    private fun initInteractions() {
        btnOpenSettings.setOnClickListener {
            if (!requireOnboardingAccepted()) return@setOnClickListener
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        tvPermissionAlertBar.setOnClickListener {
            if (!requireOnboardingAccepted()) return@setOnClickListener
            startActivity(
                Intent(this, SettingsActivity::class.java).apply {
                    putExtra(SettingsActivity.EXTRA_INITIAL_TAB, SettingsActivity.TAB_SETTINGS)
                }
            )
        }

        // 点击中央一体瓷竖向胶囊直接开始 / 结束录音
        capsuleView.setOnClickListener { view ->
            if (!requireOnboardingAccepted()) return@setOnClickListener
            view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            if (RecordingStateHolder.isRecordingNow()) {
                AudioRecorderService.stopRecording(this)
            } else {
                if (!AudioRecorderService.hasRecordPermission(this)) {
                    SystemEnvHelper.requestMissingRuntimePermissions(this)
                    return@setOnClickListener
                }
                AudioRecorderService.startRecording(this)
            }
        }

        pillSpecNoise.setOnClickListener {
            if (requireOnboardingAccepted()) showNoisePicker()
        }
        pillSpecProfile.setOnClickListener {
            if (requireOnboardingAccepted()) showProfilePicker()
        }
        pillSpecFormat.setOnClickListener {
            if (requireOnboardingAccepted()) showFormatPicker()
        }
        pillSpecScene.setOnClickListener {
            if (requireOnboardingAccepted()) showScenePicker()
        }
    }

    private fun requireOnboardingAccepted(): Boolean {
        if (ShiKePrefs.hasAcceptedOnboarding(this)) return true
        ensureOnboardingGate()
        return false
    }

    private fun ensureOnboardingGate() {
        if (ShiKePrefs.hasAcceptedOnboarding(this)) return
        if (activeOnboardingDialog?.isShowing == true) return
        activeOnboardingDialog = PorcelainDialogs.showFirstLaunchOfflineNoticeDialog(
            context = this,
            isZeroNetVerified = SystemEnvHelper.isZeroNetworkPermissionVerified(this),
            onOpenDoc = { docType ->
                runCatching { activeLegalDocDialog?.dismiss() }
                activeLegalDocDialog = PorcelainDialogs.showLegalDocumentDialog(this, docType)
            },
            onAgree = {
                ShiKePrefs.setOnboardingAccepted(this)
                refreshPermissionIndicator()
            },
            onExit = {
                finishAffinity()
            }
        )
    }

    private fun dismissOnboardingDialogs() {
        runCatching { activeLegalDocDialog?.dismiss() }
        activeLegalDocDialog = null
        runCatching { activeOnboardingDialog?.dismiss() }
        activeOnboardingDialog = null
    }

    private fun showNoisePicker() {
        dismissSpecDialog()
        renderSpecPills(latestSnapshot)
        setPillActiveHighlight(pillSpecNoise, active = true)
        val current = ShiKePrefs.getNoiseReductionLevel(this)
        val options = listOf(
            SpecOption(NoiseReductionLevel.STRONG, "强降噪", "RNNoise 满配 · 默认"),
            SpecOption(NoiseReductionLevel.STANDARD, "标准", "均衡自然"),
            SpecOption(NoiseReductionLevel.LIGHT, "轻降噪", "低功耗"),
            SpecOption(NoiseReductionLevel.OFF, "原声", "关闭降噪")
        )
        activeSpecDialog = PorcelainDialogs.showBottomSpecPicker(
            context = this,
            title = "降噪",
            options = options,
            selected = current,
            onDismiss = {
                activeSpecDialog = null
                renderSpecPills(latestSnapshot)
            }
        ) { picked ->
            ShiKePrefs.setNoiseReductionLevel(this, picked)
            renderSpecPills(latestSnapshot)
            notifyIfRecordingActive()
        }
    }

    private fun showProfilePicker() {
        dismissSpecDialog()
        renderSpecPills(latestSnapshot)
        setPillActiveHighlight(pillSpecProfile, active = true)
        val current = ShiKePrefs.getMicProfile(this)
        val options = listOf(
            SpecOption(MicCaptureProfile.STUDIO_MAX, "高音质", "48kHz · 双麦"),
            SpecOption(MicCaptureProfile.HIGH_CLARITY_STEREO, "清晰", "48kHz · 128k"),
            SpecOption(MicCaptureProfile.VOICE_BALANCED, "均衡", "32kHz · 单麦"),
            SpecOption(MicCaptureProfile.ULTRA_SAVER, "省电", "16kHz · 小体积")
        )
        activeSpecDialog = PorcelainDialogs.showBottomSpecPicker(
            context = this,
            title = "采集标准",
            options = options,
            selected = current,
            onDismiss = {
                activeSpecDialog = null
                renderSpecPills(latestSnapshot)
            }
        ) { picked ->
            ShiKePrefs.setMicProfile(this, picked)
            renderSpecPills(latestSnapshot)
            notifyIfRecordingActive()
        }
    }

    private fun showFormatPicker() {
        dismissSpecDialog()
        renderSpecPills(latestSnapshot)
        setPillActiveHighlight(pillSpecFormat, active = true)
        val current = ShiKePrefs.getArchiveFormat(this)
        val options = listOf(
            SpecOption(ArchiveFormat.M4A, "M4A", "通用 · 1.4M/分"),
            SpecOption(ArchiveFormat.WAV, "WAV", "无损 · 11M/分"),
            SpecOption(ArchiveFormat.OGG, "OGG", "小体积 · 0.7M/分")
        )
        activeSpecDialog = PorcelainDialogs.showBottomSpecPicker(
            context = this,
            title = "存档格式",
            options = options,
            selected = current,
            onDismiss = {
                activeSpecDialog = null
                renderSpecPills(latestSnapshot)
            }
        ) { picked ->
            ShiKePrefs.setArchiveFormat(this, picked)
            renderSpecPills(latestSnapshot)
            notifyIfRecordingActive()
        }
    }

    private fun showScenePicker() {
        dismissSpecDialog()
        renderSpecPills(latestSnapshot)
        pillSpecScene.setBackgroundResource(R.drawable.bg_porcelain_pill_active)
        tvSpecScene.setTextColor(ContextCompat.getColor(this, R.color.porcelain_vermilion))
        val current = ShiKePrefs.getRecordingScene(this)
        val options = listOf(
            SpecOption(RecordingScene.AUTO, "自适应", "自动感知远近场"),
            SpecOption(RecordingScene.MEETING, "远场", "多人会议增强"),
            SpecOption(RecordingScene.NEAR_FIELD, "近场", "面对面沟通")
        )
        activeSpecDialog = PorcelainDialogs.showBottomSpecPicker(
            context = this,
            title = "场景",
            options = options,
            selected = current,
            onDismiss = {
                activeSpecDialog = null
                renderSpecPills(latestSnapshot)
            }
        ) { picked ->
            ShiKePrefs.setRecordingScene(this, picked)
            renderSpecPills(latestSnapshot)
            notifyIfRecordingActive()
        }
    }

    private fun setPillActiveHighlight(pill: TextView, active: Boolean) {
        pill.setBackgroundResource(
            if (active) R.drawable.bg_porcelain_pill_active else R.drawable.bg_porcelain_pill
        )
        pill.setTextColor(
            ContextCompat.getColor(
                this,
                if (active) R.color.porcelain_vermilion else R.color.porcelain_ink_primary
            )
        )
    }

    private fun notifyIfRecordingActive() {
        if (RecordingStateHolder.isRecordingNow()) {
            Toast.makeText(this, "下次录音生效", Toast.LENGTH_SHORT).show()
        }
    }

    private fun dismissSpecDialog() {
        val current = activeSpecDialog ?: return
        activeSpecDialog = null
        current.setOnDismissListener(null)
        runCatching { current.dismiss() }
    }

    private fun renderSpecPills(snap: RecordingSnapshot) {
        if (snap.isRecording) {
            if (activeRecordingNoise == null) {
                activeRecordingNoise = ShiKePrefs.getNoiseReductionLevel(this)
            }
            if (activeRecordingFormat == null) {
                activeRecordingFormat = ShiKePrefs.getArchiveFormat(this)
            }
        } else {
            activeRecordingNoise = null
            activeRecordingFormat = null
        }

        val noise = if (snap.isRecording) {
            activeRecordingNoise ?: ShiKePrefs.getNoiseReductionLevel(this)
        } else {
            ShiKePrefs.getNoiseReductionLevel(this)
        }
        val isFallbackRecording = snap.isRecording && snap.activeProfile == null
        val displayProfile = snap.activeProfile ?: ShiKePrefs.getMicProfile(this)
        val displayFormat = if (isFallbackRecording) {
            ArchiveFormat.M4A
        } else if (snap.isRecording) {
            activeRecordingFormat ?: ShiKePrefs.getArchiveFormat(this)
        } else {
            ShiKePrefs.getArchiveFormat(this)
        }
        val configuredScene = ShiKePrefs.getRecordingScene(this)
        val activeScene = snap.activeScene ?: configuredScene

        setPillActiveHighlight(pillSpecNoise, active = false)
        setPillActiveHighlight(pillSpecProfile, active = false)
        setPillActiveHighlight(pillSpecFormat, active = false)

        pillSpecNoise.text = "${conciseNoiseLabel(noise)} ▾"
        pillSpecProfile.text = if (isFallbackRecording) {
            "单麦 ▾"
        } else {
            "${conciseProfileLabel(displayProfile)} ▾"
        }
        pillSpecFormat.text = "${conciseFormatLabel(displayFormat)} ▾"

        val isLiveAutoScene = snap.isRecording &&
            activeScene == RecordingScene.AUTO &&
            noise != NoiseReductionLevel.OFF

        if (isLiveAutoScene) {
            pillSpecScene.setBackgroundResource(R.drawable.bg_porcelain_pill_active)
            dotLiveScene.visibility = View.VISIBLE
            tvSpecScene.text = conciseDetectedSceneLabel(snap.detectedScene)
            tvSpecScene.setTextColor(ContextCompat.getColor(this, R.color.porcelain_vermilion))
        } else {
            pillSpecScene.setBackgroundResource(R.drawable.bg_porcelain_pill)
            dotLiveScene.visibility = View.GONE
            val sceneToShow = if (snap.isRecording) activeScene else configuredScene
            tvSpecScene.text = "${conciseSceneLabel(sceneToShow)} ▾"
            tvSpecScene.setTextColor(ContextCompat.getColor(this, R.color.porcelain_ink_primary))
        }
    }

    private fun renderRecordingState(prev: RecordingSnapshot, snap: RecordingSnapshot) {
        capsuleView.setRecordingState(snap.isRecording)
        capsuleView.updateAmplitude(snap.amplitudeLevel)

        val stateChanged = !hasRenderedState ||
            prev.isRecording != snap.isRecording ||
            prev.activeProfile != snap.activeProfile ||
            prev.activeScene != snap.activeScene ||
            prev.detectedScene != snap.detectedScene ||
            prev.lastError != snap.lastError

        if (!stateChanged) return
        hasRenderedState = true

        renderSpecPills(snap)
        mainHandler.removeCallbacks(timerTicker)

        if (snap.isRecording && snap.startElapsedRealtime > 0L) {
            val elapsedSec = ((SystemClock.elapsedRealtime() - snap.startElapsedRealtime) / 1000L)
                .coerceAtLeast(0L)
            capsuleView.setTimerText(PorcelainFormatters.formatHmsDuration(elapsedSec))
            mainHandler.post(timerTicker)
        } else {
            capsuleView.setTimerText("00:00:00")
        }

        if (!snap.lastError.isNullOrBlank() && snap.lastError != prev.lastError) {
            Toast.makeText(this, snap.lastError, Toast.LENGTH_SHORT).show()
        }
    }

    private fun refreshPermissionIndicator() {
        val health = SystemEnvHelper.inspectEnvHealth(this)
        if (health.isAllReady) {
            dotSettingsStatus.setBackgroundResource(R.drawable.bg_dot_ready)
            tvPermissionAlertBar.visibility = View.GONE
        } else {
            dotSettingsStatus.setBackgroundResource(R.drawable.bg_dot_warn)
            tvPermissionAlertBar.visibility = View.VISIBLE
            tvPermissionAlertBar.text = "环境 ${health.readyCount}/4 · 点此开启 ›"
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refreshPermissionIndicator()
        if (requestCode == SystemEnvHelper.REQ_CODE_RUNTIME_PERMISSIONS &&
            !AudioRecorderService.hasRecordPermission(this)
        ) {
            Toast.makeText(this, "需开启麦克风权限", Toast.LENGTH_SHORT).show()
            startActivity(
                Intent(this, SettingsActivity::class.java).apply {
                    putExtra(SettingsActivity.EXTRA_INITIAL_TAB, SettingsActivity.TAB_SETTINGS)
                }
            )
        }
    }

    override fun onStart() {
        super.onStart()
        RecordingStateHolder.addListener(stateListener)
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionIndicator()
        renderSpecPills(latestSnapshot)
        ensureOnboardingGate()
    }

    override fun onStop() {
        super.onStop()
        RecordingStateHolder.removeListener(stateListener)
        hasRenderedState = false
        mainHandler.removeCallbacks(timerTicker)
    }

    override fun onDestroy() {
        dismissOnboardingDialogs()
        dismissSpecDialog()
        if (isFinishing && !isChangingConfigurations) {
            ProcessPlaybackAudioRouteStore.reset()
        }
        super.onDestroy()
    }

    companion object {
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
    }
}
