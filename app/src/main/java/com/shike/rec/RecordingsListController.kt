package com.shike.rec

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Handler
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.widget.ImageViewCompat
import java.lang.ref.WeakReference
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService

/**
 * 录音列表控制器：负责搜索过滤、目录路径提示、内联播放/暂停/异步准备与无打断拖拽进度、
 * 离线 AI 精修弹窗（支持配置变更后自动重连）、分享、重命名与删除。
 */
internal class RecordingsListController(
    private val activity: Activity,
    private val mainHandler: Handler,
    private val ioExecutor: ExecutorService,
    private val tvTabListCount: TextView
) {

    private data class ActiveRowBinding(
        val item: RecordingItem,
        val waveBar: LinearLayout,
        val btnPlayPause: TextView,
        val waveView: PorcelainMiniWaveView,
        val tvTime: TextView,
        val btnAudioRoute: ImageButton,
        val baseDurationText: String
    )

    private object ActiveEnhanceSession {
        var displayName: String = ""
        var targetExt: String = "m4a"
        var lastPercent: Int = 0
        var lastStage: String = ""
        var cancelToken: OfflineDeepFilterEnhancer.CancelToken? = null
        var isRunning: Boolean = false
        private var pendingToastMessage: String? = null
        private var controllerRef: WeakReference<RecordingsListController>? = null

        fun attach(controller: RecordingsListController) {
            controllerRef = WeakReference(controller)
            if (isRunning) {
                controller.bindActiveEnhanceDialog(displayName, targetExt, lastPercent, lastStage)
            } else {
                val pending = pendingToastMessage
                if (!pending.isNullOrBlank()) {
                    pendingToastMessage = null
                    Toast.makeText(controller.activity, pending, Toast.LENGTH_SHORT).show()
                }
            }
        }

        fun detach() {
            controllerRef = null
        }

        fun cancelAndClear() {
            cancelToken?.cancel()
            isRunning = false
            cancelToken = null
            pendingToastMessage = null
            controllerRef = null
        }

        fun dispatchProgress(percent: Int, stageLabel: String) {
            lastPercent = percent
            if (stageLabel.isNotBlank()) {
                lastStage = stageLabel
            }
            val ctrl = controllerRef?.get() ?: return
            if (cancelToken?.isCancelled == true) return
            ctrl.onEnhanceProgress(percent, stageLabel)
        }

        fun dispatchSuccess(outputDisplayName: String) {
            isRunning = false
            cancelToken = null
            val ctrl = controllerRef?.get()
            if (ctrl != null) {
                ctrl.onEnhanceFinished(successName = outputDisplayName, errorMsg = null)
            } else {
                pendingToastMessage = "已保存：$outputDisplayName"
            }
        }

        fun dispatchError(message: String) {
            val wasCancelled = cancelToken?.isCancelled == true
            isRunning = false
            cancelToken = null
            val msg = if (wasCancelled) "已取消精修" else "精修失败：$message"
            val ctrl = controllerRef?.get()
            if (ctrl != null) {
                ctrl.onEnhanceFinished(successName = null, errorMsg = msg, isCancelMessage = wasCancelled)
            } else if (!wasCancelled) {
                pendingToastMessage = msg
            }
        }
    }

    private lateinit var etSearchRecordings: EditText
    private lateinit var btnClearSearch: TextView
    private lateinit var btnRefreshList: ImageButton
    private lateinit var tvListDirectory: TextView
    private lateinit var btnListAudioRoute: LinearLayout
    private lateinit var ivListAudioRouteIcon: ImageView
    private lateinit var tvListAudioRouteLabel: TextView
    private lateinit var pillAudioRouteHint: LinearLayout
    private lateinit var ivAudioRouteHintIcon: ImageView
    private lateinit var tvAudioRouteHintText: TextView
    private lateinit var tvEmptyRecordings: TextView
    private lateinit var layoutRecordingsContainer: LinearLayout

    private val listDateFormat = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
    private val audioManager = activity.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val audioRouter = PlaybackAudioRouter(activity, audioManager)
    private var audioFocusRequest: AudioFocusRequest? = null
    private var audioFocusRoute: PlaybackAudioRoute? = null

    private var allRecordings: List<RecordingItem> = emptyList()
    private var searchQuery: String = ""

    private var mediaPlayer: MediaPlayer? = null
    private var playingUri: Uri? = null
    private var playingItem: RecordingItem? = null
    private var isPlayerPrepared: Boolean = false
    private var playerPreparedRoute: PlaybackAudioRoute? = null
    private var pendingSeekFraction: Float? = null
    private var pendingSeekMs: Int? = null
    private var pendingAutoStart: Boolean = true
    private var activeRowBindings: List<ActiveRowBinding> = emptyList()

    private var activeEnhanceHandle: PorcelainDialogs.EnhanceDialogHandle? = null
    private var activeRenameDialog: Dialog? = null
    private var activeConfirmDialog: Dialog? = null

    private val hideRouteHintRunnable = Runnable { hideRouteHintBanner() }

    private val playbackProgressTicker = object : Runnable {
        override fun run() {
            val player = mediaPlayer
            val activeUri = playingUri
            if (player == null || activeUri == null || !isPlayerPrepared) return
            val isPlayingNow = runCatching { player.isPlaying }.getOrDefault(false)
            if (!isPlayingNow) return

            val posMs = runCatching { player.currentPosition.toLong() }.getOrDefault(0L)
            val durMs = runCatching { player.duration.toLong() }.getOrDefault(0L)
            activeRowBindings.firstOrNull { it.item.uri == activeUri }?.let { binding ->
                val effectiveDur = if (durMs > 0L) durMs else binding.item.durationMs
                val fraction = if (effectiveDur > 0L) {
                    (posMs.toFloat() / effectiveDur.toFloat()).coerceIn(0f, 1f)
                } else {
                    0f
                }
                binding.waveView.setProgress(fraction)
                val durText = if (effectiveDur > 0L) {
                    PorcelainFormatters.formatShortDuration(effectiveDur)
                } else {
                    "--:--"
                }
                binding.tvTime.text = "${PorcelainFormatters.formatShortDuration(posMs)} / $durText"
            }
            mainHandler.postDelayed(this, 180L)
        }
    }

    fun bindViews(root: View) {
        etSearchRecordings = root.findViewById(R.id.etSearchRecordings)
        btnClearSearch = root.findViewById(R.id.btnClearSearch)
        btnRefreshList = root.findViewById(R.id.btnRefreshList)
        tvListDirectory = root.findViewById(R.id.tvListDirectory)
        btnListAudioRoute = root.findViewById(R.id.btnListAudioRoute)
        ivListAudioRouteIcon = root.findViewById(R.id.ivListAudioRouteIcon)
        tvListAudioRouteLabel = root.findViewById(R.id.tvListAudioRouteLabel)
        pillAudioRouteHint = root.findViewById(R.id.pillAudioRouteHint)
        ivAudioRouteHintIcon = root.findViewById(R.id.ivAudioRouteHintIcon)
        tvAudioRouteHintText = root.findViewById(R.id.tvAudioRouteHintText)
        tvEmptyRecordings = root.findViewById(R.id.tvEmptyRecordings)
        layoutRecordingsContainer = root.findViewById(R.id.layoutRecordingsContainer)
    }

    fun setup() {
        etSearchRecordings.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString()?.trim().orEmpty()
                btnClearSearch.visibility = if (searchQuery.isEmpty()) View.GONE else View.VISIBLE
                renderFilteredRecordings()
            }
        })

        btnClearSearch.setOnClickListener {
            etSearchRecordings.setText("")
        }
        btnRefreshList.setOnClickListener {
            refreshRecordingsList()
        }
        btnListAudioRoute.setOnClickListener {
            toggleAudioRoute()
        }

        PorcelainFormatters.expandTouchTarget(btnClearSearch, 48)
        PorcelainFormatters.expandTouchTarget(btnRefreshList, 48)
        PorcelainFormatters.expandTouchTarget(btnListAudioRoute, 48)
        syncHeaderAudioRouteUi()
        ActiveEnhanceSession.attach(this)
    }

    fun getCurrentAudioRouteName(): String = audioRouter.currentRoute.name

    fun restoreAudioRoute(routeName: String?) {
        audioRouter.restoreRoute(routeName)
        syncHeaderAudioRouteUi()
        updateAllRowPlaybackStates()
    }

    fun dismissTransientHint() {
        mainHandler.removeCallbacks(hideRouteHintRunnable)
        pillAudioRouteHint.animate().cancel()
        pillAudioRouteHint.visibility = View.GONE
    }

    fun refreshRecordingsList() {
        tvListDirectory.text = PorcelainFormatters.conciseStoragePath(
            RecordingStorage.getDisplayStoragePath(activity)
        )
        ioExecutor.execute {
            val items = RecordingStorage.listRecordings(activity)
            mainHandler.post {
                if (activity.isFinishing || activity.isDestroyed) return@post
                allRecordings = items
                tvTabListCount.text = items.size.toString()
                renderFilteredRecordings()
            }
        }
    }

    private fun renderFilteredRecordings() {
        val query = searchQuery.lowercase(Locale.getDefault())
        val filtered = if (query.isEmpty()) {
            allRecordings
        } else {
            allRecordings.filter { item ->
                val timeStr = listDateFormat.format(Date(item.dateAddedSec * 1000L))
                item.displayName.lowercase(Locale.getDefault()).contains(query) ||
                    timeStr.contains(query)
            }
        }

        layoutRecordingsContainer.removeAllViews()
        activeRowBindings = emptyList()

        if (filtered.isEmpty()) {
            tvEmptyRecordings.visibility = View.VISIBLE
            tvEmptyRecordings.text = if (allRecordings.isEmpty()) "暂无记录" else "无匹配记录"
            return
        }

        tvEmptyRecordings.visibility = View.GONE
        val inflater = LayoutInflater.from(activity)
        val bindings = ArrayList<ActiveRowBinding>(filtered.size)

        filtered.forEach { item ->
            val row = inflater.inflate(R.layout.item_recording, layoutRecordingsContainer, false)
            val tvName = row.findViewById<TextView>(R.id.tvItemName)
            val tvBadge = row.findViewById<TextView>(R.id.tvItemFormatBadge)
            val tvMeta = row.findViewById<TextView>(R.id.tvItemMeta)
            val waveBar = row.findViewById<LinearLayout>(R.id.layoutInlineWaveBar)
            val btnPlayPause = row.findViewById<TextView>(R.id.btnInlinePlayPause)
            val waveView = row.findViewById<PorcelainMiniWaveView>(R.id.miniWaveView)
            val tvInlineTime = row.findViewById<TextView>(R.id.tvInlineTime)
            val btnAudioRoute = row.findViewById<ImageButton>(R.id.btnInlineAudioRoute)
            val btnEnhance = row.findViewById<TextView>(R.id.btnItemEnhance)
            val btnShare = row.findViewById<TextView>(R.id.btnItemShare)
            val btnRename = row.findViewById<TextView>(R.id.btnItemRename)
            val btnDelete = row.findViewById<ImageButton>(R.id.btnItemDelete)

            tvName.text = item.displayName

            val format = RecordingStorage.inferFormat(item.displayName, item.mimeType)
            val isRefined = item.displayName.contains("_精修")
            val shortExt = MainActivity.conciseFormatLabel(format)
            if (isRefined) {
                tvBadge.text = "精修 · $shortExt"
                tvBadge.setBackgroundResource(R.drawable.bg_porcelain_pill_active)
                tvBadge.setTextColor(activity.getColor(R.color.porcelain_vermilion))
            } else {
                tvBadge.text = shortExt
                tvBadge.setBackgroundResource(R.drawable.bg_porcelain_recessed)
                tvBadge.setTextColor(activity.getColor(R.color.porcelain_ink_secondary))
            }

            val timeText = listDateFormat.format(Date(item.dateAddedSec * 1000L))
            val durText = if (item.durationMs > 0L) {
                PorcelainFormatters.formatShortDuration(item.durationMs)
            } else {
                "--:--"
            }
            val sizeText = PorcelainFormatters.formatConciseSize(item.sizeBytes)
            tvMeta.text = "$timeText · $durText · $sizeText"

            waveView.setSeedName(item.displayName)
            val binding = ActiveRowBinding(
                item = item,
                waveBar = waveBar,
                btnPlayPause = btnPlayPause,
                waveView = waveView,
                tvTime = tvInlineTime,
                btnAudioRoute = btnAudioRoute,
                baseDurationText = durText
            )
            applyBindingPlaybackState(binding)

            btnPlayPause.setOnClickListener { togglePlayback(item) }
            btnAudioRoute.setOnClickListener { toggleAudioRoute() }
            waveView.onSeekPreview = { fraction ->
                previewScrubPosition(item, fraction)
            }
            waveView.onSeekCommit = { fraction ->
                seekOrStartPlayback(item, fraction)
            }

            btnEnhance.setOnClickListener { startOfflineEnhance(item) }
            btnShare.setOnClickListener { shareRecording(item) }
            btnRename.setOnClickListener { showRenameRecordingDialog(item) }
            btnDelete.setOnClickListener { showDeleteRecordingDialog(item) }

            PorcelainFormatters.expandTouchTarget(btnPlayPause, 44)
            PorcelainFormatters.expandTouchTarget(btnAudioRoute, 44)
            bindings.add(binding)
            layoutRecordingsContainer.addView(row)
        }

        activeRowBindings = bindings
    }

    private fun applyBindingPlaybackState(binding: ActiveRowBinding) {
        val player = mediaPlayer
        val isActiveRow = playingUri == binding.item.uri && player != null
        val padStart = PorcelainFormatters.dpToPx(activity, 6)
        val padEnd = PorcelainFormatters.dpToPx(activity, if (isActiveRow) 6 else 10)
        binding.waveBar.setPaddingRelative(
            padStart,
            binding.waveBar.paddingTop,
            padEnd,
            binding.waveBar.paddingBottom
        )

        if (!isActiveRow) {
            binding.btnPlayPause.text = "▶"
            binding.btnPlayPause.contentDescription = "播放"
            binding.waveView.setProgress(0f)
            binding.tvTime.text = "00:00 / ${binding.baseDurationText}"
            binding.btnAudioRoute.visibility = View.GONE
            return
        }

        binding.btnAudioRoute.visibility = View.VISIBLE
        applyAudioRouteButtonStyle(binding.btnAudioRoute, audioRouter.currentRoute)

        val isPlayingNow = isPlayerPrepared && runCatching { player!!.isPlaying }.getOrDefault(false)
        val showPauseIcon = isPlayingNow || (!isPlayerPrepared && pendingAutoStart)
        binding.btnPlayPause.text = if (showPauseIcon) "❚❚" else "▶"
        binding.btnPlayPause.contentDescription = if (showPauseIcon) "暂停" else "播放"

        if (!isPlayerPrepared) {
            val targetMs = pendingSeekMs
            if (targetMs != null) {
                val totalDur = binding.item.durationMs.coerceAtLeast(targetMs.toLong())
                val clampedMs = targetMs.toLong().coerceIn(0L, totalDur.coerceAtLeast(1L))
                val frac = if (totalDur > 0L) (clampedMs.toFloat() / totalDur.toFloat()).coerceIn(0f, 1f) else 0f
                binding.waveView.setProgress(frac)
                binding.tvTime.text = "${PorcelainFormatters.formatShortDuration(clampedMs)} / ${binding.baseDurationText}"
            } else {
                val previewFrac = (pendingSeekFraction ?: 0f).coerceIn(0f, 1f)
                val previewMs = (binding.item.durationMs * previewFrac).toLong()
                binding.waveView.setProgress(previewFrac)
                binding.tvTime.text = "${PorcelainFormatters.formatShortDuration(previewMs)} / ${binding.baseDurationText}"
            }
            return
        }

        val posMs = runCatching { player!!.currentPosition.toLong() }.getOrDefault(0L)
        val playerDur = runCatching { player!!.duration.toLong() }.getOrDefault(0L)
        val totalDur = if (playerDur > 0L) playerDur else binding.item.durationMs
        val progress = if (totalDur > 0L) {
            (posMs.toFloat() / totalDur.toFloat()).coerceIn(0f, 1f)
        } else {
            0f
        }
        val totalLabel = if (totalDur > 0L) PorcelainFormatters.formatShortDuration(totalDur) else "--:--"
        binding.waveView.setProgress(progress)
        binding.tvTime.text = "${PorcelainFormatters.formatShortDuration(posMs)} / $totalLabel"
    }

    private fun updateAllRowPlaybackStates() {
        activeRowBindings.forEach { applyBindingPlaybackState(it) }
    }

    private fun syncHeaderAudioRouteUi() {
        val route = audioRouter.currentRoute
        val isEarpiece = route == PlaybackAudioRoute.EARPIECE
        btnListAudioRoute.setBackgroundResource(
            if (isEarpiece) R.drawable.bg_porcelain_pill_active else R.drawable.bg_porcelain_pill
        )
        ivListAudioRouteIcon.setImageResource(
            if (isEarpiece) R.drawable.ic_route_earpiece else R.drawable.ic_route_speaker
        )
        val tintColor = ContextCompat.getColor(
            activity,
            if (isEarpiece) R.color.porcelain_vermilion else R.color.porcelain_ink_secondary
        )
        ImageViewCompat.setImageTintList(ivListAudioRouteIcon, ColorStateList.valueOf(tintColor))
        tvListAudioRouteLabel.text = route.shortLabel
        tvListAudioRouteLabel.setTextColor(tintColor)
        btnListAudioRoute.contentDescription = if (isEarpiece) {
            "当前听筒播放，点击切换为扬声器"
        } else {
            "当前扬声器播放，点击切换为听筒"
        }
    }

    private fun applyAudioRouteButtonStyle(button: ImageButton, route: PlaybackAudioRoute) {
        val isEarpiece = route == PlaybackAudioRoute.EARPIECE
        button.setBackgroundResource(
            if (isEarpiece) R.drawable.bg_porcelain_pill_active else R.drawable.bg_porcelain_pill
        )
        button.setImageResource(
            if (isEarpiece) R.drawable.ic_route_earpiece else R.drawable.ic_route_speaker
        )
        val tintColor = ContextCompat.getColor(
            activity,
            if (isEarpiece) R.color.porcelain_vermilion else R.color.porcelain_ink_secondary
        )
        ImageViewCompat.setImageTintList(button, ColorStateList.valueOf(tintColor))
        button.contentDescription = if (isEarpiece) {
            "当前听筒播放，点击切换为扬声器"
        } else {
            "当前扬声器播放，点击切换为听筒"
        }
    }

    private fun showRouteHintBanner(route: PlaybackAudioRoute, message: String) {
        mainHandler.removeCallbacks(hideRouteHintRunnable)
        pillAudioRouteHint.animate().cancel()

        ivAudioRouteHintIcon.setImageResource(
            if (route == PlaybackAudioRoute.EARPIECE) R.drawable.ic_route_earpiece else R.drawable.ic_route_speaker
        )
        val onDarkColor = ContextCompat.getColor(activity, R.color.porcelain_on_dark_btn)
        ImageViewCompat.setImageTintList(ivAudioRouteHintIcon, ColorStateList.valueOf(onDarkColor))
        tvAudioRouteHintText.text = message

        if (pillAudioRouteHint.visibility != View.VISIBLE) {
            pillAudioRouteHint.alpha = 0f
            pillAudioRouteHint.translationY = PorcelainFormatters.dpToPx(activity, 8).toFloat()
            pillAudioRouteHint.visibility = View.VISIBLE
        }
        pillAudioRouteHint.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(160L)
            .setListener(null)
            .start()
        pillAudioRouteHint.announceForAccessibility(message)
        mainHandler.postDelayed(hideRouteHintRunnable, 1800L)
    }

    private fun hideRouteHintBanner() {
        if (pillAudioRouteHint.visibility != View.VISIBLE) return
        pillAudioRouteHint.animate().cancel()
        pillAudioRouteHint.animate()
            .alpha(0f)
            .translationY(PorcelainFormatters.dpToPx(activity, 6).toFloat())
            .setDuration(180L)
            .withEndAction {
                pillAudioRouteHint.visibility = View.GONE
            }
            .start()
    }

    private fun toggleAudioRoute() {
        val result = audioRouter.toggleRoute()
        syncHeaderAudioRouteUi()
        updateAllRowPlaybackStates()
        showRouteHintBanner(result.route, result.message)
        if (!result.changed) return

        val player = mediaPlayer
        val item = playingItem
        if (item != null && player != null) {
            if (!isPlayerPrepared) {
                startItemPlayback(
                    item = item,
                    initialSeekFraction = pendingSeekFraction,
                    initialSeekMs = pendingSeekMs,
                    autoStart = pendingAutoStart
                )
            } else if (runCatching { player.isPlaying }.getOrDefault(false)) {
                val posMs = runCatching { player.currentPosition }.getOrDefault(0).coerceAtLeast(0)
                startItemPlayback(
                    item = item,
                    initialSeekFraction = null,
                    initialSeekMs = posMs,
                    autoStart = true
                )
            }
        }
    }

    private fun togglePlayback(item: RecordingItem) {
        val player = mediaPlayer
        if (playingUri == item.uri && player != null) {
            if (!isPlayerPrepared) {
                stopPlayback()
                updateAllRowPlaybackStates()
                return
            }
            val isPlayingNow = runCatching { player.isPlaying }.getOrDefault(false)
            if (isPlayingNow) {
                mainHandler.removeCallbacks(playbackProgressTicker)
                runCatching { player.pause() }
                abandonAudioFocus()
                audioRouter.releasePlaybackRoute(player)
                updateAllRowPlaybackStates()
            } else if (playerPreparedRoute != audioRouter.currentRoute) {
                val posMs = runCatching { player.currentPosition }.getOrDefault(0).coerceAtLeast(0)
                startItemPlayback(
                    item = item,
                    initialSeekFraction = null,
                    initialSeekMs = posMs,
                    autoStart = true
                )
            } else {
                requestPlaybackAudioFocus(audioRouter.currentRoute)
                audioRouter.activateForPlayback(player)
                runCatching { player.start() }.onSuccess {
                    mainHandler.removeCallbacks(playbackProgressTicker)
                    mainHandler.post(playbackProgressTicker)
                }.onFailure {
                    stopPlayback()
                    Toast.makeText(activity, "继续播放失败", Toast.LENGTH_SHORT).show()
                }
                updateAllRowPlaybackStates()
            }
            return
        }
        startItemPlayback(item, initialSeekFraction = null, initialSeekMs = null, autoStart = true)
    }

    private fun previewScrubPosition(item: RecordingItem, fraction: Float) {
        val clamped = fraction.coerceIn(0f, 1f)
        val binding = activeRowBindings.firstOrNull { it.item.uri == item.uri } ?: return
        val playerDur = if (playingUri == item.uri && isPlayerPrepared) {
            runCatching { mediaPlayer?.duration?.toLong() ?: 0L }.getOrDefault(0L)
        } else {
            0L
        }
        val totalDur = if (playerDur > 0L) playerDur else item.durationMs
        if (totalDur > 0L) {
            val targetMs = (totalDur * clamped).toLong().coerceIn(0L, totalDur)
            binding.tvTime.text =
                "${PorcelainFormatters.formatShortDuration(targetMs)} / ${PorcelainFormatters.formatShortDuration(totalDur)}"
        }
    }

    private fun seekOrStartPlayback(item: RecordingItem, fraction: Float) {
        val clamped = fraction.coerceIn(0f, 1f)
        val player = mediaPlayer
        if (playingUri == item.uri && player != null) {
            if (!isPlayerPrepared) {
                pendingSeekFraction = clamped
                pendingSeekMs = null
                return
            }
            val dur = runCatching { player.duration }.getOrDefault(0)
            val targetMs = if (dur > 0) (dur * clamped).toInt().coerceIn(0, dur) else 0
            if (runCatching { !player.isPlaying }.getOrDefault(false)) {
                if (playerPreparedRoute != audioRouter.currentRoute) {
                    startItemPlayback(
                        item = item,
                        initialSeekFraction = null,
                        initialSeekMs = targetMs,
                        autoStart = true
                    )
                    return
                }
                if (dur > 0) {
                    seekPlayerSafely(player, targetMs)
                    activeRowBindings.firstOrNull { it.item.uri == item.uri }?.let { b ->
                        b.tvTime.text =
                            "${PorcelainFormatters.formatShortDuration(targetMs.toLong())} / ${PorcelainFormatters.formatShortDuration(dur.toLong())}"
                    }
                }
                requestPlaybackAudioFocus(audioRouter.currentRoute)
                audioRouter.activateForPlayback(player)
                runCatching { player.start() }
                mainHandler.removeCallbacks(playbackProgressTicker)
                mainHandler.post(playbackProgressTicker)
                updateAllRowPlaybackStates()
            } else if (dur > 0) {
                seekPlayerSafely(player, targetMs)
                activeRowBindings.firstOrNull { it.item.uri == item.uri }?.let { b ->
                    b.tvTime.text =
                        "${PorcelainFormatters.formatShortDuration(targetMs.toLong())} / ${PorcelainFormatters.formatShortDuration(dur.toLong())}"
                }
            }
        } else {
            startItemPlayback(item, initialSeekFraction = clamped, initialSeekMs = null, autoStart = true)
        }
    }

    private fun seekPlayerSafely(player: MediaPlayer, targetMs: Int) {
        val clampedMs = targetMs.coerceAtLeast(0)
        runCatching {
            player.seekTo(clampedMs.toLong(), MediaPlayer.SEEK_CLOSEST_SYNC)
        }.onFailure {
            runCatching { player.seekTo(clampedMs) }
        }
    }

    private fun startItemPlayback(
        item: RecordingItem,
        initialSeekFraction: Float?,
        initialSeekMs: Int? = null,
        autoStart: Boolean = true
    ) {
        mainHandler.removeCallbacks(playbackProgressTicker)
        releasePlayerOnly(mediaPlayer)

        val route = audioRouter.currentRoute
        val player = MediaPlayer()
        mediaPlayer = player
        playingUri = item.uri
        playingItem = item
        isPlayerPrepared = false
        playerPreparedRoute = route
        pendingSeekFraction = initialSeekFraction
        pendingSeekMs = initialSeekMs
        pendingAutoStart = autoStart

        if (autoStart) {
            requestPlaybackAudioFocus(route)
            audioRouter.activateForPlayback(player)
        }
        updateAllRowPlaybackStates()

        try {
            player.setAudioAttributes(audioRouter.buildAudioAttributes(route))
            player.setDataSource(activity, item.uri)
            player.setOnPreparedListener { preparedPlayer ->
                if (mediaPlayer !== preparedPlayer || activity.isFinishing || activity.isDestroyed) {
                    runCatching { preparedPlayer.release() }
                    return@setOnPreparedListener
                }
                isPlayerPrepared = true
                val targetMs = pendingSeekMs
                val targetFraction = pendingSeekFraction
                pendingSeekMs = null
                pendingSeekFraction = null
                if (preparedPlayer.duration > 0) {
                    if (targetMs != null) {
                        seekPlayerSafely(preparedPlayer, targetMs.coerceIn(0, preparedPlayer.duration))
                    } else if (targetFraction != null) {
                        val fracMs = (preparedPlayer.duration * targetFraction)
                            .toInt()
                            .coerceIn(0, preparedPlayer.duration)
                        seekPlayerSafely(preparedPlayer, fracMs)
                    }
                }
                if (pendingAutoStart) {
                    audioRouter.activateForPlayback(preparedPlayer)
                    runCatching { preparedPlayer.start() }.onSuccess {
                        updateAllRowPlaybackStates()
                        mainHandler.removeCallbacks(playbackProgressTicker)
                        mainHandler.post(playbackProgressTicker)
                    }.onFailure {
                        stopPlayback()
                        Toast.makeText(activity, "播放失败", Toast.LENGTH_SHORT).show()
                        updateAllRowPlaybackStates()
                    }
                } else {
                    updateAllRowPlaybackStates()
                }
            }
            player.setOnCompletionListener {
                stopPlayback()
                updateAllRowPlaybackStates()
            }
            player.setOnErrorListener { _, _, _ ->
                stopPlayback()
                Toast.makeText(activity, "播放失败", Toast.LENGTH_SHORT).show()
                updateAllRowPlaybackStates()
                true
            }
            player.prepareAsync()
        } catch (_: Exception) {
            stopPlayback()
            updateAllRowPlaybackStates()
            Toast.makeText(activity, "无法播放该文件", Toast.LENGTH_SHORT).show()
        }
    }

    private fun releasePlayerOnly(player: MediaPlayer?) {
        if (player != null) {
            runCatching {
                if (player.isPlaying) player.stop()
            }
            runCatching { player.release() }
        }
    }

    private fun requestPlaybackAudioFocus(route: PlaybackAudioRoute) {
        val am = audioManager ?: return
        val existingReq = audioFocusRequest
        if (existingReq != null && audioFocusRoute != route) {
            runCatching { am.abandonAudioFocusRequest(existingReq) }
            audioFocusRequest = null
        }
        val req = audioFocusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(audioRouter.buildAudioAttributes(route))
            .setOnAudioFocusChangeListener { focusChange ->
                if (focusChange == AudioManager.AUDIOFOCUS_LOSS ||
                    focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
                ) {
                    mainHandler.post {
                        val player = mediaPlayer
                        if (player != null && isPlayerPrepared && runCatching { player.isPlaying }.getOrDefault(false)) {
                            mainHandler.removeCallbacks(playbackProgressTicker)
                            runCatching { player.pause() }
                            audioRouter.releasePlaybackRoute(player)
                            updateAllRowPlaybackStates()
                        }
                    }
                }
            }
            .build()
            .also {
                audioFocusRequest = it
                audioFocusRoute = route
            }
        runCatching { am.requestAudioFocus(req) }
    }

    private fun abandonAudioFocus() {
        val am = audioManager ?: return
        audioFocusRequest?.let { req ->
            runCatching { am.abandonAudioFocusRequest(req) }
        }
    }

    fun stopPlayback() {
        mainHandler.removeCallbacks(playbackProgressTicker)
        val player = mediaPlayer
        mediaPlayer = null
        playingUri = null
        playingItem = null
        isPlayerPrepared = false
        playerPreparedRoute = null
        pendingSeekFraction = null
        pendingSeekMs = null
        pendingAutoStart = true
        releasePlayerOnly(player)
        abandonAudioFocus()
        audioRouter.releasePlaybackRoute(null)
    }

    private fun startOfflineEnhance(item: RecordingItem) {
        if (ActiveEnhanceSession.isRunning || activeEnhanceHandle?.dialog?.isShowing == true) return
        if (playingUri == item.uri) {
            stopPlayback()
            updateAllRowPlaybackStates()
        }

        val sourceFormat = RecordingStorage.inferFormat(item.displayName, item.mimeType)
        val targetExt = OfflineDeepFilterEnhancer.targetFormatFor(sourceFormat).ext
        val cancelToken = OfflineDeepFilterEnhancer.CancelToken()

        ActiveEnhanceSession.displayName = item.displayName
        ActiveEnhanceSession.targetExt = targetExt
        ActiveEnhanceSession.lastPercent = 0
        ActiveEnhanceSession.lastStage = "准备中"
        ActiveEnhanceSession.cancelToken = cancelToken
        ActiveEnhanceSession.isRunning = true

        bindActiveEnhanceDialog(item.displayName, targetExt, 0, "准备中")

        OfflineDeepFilterEnhancer.enhanceAsync(
            context = activity,
            item = item,
            attenuationLimitDb = 50f,
            cancelToken = cancelToken,
            callback = object : OfflineDeepFilterEnhancer.Callback {
                override fun onProgress(percent: Int, stageLabel: String) {
                    ActiveEnhanceSession.dispatchProgress(percent, stageLabel)
                }

                override fun onSuccess(outputDisplayName: String) {
                    ActiveEnhanceSession.dispatchSuccess(outputDisplayName)
                }

                override fun onError(message: String) {
                    ActiveEnhanceSession.dispatchError(message)
                }
            }
        )
    }

    private fun bindActiveEnhanceDialog(
        displayName: String,
        targetExt: String,
        percent: Int,
        stageLabel: String
    ) {
        dismissActiveEnhanceDialog()
        val handle = PorcelainDialogs.showEnhanceProgressDialog(
            context = activity,
            displayName = displayName,
            targetExt = targetExt
        ) {
            ActiveEnhanceSession.cancelToken?.cancel()
        }
        if (ActiveEnhanceSession.cancelToken?.isCancelled == true) {
            handle.markCancelling()
        } else {
            handle.updateProgress(percent, stageLabel)
        }
        activeEnhanceHandle = handle
    }

    private fun onEnhanceProgress(percent: Int, stageLabel: String) {
        if (activity.isFinishing || activity.isDestroyed) return
        activeEnhanceHandle?.updateProgress(percent, stageLabel)
    }

    private fun onEnhanceFinished(
        successName: String?,
        errorMsg: String?,
        isCancelMessage: Boolean = false
    ) {
        dismissActiveEnhanceDialog()
        if (activity.isFinishing || activity.isDestroyed) return
        if (successName != null) {
            Toast.makeText(activity, "已保存：$successName", Toast.LENGTH_SHORT).show()
            refreshRecordingsList()
        } else if (!errorMsg.isNullOrBlank()) {
            Toast.makeText(activity, errorMsg, Toast.LENGTH_SHORT).show()
            if (isCancelMessage) {
                refreshRecordingsList()
            }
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
            if (playingUri == item.uri) {
                stopPlayback()
            }
            ioExecutor.execute {
                val ok = RecordingStorage.renameRecording(activity, item, newBaseName)
                mainHandler.post {
                    if (activity.isFinishing || activity.isDestroyed) return@post
                    if (!ok) {
                        Toast.makeText(activity, "重命名失败", Toast.LENGTH_SHORT).show()
                    }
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
            if (playingUri == item.uri) {
                stopPlayback()
            }
            ioExecutor.execute {
                val ok = RecordingStorage.deleteRecording(activity, item)
                mainHandler.post {
                    if (activity.isFinishing || activity.isDestroyed) return@post
                    if (!ok) {
                        Toast.makeText(activity, "删除失败", Toast.LENGTH_SHORT).show()
                    }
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
        ActiveEnhanceSession.detach()
        if (!isChangingConfigurations) {
            ActiveEnhanceSession.cancelAndClear()
        }
        dismissTransientHint()
        dismissActiveEnhanceDialog()
        dismissRenameDialog()
        dismissConfirmDialog()
        stopPlayback()
    }
}
