package com.shike.rec

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.core.widget.NestedScrollView
import java.util.concurrent.Executors

class SettingsActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_INITIAL_TAB = "initial_tab"
        const val TAB_LIST = "list"
        const val TAB_SETTINGS = "settings"
        private const val KEY_PLAYBACK_AUDIO_ROUTE = "playback_audio_route"
    }

    private lateinit var settingsRoot: LinearLayout
    private lateinit var layoutTopBar: LinearLayout
    private lateinit var btnBack: ImageButton

    private lateinit var tabList: LinearLayout
    private lateinit var tvTabListTitle: TextView
    private lateinit var tvTabListCount: TextView
    private lateinit var tabSettings: LinearLayout
    private lateinit var tvTabSettingsTitle: TextView

    private lateinit var panelList: View
    private lateinit var layoutListSearchRow: LinearLayout
    private lateinit var layoutListDirectoryRow: LinearLayout
    private lateinit var listScrollContent: LinearLayout
    private lateinit var pillAudioRouteHint: LinearLayout
    private lateinit var panelSettings: NestedScrollView
    private lateinit var settingsContainer: LinearLayout

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor()

    private lateinit var listController: RecordingsListController
    private lateinit var sectionsController: SettingsSectionsController

    private var wasRecordingActive = RecordingStateHolder.isRecordingNow()

    private val recordingStateListener: (RecordingSnapshot) -> Unit = { snap ->
        if (snap.isRecording) {
            listController.stopPlayback()
        }
        if (wasRecordingActive && !snap.isRecording) {
            listController.refreshRecordingsList()
        }
        wasRecordingActive = snap.isRecording
    }

    private val openDocumentTreeLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        if (treeUri != null) {
            val saved = RecordingStorage.setCustomDirectory(this, treeUri)
            sectionsController.refreshStorageSection()
            listController.refreshRecordingsList()
            val msg = if (saved) "目录已更新" else "无法获取目录写入权限"
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SystemEnvHelper.configureSystemBars(this)
        setContentView(R.layout.activity_settings)

        bindViews()
        applyEdgeToEdgeInsets()
        setupTabs()

        listController = RecordingsListController(
            activity = this,
            mainHandler = mainHandler,
            ioExecutor = ioExecutor,
            tvTabListCount = tvTabListCount
        ).apply {
            bindViews(settingsRoot)
            setup()
            restoreAudioRoute(savedInstanceState?.getString(KEY_PLAYBACK_AUDIO_ROUTE))
        }

        sectionsController = SettingsSectionsController(
            activity = this,
            onPickFolder = { openDocumentTreeLauncher.launch(null) },
            onFolderChanged = { listController.refreshRecordingsList() }
        ).apply {
            bindViews(settingsRoot)
            setup(onTopEnvClick = { switchTab(TAB_SETTINGS) })
        }

        val initialTab = intent?.getStringExtra(EXTRA_INITIAL_TAB)
        switchTab(if (initialTab == TAB_SETTINGS) TAB_SETTINGS else TAB_LIST)
    }

    private fun bindViews() {
        settingsRoot = findViewById(R.id.settingsRoot)
        layoutTopBar = findViewById(R.id.layoutTopBar)
        btnBack = findViewById(R.id.btnBack)

        tabList = findViewById(R.id.tabList)
        tvTabListTitle = findViewById(R.id.tvTabListTitle)
        tvTabListCount = findViewById(R.id.tvTabListCount)
        tabSettings = findViewById(R.id.tabSettings)
        tvTabSettingsTitle = findViewById(R.id.tvTabSettingsTitle)

        panelList = findViewById(R.id.panelList)
        layoutListSearchRow = findViewById(R.id.layoutListSearchRow)
        layoutListDirectoryRow = findViewById(R.id.layoutListDirectoryRow)
        listScrollContent = findViewById(R.id.listScrollContent)
        pillAudioRouteHint = findViewById(R.id.pillAudioRouteHint)
        panelSettings = findViewById(R.id.panelSettings)
        settingsContainer = findViewById(R.id.settingsContainer)

        btnBack.setOnClickListener { finish() }
        PorcelainFormatters.expandTouchTarget(btnBack, 48)
    }

    private fun applyEdgeToEdgeInsets() {
        val topStart = layoutTopBar.paddingStart
        val topTop = layoutTopBar.paddingTop
        val topEnd = layoutTopBar.paddingEnd
        val topBottom = layoutTopBar.paddingBottom

        val searchStart = layoutListSearchRow.paddingStart
        val searchTop = layoutListSearchRow.paddingTop
        val searchEnd = layoutListSearchRow.paddingEnd
        val searchBottom = layoutListSearchRow.paddingBottom

        val dirStart = layoutListDirectoryRow.paddingStart
        val dirTop = layoutListDirectoryRow.paddingTop
        val dirEnd = layoutListDirectoryRow.paddingEnd
        val dirBottom = layoutListDirectoryRow.paddingBottom

        val listStart = listScrollContent.paddingStart
        val listTop = listScrollContent.paddingTop
        val listEnd = listScrollContent.paddingEnd
        val listBottom = listScrollContent.paddingBottom

        val baseHintBottomMargin = (pillAudioRouteHint.layoutParams as? ViewGroup.MarginLayoutParams)
            ?.bottomMargin ?: PorcelainFormatters.dpToPx(this, 18)

        val setStart = settingsContainer.paddingStart
        val setTop = settingsContainer.paddingTop
        val setEnd = settingsContainer.paddingEnd
        val setBottom = settingsContainer.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(settingsRoot) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            layoutTopBar.updatePadding(
                left = topStart + bars.left,
                top = topTop + bars.top,
                right = topEnd + bars.right,
                bottom = topBottom
            )
            layoutListSearchRow.updatePadding(
                left = searchStart + bars.left,
                top = searchTop,
                right = searchEnd + bars.right,
                bottom = searchBottom
            )
            layoutListDirectoryRow.updatePadding(
                left = dirStart + bars.left,
                top = dirTop,
                right = dirEnd + bars.right,
                bottom = dirBottom
            )
            listScrollContent.updatePadding(
                left = listStart + bars.left,
                top = listTop,
                right = listEnd + bars.right,
                bottom = listBottom + bars.bottom
            )
            (pillAudioRouteHint.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
                val targetBottom = baseHintBottomMargin + bars.bottom
                if (lp.bottomMargin != targetBottom) {
                    lp.bottomMargin = targetBottom
                    pillAudioRouteHint.layoutParams = lp
                }
            }
            settingsContainer.updatePadding(
                left = setStart + bars.left,
                top = setTop,
                right = setEnd + bars.right,
                bottom = setBottom + bars.bottom
            )
            insets
        }
    }

    private fun setupTabs() {
        tabList.setOnClickListener { switchTab(TAB_LIST) }
        tabSettings.setOnClickListener { switchTab(TAB_SETTINGS) }
    }

    private fun switchTab(target: String) {
        val isList = target == TAB_LIST
        val inkPrimary = ContextCompat.getColor(this, R.color.porcelain_ink_primary)
        val inkSecondary = ContextCompat.getColor(this, R.color.porcelain_ink_secondary)

        if (isList) {
            tabList.setBackgroundResource(R.drawable.bg_porcelain_segment_thumb)
            tabSettings.background = null
            tvTabListTitle.setTextColor(inkPrimary)
            tvTabSettingsTitle.setTextColor(inkSecondary)
            panelList.visibility = View.VISIBLE
            panelSettings.visibility = View.GONE
        } else {
            tabList.background = null
            tabSettings.setBackgroundResource(R.drawable.bg_porcelain_segment_thumb)
            tvTabListTitle.setTextColor(inkSecondary)
            tvTabSettingsTitle.setTextColor(inkPrimary)
            listController.dismissTransientHint()
            panelList.visibility = View.GONE
            panelSettings.visibility = View.VISIBLE
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::listController.isInitialized) {
            outState.putString(KEY_PLAYBACK_AUDIO_ROUTE, listController.getCurrentAudioRouteName())
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        sectionsController.onRequestPermissionsResult(requestCode)
    }

    override fun onStart() {
        super.onStart()
        RecordingStateHolder.addListener(recordingStateListener)
    }

    override fun onResume() {
        super.onResume()
        wasRecordingActive = RecordingStateHolder.isRecordingNow()
        sectionsController.refreshAll()
        listController.refreshRecordingsList()
    }

    override fun onStop() {
        super.onStop()
        RecordingStateHolder.removeListener(recordingStateListener)
        listController.stopPlayback()
    }

    override fun onDestroy() {
        listController.onDestroy(isChangingConfigurations)
        sectionsController.onDestroy()
        ioExecutor.shutdownNow()
        super.onDestroy()
    }
}
