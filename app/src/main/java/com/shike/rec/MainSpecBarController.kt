package com.shike.rec

import android.app.Activity
import android.app.Dialog
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat

/**
 * 首页底部 4 项快速规格胶囊栏控制器：
 * 统一管理降噪档位、采集标准、存档格式、录制场景的展示态与原位快选面板。
 */
internal class MainSpecBarController(private val activity: Activity) {

    private lateinit var pillSpecNoise: TextView
    private lateinit var pillSpecProfile: TextView
    private lateinit var pillSpecFormat: TextView
    private lateinit var pillSpecScene: LinearLayout
    private lateinit var dotLiveScene: View
    private lateinit var tvSpecScene: TextView

    private var activeRecordingNoise: NoiseReductionLevel? = null
    private var activeRecordingFormat: ArchiveFormat? = null
    private var activeSpecDialog: Dialog? = null

    fun bindViews(root: View) {
        pillSpecNoise = root.findViewById(R.id.pillSpecNoise)
        pillSpecProfile = root.findViewById(R.id.pillSpecProfile)
        pillSpecFormat = root.findViewById(R.id.pillSpecFormat)
        pillSpecScene = root.findViewById(R.id.pillSpecScene)
        dotLiveScene = root.findViewById(R.id.dotLiveScene)
        tvSpecScene = root.findViewById(R.id.tvSpecScene)
    }

    fun setupClicks(
        requireOnboarding: () -> Boolean,
        getSnapshot: () -> RecordingSnapshot
    ) {
        pillSpecNoise.setOnClickListener {
            if (!requireOnboarding()) return@setOnClickListener
            showSpecPicker(
                title = "降噪",
                options = RecordingSpecCatalog.noisePickerOptions,
                current = ShiKePrefs.getNoiseReductionLevel(activity),
                getSnapshot = getSnapshot,
                onHighlight = { setPillActiveHighlight(pillSpecNoise, active = true) },
                onSave = { picked -> ShiKePrefs.setNoiseReductionLevel(activity, picked) }
            )
        }
        pillSpecProfile.setOnClickListener {
            if (!requireOnboarding()) return@setOnClickListener
            showSpecPicker(
                title = "采集标准",
                options = RecordingSpecCatalog.profilePickerOptions,
                current = ShiKePrefs.getMicProfile(activity),
                getSnapshot = getSnapshot,
                onHighlight = { setPillActiveHighlight(pillSpecProfile, active = true) },
                onSave = { picked -> ShiKePrefs.setMicProfile(activity, picked) }
            )
        }
        pillSpecFormat.setOnClickListener {
            if (!requireOnboarding()) return@setOnClickListener
            showSpecPicker(
                title = "存档格式",
                options = RecordingSpecCatalog.formatPickerOptions,
                current = ShiKePrefs.getArchiveFormat(activity),
                getSnapshot = getSnapshot,
                onHighlight = { setPillActiveHighlight(pillSpecFormat, active = true) },
                onSave = { picked -> ShiKePrefs.setArchiveFormat(activity, picked) }
            )
        }
        pillSpecScene.setOnClickListener {
            if (!requireOnboarding()) return@setOnClickListener
            showSpecPicker(
                title = "场景",
                options = RecordingSpecCatalog.scenePickerOptions,
                current = ShiKePrefs.getRecordingScene(activity),
                getSnapshot = getSnapshot,
                onHighlight = {
                    pillSpecScene.setBackgroundResource(R.drawable.bg_porcelain_pill_active)
                    tvSpecScene.setTextColor(ContextCompat.getColor(activity, R.color.porcelain_vermilion))
                },
                onSave = { picked -> ShiKePrefs.setRecordingScene(activity, picked) }
            )
        }
    }

    private fun <T> showSpecPicker(
        title: String,
        options: List<SpecOption<T>>,
        current: T,
        getSnapshot: () -> RecordingSnapshot,
        onHighlight: () -> Unit,
        onSave: (T) -> Unit
    ) {
        dismissSpecDialog()
        renderSpecPills(getSnapshot())
        onHighlight()
        activeSpecDialog = PorcelainDialogs.showBottomSpecPicker(
            context = activity,
            title = title,
            options = options,
            selected = current,
            onDismiss = {
                activeSpecDialog = null
                renderSpecPills(getSnapshot())
            }
        ) { picked ->
            onSave(picked)
            renderSpecPills(getSnapshot())
            notifyIfRecordingActive()
        }
    }

