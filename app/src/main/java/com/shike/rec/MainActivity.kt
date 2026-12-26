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
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding

class MainActivity : AppCompatActivity() {

    private lateinit var rootContainer: LinearLayout
    private lateinit var btnOpenSettings: LinearLayout
    private lateinit var dotSettingsStatus: View
    private lateinit var tvPermissionAlertBar: TextView
    private lateinit var capsuleView: PorcelainCapsuleView

    private val specBarController = MainSpecBarController(this)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var latestSnapshot = RecordingStateHolder.snapshot
    private var hasRenderedState = false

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
        specBarController.renderSpecPills(latestSnapshot)
        ensureOnboardingGate()
    }

    private fun bindViews() {
        rootContainer = findViewById(R.id.rootContainer)
        btnOpenSettings = findViewById(R.id.btnOpenSettings)
        dotSettingsStatus = findViewById(R.id.dotSettingsStatus)
        tvPermissionAlertBar = findViewById(R.id.tvPermissionAlertBar)
        capsuleView = findViewById(R.id.capsuleView)
        specBarController.bindViews(rootContainer)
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
        capsuleView.setOnClickListener { view ->
            if (!requireOnboardingAccepted()) return@setOnClickListener
            view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            if (RecordingStateHolder.isRecordingNow()) {
                AudioRecorderService.stopRecording(this)
            } else if (!AudioRecorderService.hasRecordPermission(this)) {
                SystemEnvHelper.requestMissingRuntimePermissions(this)
            } else {
                AudioRecorderService.startRecording(this)
            }
        }
        specBarController.setupClicks(
            requireOnboarding = { requireOnboardingAccepted() },
            getSnapshot = { latestSnapshot }
        )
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
            onExit = { finishAffinity() }
        )
    }

    private fun dismissOnboardingDialogs() {
        runCatching { activeLegalDocDialog?.dismiss() }
        activeLegalDocDialog = null
        runCatching { activeOnboardingDialog?.dismiss() }
        activeOnboardingDialog = null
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

        specBarController.renderSpecPills(snap)
        mainHandler.removeCallbacks(timerTicker)

        if (snap.isRecording && snap.startElapsedRealtime > 0L) {
            val elapsedSec = ((SystemClock.elapsedRealtime() - latestSnapshot.startElapsedRealtime) / 1000L)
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
        specBarController.renderSpecPills(latestSnapshot)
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
        specBarController.dismissSpecDialog()
        if (isFinishing && !isChangingConfigurations) {
            ProcessPlaybackAudioRouteStore.reset()
        }
        super.onDestroy()
    }
}
