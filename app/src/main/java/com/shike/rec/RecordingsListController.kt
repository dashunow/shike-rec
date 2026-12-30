package com.shike.rec

import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.os.Handler
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.EditText
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.SimpleItemAnimator
import java.util.concurrent.ExecutorService

/**
 * 录音列表控制器：协调搜索过滤、目录提示、RecyclerView 增量刷新、
 * 内联播放协调器、离线精修会话重连以及分享/改名/删除弹窗。
 */
internal class RecordingsListController(
    private val activity: Activity,
    private val mainHandler: Handler,
    private val ioExecutor: ExecutorService,
    private val tvTabListCount: TextView
) : OfflineEnhanceSessionManager.Listener {

    private lateinit var etSearchRecordings: EditText
    private lateinit var btnClearSearch: TextView
    private lateinit var btnRefreshList: ImageButton
    private lateinit var tvListDirectory: TextView
    private lateinit var tvEmptyRecordings: TextView
    private lateinit var rvRecordings: RecyclerView

    private lateinit var adapter: RecordingsAdapter
    private val routeBannerPresenter = RouteBannerPresenter(activity, mainHandler)

    private val playbackCoordinator = RecordingPlaybackCoordinator(
        activity = activity,
        mainHandler = mainHandler,
        onPlaybackUiChanged = { changedUri, previousUri ->
            syncHeaderRouteUi()
            if (::adapter.isInitialized) {
                adapter.notifyPlaybackChanged(changedUri, previousUri)
            }
        },
        onShowRouteBanner = { route, message ->
            routeBannerPresenter.showRouteHintBanner(route, message)
        }
    )

    private var allRowModels: List<RecordingRowModel> = emptyList()
    private var searchQuery: String = ""

    private var activeEnhanceHandle: PorcelainDialogs.EnhanceDialogHandle? = null
    private var activeRenameDialog: Dialog? = null
    private var activeConfirmDialog: Dialog? = null

    private fun syncHeaderRouteUi() {
        routeBannerPresenter.syncHeaderAudioRouteUi(
            route = playbackCoordinator.currentRoute,
            displayLabel = playbackCoordinator.currentRouteDisplayLabel,
            nextDisplayLabel = playbackCoordinator.nextRouteDisplayLabel
        )
    }

    fun bindViews(root: View) {
        etSearchRecordings = root.findViewById(R.id.etSearchRecordings)
        btnClearSearch = root.findViewById(R.id.btnClearSearch)
        btnRefreshList = root.findViewById(R.id.btnRefreshList)
        tvListDirectory = root.findViewById(R.id.tvListDirectory)
        tvEmptyRecordings = root.findViewById(R.id.tvEmptyRecordings)
        rvRecordings = root.findViewById(R.id.rvRecordings)
        routeBannerPresenter.bindViews(root)
    }

    fun setup() {
        adapter = RecordingsAdapter(
            getPlaybackState = { item -> playbackCoordinator.getUiStateFor(item) },
            getPreviewDurationMs = { item -> playbackCoordinator.getPreviewDurationMs(item) },
            onTogglePlayback = { item -> playbackCoordinator.togglePlayback(item) },
            onToggleAudioRoute = { playbackCoordinator.toggleAudioRoute() },
            onSeekCommit = { item, fraction -> playbackCoordinator.seekOrStartPlayback(item, fraction) },
            onEnhance = { item -> startOfflineEnhance(item) },
            onShare = { item -> shareRecording(item) },
            onRename = { item -> showRenameRecordingDialog(item) },
            onDelete = { item -> showDeleteRecordingDialog(item) }
        )
        rvRecordings.layoutManager = LinearLayoutManager(activity)
        (rvRecordings.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
        rvRecordings.adapter = adapter

        etSearchRecordings.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString()?.trim().orEmpty()
                btnClearSearch.visibility = if (searchQuery.isEmpty()) View.GONE else View.VISIBLE
                applyFilterAndSubmit()
            }
        })

        btnClearSearch.setOnClickListener { etSearchRecordings.setText("") }
        btnRefreshList.setOnClickListener { refreshRecordingsList() }
        routeBannerPresenter.setupClick { playbackCoordinator.toggleAudioRoute() }

        PorcelainFormatters.expandTouchTarget(btnClearSearch, 48)
        PorcelainFormatters.expandTouchTarget(btnRefreshList, 48)
        syncHeaderRouteUi()
        OfflineEnhanceSessionManager.attach(this)
    }

    fun getCurrentAudioRouteName(): String = playbackCoordinator.getCurrentAudioRouteName()

    fun restoreAudioRoute(routeName: String?) {
        playbackCoordinator.restoreAudioRoute(routeName)
        syncHeaderRouteUi()
    }

    fun onStart() {
        playbackCoordinator.onStart()
        syncHeaderRouteUi()
    }

    fun onStop() {
        playbackCoordinator.onStop()
    }

    fun dismissTransientHint() = routeBannerPresenter.dismissTransientHint()

    fun stopPlayback() = playbackCoordinator.stopPlayback()

    fun refreshRecordingsList() {
        tvListDirectory.text = PorcelainFormatters.conciseStoragePath(
            RecordingStorage.getDisplayStoragePath(activity)
        )
        ioExecutor.execute {
            val items = RecordingStorage.listRecordings(activity)
            val models = RecordingsRowMapper.mapItems(items)
            mainHandler.post {
                if (activity.isFinishing || activity.isDestroyed) return@post
                allRowModels = models
                tvTabListCount.text = models.size.toString()
                applyFilterAndSubmit()
            }
        }
    }

    private fun applyFilterAndSubmit() {
        val filtered = RecordingsRowMapper.filterRows(allRowModels, searchQuery)
        if (filtered.isEmpty()) {
            tvEmptyRecordings.visibility = View.VISIBLE
            tvEmptyRecordings.text = if (allRowModels.isEmpty()) "暂无记录" else "无匹配记录"
            rvRecordings.visibility = View.GONE
        } else {
            tvEmptyRecordings.visibility = View.GONE
            rvRecordings.visibility = View.VISIBLE
        }
        adapter.submitList(filtered)
    }

    private fun startOfflineEnhance(item: RecordingItem) {
        if (OfflineEnhanceSessionManager.isRunning || activeEnhanceHandle?.dialog?.isShowing == true) {
            return
        }
        if (playbackCoordinator.activeUri == item.uri) {
            playbackCoordinator.stopPlayback()
        }
        OfflineEnhanceSessionManager.start(activity, item, attenuationLimitDb = 50f)
    }

    override fun onBindActiveDialog(
        displayName: String,
        targetExt: String,
        percent: Int,
        stageLabel: String,
        isCancelled: Boolean
    ) {
        dismissActiveEnhanceDialog()
        val handle = PorcelainDialogs.showEnhanceProgressDialog(
            context = activity,
            displayName = displayName,
            targetExt = targetExt
        ) {
            OfflineEnhanceSessionManager.requestCancel()
        }
        if (isCancelled) handle.markCancelling() else handle.updateProgress(percent, stageLabel)
        activeEnhanceHandle = handle
    }

    override fun onShowDeferredToast(message: String) {
        if (activity.isFinishing || activity.isDestroyed) return
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
    }

    override fun onEnhanceProgress(percent: Int, stageLabel: String) {
        if (activity.isFinishing || activity.isDestroyed) return
        activeEnhanceHandle?.updateProgress(percent, stageLabel)
    }

    override fun onEnhanceFinished(
        successName: String?,
        errorMsg: String?,
        isCancelMessage: Boolean
    ) {
        dismissActiveEnhanceDialog()
        if (activity.isFinishing || activity.isDestroyed) return
        if (successName != null) {
            Toast.makeText(activity, "已保存：$successName", Toast.LENGTH_SHORT).show()
            refreshRecordingsList()
        } else if (!errorMsg.isNullOrBlank()) {
            Toast.makeText(activity, errorMsg, Toast.LENGTH_SHORT).show()
            if (isCancelMessage) refreshRecordingsList()
        }
    }

    private fun dismissActiveEnhanceDialog() {
        runCatching { activeEnhanceHandle?.dialog?.dismiss() }
        activeEnhanceHandle = null
    }

    private fun shareRecording(item: RecordingItem) {
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = item.mimeType.ifBlank { "audio/*" }
            putExtra(Intent.EXTRA_STREAM, item.uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        PorcelainFormatters.startActivitySafely(
            activity,
            Intent.createChooser(shareIntent, item.displayName),
            "未找到可用的分享应用"
        )
    }

    private fun showRenameRecordingDialog(item: RecordingItem) {
        dismissRenameDialog()
        activeRenameDialog = PorcelainDialogs.showRenameDialog(
            context = activity,
            currentDisplayName = item.displayName
        ) { newBaseName ->
            if (playbackCoordinator.activeUri == item.uri) playbackCoordinator.stopPlayback()
            ioExecutor.execute {
                val ok = RecordingStorage.renameRecording(activity, item, newBaseName)
                mainHandler.post {
                    if (activity.isFinishing || activity.isDestroyed) return@post
                    if (!ok) Toast.makeText(activity, "重命名失败", Toast.LENGTH_SHORT).show()
                    refreshRecordingsList()
                }
            }
        }
    }

    private fun showDeleteRecordingDialog(item: RecordingItem) {
        dismissConfirmDialog()
        activeConfirmDialog = PorcelainDialogs.showConfirmDialog(
            context = activity,
            title = "删除记录？",
            message = "永久删除 ${item.displayName}",
            confirmText = "删除",
            isDanger = true
        ) {
            if (playbackCoordinator.activeUri == item.uri) playbackCoordinator.stopPlayback()
            ioExecutor.execute {
                val ok = RecordingStorage.deleteRecording(activity, item)
                mainHandler.post {
                    if (activity.isFinishing || activity.isDestroyed) return@post
                    if (!ok) Toast.makeText(activity, "删除失败", Toast.LENGTH_SHORT).show()
                    refreshRecordingsList()
                }
            }
        }
    }

    private fun dismissRenameDialog() {
        runCatching { activeRenameDialog?.dismiss() }
        activeRenameDialog = null
    }

    private fun dismissConfirmDialog() {
        runCatching { activeConfirmDialog?.dismiss() }
        activeConfirmDialog = null
    }

    fun onDestroy(isChangingConfigurations: Boolean) {
        OfflineEnhanceSessionManager.detach(this)
        if (!isChangingConfigurations) {
            OfflineEnhanceSessionManager.cancelAndClear()
        }
        dismissTransientHint()
        dismissActiveEnhanceDialog()
        dismissRenameDialog()
        dismissConfirmDialog()
        playbackCoordinator.onStop()
    }
}