    fun renderSpecPills(snap: RecordingSnapshot) {
        if (snap.isRecording) {
            if (activeRecordingNoise == null) {
                activeRecordingNoise = ShiKePrefs.getNoiseReductionLevel(activity)
            }
            if (activeRecordingFormat == null) {
                activeRecordingFormat = ShiKePrefs.getArchiveFormat(activity)
            }
        } else {
            activeRecordingNoise = null
            activeRecordingFormat = null
        }

        val noise = if (snap.isRecording) {
            activeRecordingNoise ?: ShiKePrefs.getNoiseReductionLevel(activity)
        } else {
            ShiKePrefs.getNoiseReductionLevel(activity)
        }
        val isFallbackRecording = snap.isRecording && snap.activeProfile == null
        val displayProfile = snap.activeProfile ?: ShiKePrefs.getMicProfile(activity)
        val displayFormat = when {
            isFallbackRecording -> ArchiveFormat.M4A
            snap.isRecording -> activeRecordingFormat ?: ShiKePrefs.getArchiveFormat(activity)
            else -> ShiKePrefs.getArchiveFormat(activity)
        }

        setPillActiveHighlight(pillSpecNoise, active = false)
        setPillActiveHighlight(pillSpecProfile, active = false)
        setPillActiveHighlight(pillSpecFormat, active = false)

        pillSpecNoise.text = "${RecordingSpecCatalog.conciseNoiseLabel(noise)} ▾"
        pillSpecProfile.text = if (isFallbackRecording) {
            "单麦 ▾"
        } else {
            "${RecordingSpecCatalog.conciseProfileLabel(displayProfile)} ▾"
        }
        pillSpecFormat.text = "${RecordingSpecCatalog.conciseFormatLabel(displayFormat)} ▾"
        renderScenePill(snap, noise)
    }

    private fun renderScenePill(snap: RecordingSnapshot, noise: NoiseReductionLevel) {
        val configuredScene = ShiKePrefs.getRecordingScene(activity)
        val activeScene = snap.activeScene ?: configuredScene
        val isLiveAutoScene = snap.isRecording &&
            activeScene == RecordingScene.AUTO &&
            noise != NoiseReductionLevel.OFF

        if (isLiveAutoScene) {
            pillSpecScene.setBackgroundResource(R.drawable.bg_porcelain_pill_active)
            dotLiveScene.visibility = View.VISIBLE
            tvSpecScene.text = RecordingSpecCatalog.conciseDetectedSceneLabel(snap.detectedScene)
            tvSpecScene.setTextColor(ContextCompat.getColor(activity, R.color.porcelain_vermilion))
        } else {
            pillSpecScene.setBackgroundResource(R.drawable.bg_porcelain_pill)
            dotLiveScene.visibility = View.GONE
            val sceneToShow = if (snap.isRecording) activeScene else configuredScene
            tvSpecScene.text = "${RecordingSpecCatalog.conciseSceneLabel(sceneToShow)} ▾"
            tvSpecScene.setTextColor(ContextCompat.getColor(activity, R.color.porcelain_ink_primary))
        }
    }

    fun dismissSpecDialog() {
        val current = activeSpecDialog ?: return
        activeSpecDialog = null
        current.setOnDismissListener(null)
        runCatching { current.dismiss() }
    }

    private fun setPillActiveHighlight(pill: TextView, active: Boolean) {
        pill.setBackgroundResource(
            if (active) R.drawable.bg_porcelain_pill_active else R.drawable.bg_porcelain_pill
        )
        pill.setTextColor(
            ContextCompat.getColor(
                activity,
                if (active) R.color.porcelain_vermilion else R.color.porcelain_ink_primary
            )
        )
    }

    private fun notifyIfRecordingActive() {
        if (RecordingStateHolder.isRecordingNow()) {
            Toast.makeText(activity, "下次录音生效", Toast.LENGTH_SHORT).show()
        }
    }
}
