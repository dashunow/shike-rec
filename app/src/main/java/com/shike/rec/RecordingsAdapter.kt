package com.shike.rec

import android.content.res.ColorStateList
import android.net.Uri
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.widget.ImageViewCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView

internal data class RecordingRowModel(
    val item: RecordingItem,
    val formattedDate: String,
    val searchDateLower: String,
    val searchNameLower: String,
    val baseDurationText: String,
    val metaText: String,
    val badgeText: String,
    val isRefined: Boolean
)

/**
 * 录音列表 RecyclerView 适配器：
 * - 通过 DiffUtil 增量刷新，避免搜索或列表刷新时全量重建视图；
 * - 通过 PAYLOAD_PLAYBACK_STATE 仅局部更新播放槽（进度、时间与声道按钮），不打断手势拖拽。
 */
internal class RecordingsAdapter(
    private val getPlaybackState: (RecordingItem) -> PlaybackUiState,
    private val getPreviewDurationMs: (RecordingItem) -> Long,
    private val onTogglePlayback: (RecordingItem) -> Unit,
    private val onToggleAudioRoute: () -> Unit,
    private val onSeekCommit: (RecordingItem, Float) -> Unit,
    private val onEnhance: (RecordingItem) -> Unit,
    private val onShare: (RecordingItem) -> Unit,
    private val onRename: (RecordingItem) -> Unit,
    private val onDelete: (RecordingItem) -> Unit
) : ListAdapter<RecordingRowModel, RecordingsAdapter.ViewHolder>(DiffCallback) {

    companion object {
        const val PAYLOAD_PLAYBACK_STATE = "playback_state"

        private val DiffCallback = object : DiffUtil.ItemCallback<RecordingRowModel>() {
            override fun areItemsTheSame(oldItem: RecordingRowModel, newItem: RecordingRowModel): Boolean =
                oldItem.item.uri == newItem.item.uri

            override fun areContentsTheSame(oldItem: RecordingRowModel, newItem: RecordingRowModel): Boolean =
                oldItem == newItem
        }
    }

    fun notifyPlaybackChanged(changedUri: Uri?, previousUri: Uri?) {
        val list = currentList
        if (list.isEmpty()) return
        if (changedUri == null && previousUri == null) return

        for (index in list.indices) {
            val uri = list[index].item.uri
            if (uri == changedUri || uri == previousUri) {
                notifyItemChanged(index, PAYLOAD_PLAYBACK_STATE)
            }
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val row = LayoutInflater.from(parent.context).inflate(R.layout.item_recording, parent, false)
        return ViewHolder(row)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bindFull(getItem(position))
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.isNotEmpty() && payloads.all { it == PAYLOAD_PLAYBACK_STATE }) {
            holder.bindPlaybackOnly(getItem(position))
            return
        }
        super.onBindViewHolder(holder, position, payloads)
    }

    inner class ViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val tvName: TextView = itemView.findViewById(R.id.tvItemName)
        private val tvBadge: TextView = itemView.findViewById(R.id.tvItemFormatBadge)
        private val tvMeta: TextView = itemView.findViewById(R.id.tvItemMeta)
        private val waveBar: LinearLayout = itemView.findViewById(R.id.layoutInlineWaveBar)
        private val btnPlayPause: TextView = itemView.findViewById(R.id.btnInlinePlayPause)
        private val waveView: PorcelainMiniWaveView = itemView.findViewById(R.id.miniWaveView)
        private val tvInlineTime: TextView = itemView.findViewById(R.id.tvInlineTime)
        private val btnAudioRoute: ImageButton = itemView.findViewById(R.id.btnInlineAudioRoute)
        private val btnEnhance: TextView = itemView.findViewById(R.id.btnItemEnhance)
        private val btnShare: TextView = itemView.findViewById(R.id.btnItemShare)
        private val btnRename: TextView = itemView.findViewById(R.id.btnItemRename)
        private val btnDelete: ImageButton = itemView.findViewById(R.id.btnItemDelete)

        private var boundModel: RecordingRowModel? = null

        init {
            btnPlayPause.setOnClickListener {
                boundModel?.let { onTogglePlayback(it.item) }
            }
            btnAudioRoute.setOnClickListener { onToggleAudioRoute() }
            waveView.onSeekPreview = { fraction ->
                boundModel?.let { model ->
                    val totalDur = getPreviewDurationMs(model.item)
                    if (totalDur > 0L) {
                        val clamped = fraction.coerceIn(0f, 1f)
                        val targetMs = (totalDur * clamped).toLong().coerceIn(0L, totalDur)
                        tvInlineTime.text =
                            "${PorcelainFormatters.formatShortDuration(targetMs)} / ${PorcelainFormatters.formatShortDuration(totalDur)}"
                    }
                }
            }
            waveView.onSeekCommit = { fraction ->
                boundModel?.let { onSeekCommit(it.item, fraction) }
            }
            waveView.onSeekCancel = {
                boundModel?.let { bindPlaybackOnly(it) }
            }
            btnEnhance.setOnClickListener { boundModel?.let { onEnhance(it.item) } }
            btnShare.setOnClickListener { boundModel?.let { onShare(it.item) } }
            btnRename.setOnClickListener { boundModel?.let { onRename(it.item) } }
            btnDelete.setOnClickListener { boundModel?.let { onDelete(it.item) } }

            PorcelainFormatters.expandTouchTarget(btnPlayPause, 44)
            PorcelainFormatters.expandTouchTarget(btnAudioRoute, 44)
        }

        fun bindFull(model: RecordingRowModel) {
            boundModel = model
            val ctx = itemView.context

            tvName.text = model.item.displayName
            tvBadge.text = model.badgeText
            if (model.isRefined) {
                tvBadge.setBackgroundResource(R.drawable.bg_porcelain_pill_active)
                tvBadge.setTextColor(ContextCompat.getColor(ctx, R.color.porcelain_vermilion))
            } else {
                tvBadge.setBackgroundResource(R.drawable.bg_porcelain_recessed)
                tvBadge.setTextColor(ContextCompat.getColor(ctx, R.color.porcelain_ink_secondary))
            }
            tvMeta.text = model.metaText
            waveView.setSeedName(model.item.displayName)
            bindPlaybackOnly(model)
        }

        fun bindPlaybackOnly(model: RecordingRowModel) {
            boundModel = model
            val ctx = itemView.context
            val state = getPlaybackState(model.item)
            val isActiveRow = state.activeUri == model.item.uri

            val padStart = PorcelainFormatters.dpToPx(ctx, 6)
            val padEnd = PorcelainFormatters.dpToPx(ctx, if (isActiveRow) 6 else 10)
            waveBar.setPaddingRelative(
                padStart,
                waveBar.paddingTop,
                padEnd,
                waveBar.paddingBottom
            )

            if (!isActiveRow) {
                btnPlayPause.text = "▶"
                btnPlayPause.contentDescription = "播放"
                waveView.setProgress(0f)
                tvInlineTime.text = "00:00 / ${model.baseDurationText}"
                btnAudioRoute.visibility = View.GONE
                return
            }

            btnAudioRoute.visibility = View.VISIBLE
            applyAudioRouteButtonStyle(btnAudioRoute, state)

            btnPlayPause.text = if (state.isPlayingOrAutoStarting) "❚❚" else "▶"
            btnPlayPause.contentDescription = if (state.isPlayingOrAutoStarting) "暂停" else "播放"

            val totalDur = state.durationMs
            val progress = if (totalDur > 0L) {
                (state.positionMs.toFloat() / totalDur.toFloat()).coerceIn(0f, 1f)
            } else {
                0f
            }
            val totalLabel = if (!state.isPrepared) {
                model.baseDurationText
            } else if (totalDur > 0L) {
                PorcelainFormatters.formatShortDuration(totalDur)
            } else {
                "--:--"
            }
            waveView.setProgress(progress)
            tvInlineTime.text = "${PorcelainFormatters.formatShortDuration(state.positionMs)} / $totalLabel"
        }

        private fun applyAudioRouteButtonStyle(button: ImageButton, state: PlaybackUiState) {
            val ctx = button.context
            val isSpeaker = state.route == PlaybackAudioRoute.SPEAKER
            button.setBackgroundResource(
                if (isSpeaker) R.drawable.bg_porcelain_pill_active else R.drawable.bg_porcelain_pill
            )
            button.setImageResource(state.route.iconResId())
            val tintColor = ContextCompat.getColor(
                ctx,
                if (isSpeaker) R.color.porcelain_vermilion else R.color.porcelain_ink_secondary
            )
            ImageViewCompat.setImageTintList(button, ColorStateList.valueOf(tintColor))
            val cur = state.routeDisplayLabel
            val next = state.nextRouteDisplayLabel
            button.contentDescription = if (next.isNotBlank() && next != cur) {
                "当前${cur}播放，点击切换为${next}"
            } else {
                "当前${cur}播放"
            }
        }
    }
}
