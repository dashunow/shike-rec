package com.shike.rec

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.core.widget.NestedScrollView
import androidx.recyclerview.widget.RecyclerView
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
    private lateinit var layoutListContentArea: FrameLayout
    private lateinit var rvRecordings: RecyclerView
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
        layoutListContentArea = findViewById(R.id.layoutListContentArea)
        rvRecordings = findViewById(R.id.rvRecordings)
        pillAudioRouteHint = findViewById(R.id.pillAudioRouteHint)
        panelSettings = findViewById(R.id.panelSettings)
        settingsContainer = findViewById(R.id.settingsContainer)

        btnBack.setOnClickListener { finish() }
        PorcelainFormatters.expandTouchTarget(btnBack, 48)
    }

    private data class InsetPadding(val left: Int, val top: Int, val right: Int, val bottom: Int)

    private data class ListInsetBase(
        val topBar: InsetPadding,
        val searchRow: InsetPadding,
        val dirRow: InsetPadding,
        val recycler: InsetPadding,
        val hintBottomMargin: Int
    )

    private fun View.capturePadding(): InsetPadding =
        InsetPadding(paddingStart, paddingTop, paddingEnd, paddingBottom)

    private fun applyEdgeToEdgeInsets() {
        val listBase = ListInsetBase(
            topBar = layoutTopBar.capturePadding(),
            searchRow = layoutListSearchRow.capturePadding(),
            dirRow = layoutListDirectoryRow.capturePadding(),
            recycler = rvRecordings.capturePadding(),
            hintBottomMargin = (pillAudioRouteHint.layoutParams as? ViewGroup.MarginLayoutParams)
                ?.bottomMargin ?: PorcelainFormatters.dpToPx(this, 18)
        )
        val settingsBase = settingsContainer.capturePadding()

        ViewCompat.setOnApplyWindowInsetsListener(settingsRoot) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            updateListInsets(bars, listBase)
            updateSettingsInsets(bars, settingsBase)
            insets
        }
    }

    private fun updateListInsets(bars: Insets, base: ListInsetBase) {
        layoutTopBar.updatePadding(
            left = base.topBar.left + bars.left,
            top = base.topBar.top + bars.top,
            right = base.topBar.right + bars.right,
            bottom = base.topBar.bottom
        )
        layoutListSearchRow.updatePadding(
            left = base.searchRow.left + bars.left,
            top = base.searchRow.top,
            right = base.searchRow.right + bars.right,
            bottom = base.searchRow.bottom
        )
        layoutListDirectoryRow.updatePadding(
            left = base.dirRow.left + bars.left,
            top = base.dirRow.top,
            right = base.dirRow.right + bars.right,
            bottom = base.dirRow.bottom
        )
        layoutListContentArea.updatePadding(left = bars.left, right = bars.right)
        rvRecordings.updatePadding(
            left = base.recycler.left,
            top = base.recycler.top,
            right = base.recycler.right,
            bottom = base.recycler.bottom + bars.bottom
        )
        (pillAudioRouteHint.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
            val targetBottom = base.hintBottomMargin + bars.bottom
            if (lp.bottomMargin != targetBottom) {
                lp.bottomMargin = targetBottom
                pillAudioRouteHint.layoutParams = lp
            }
        }
    }

    private fun updateSettingsInsets(bars: Insets, base: InsetPadding) {
        settingsContainer.updatePadding(
            left = base.left + bars.left,
            top = base.top,
            right = base.right + bars.right,
            bottom = base.bottom + bars.bottom
        )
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
        listController.onStart()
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
        listController.onStop()
    }

    override fun onDestroy() {
        listController.onDestroy(isChangingConfigurations)
        sectionsController.onDestroy()
        ioExecutor.shutdown()
        super.onDestroy()
    }
}
