package com.shike.rec

import android.app.Activity
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri

/**
 * 封装 MediaPlayer 实例状态、异步准备、断点跳转以及 PlaybackUiState 计算。
 */
internal class PlaybackMediaSession(private val activity: Activity) {

    var mediaPlayer: MediaPlayer? = null
        private set
    var playingUri: Uri? = null
        private set
    var playingItem: RecordingItem? = null
        private set
    var isPlayerPrepared: Boolean = false
        private set
    var playerPreparedRoute: PlaybackAudioRoute? = null
        private set
    var pendingSeekFraction: Float? = null
    var pendingSeekMs: Int? = null
    var pendingAutoStart: Boolean = true
        private set

    fun isPlayingNow(): Boolean {
        val player = mediaPlayer ?: return false
        return isPlayerPrepared && runCatching { player.isPlaying }.getOrDefault(false)
    }

    fun computeUiState(
        item: RecordingItem,
        route: PlaybackAudioRoute,
        routeDisplayLabel: String = route.shortLabel,
        nextRouteDisplayLabel: String = ""
    ): PlaybackUiState {
        val player = mediaPlayer
        val isActiveRow = playingUri == item.uri && player != null
        if (!isActiveRow) {
            return PlaybackUiState(
                activeUri = null,
                isPrepared = false,
                isPlayingOrAutoStarting = false,
                positionMs = 0L,
                durationMs = item.durationMs,
                route = route,
                routeDisplayLabel = routeDisplayLabel,
                nextRouteDisplayLabel = nextRouteDisplayLabel
            )
        }

        val isPlaying = isPlayerPrepared && runCatching { player!!.isPlaying }.getOrDefault(false)
        val showPause = isPlaying || (!isPlayerPrepared && pendingAutoStart)
        if (!isPlayerPrepared) {
            return buildUnpreparedUiState(item, showPause, route, routeDisplayLabel, nextRouteDisplayLabel)
        }

        val posMs = runCatching { player!!.currentPosition.toLong() }.getOrDefault(0L)
        val playerDur = runCatching { player!!.duration.toLong() }.getOrDefault(0L)
        val totalDur = if (playerDur > 0L) playerDur else item.durationMs
        return PlaybackUiState(
            activeUri = item.uri,
            isPrepared = true,
            isPlayingOrAutoStarting = showPause,
            positionMs = posMs,
            durationMs = totalDur,
            route = route,
            routeDisplayLabel = routeDisplayLabel,
            nextRouteDisplayLabel = nextRouteDisplayLabel
        )
    }

    private fun buildUnpreparedUiState(
        item: RecordingItem,
        showPause: Boolean,
        route: PlaybackAudioRoute,
        routeDisplayLabel: String,
        nextRouteDisplayLabel: String
    ): PlaybackUiState {
        val targetMs = pendingSeekMs
        val posMs = if (targetMs != null) {
            val totalDur = item.durationMs.coerceAtLeast(targetMs.toLong())
            targetMs.toLong().coerceIn(0L, totalDur.coerceAtLeast(1L))
        } else {
            val previewFrac = (pendingSeekFraction ?: 0f).coerceIn(0f, 1f)
            (item.durationMs * previewFrac).toLong()
        }
        val durMs = if (targetMs != null) {
            item.durationMs.coerceAtLeast(targetMs.toLong())
        } else {
            item.durationMs
        }
        return PlaybackUiState(
            activeUri = item.uri,
            isPrepared = false,
            isPlayingOrAutoStarting = showPause,
            positionMs = posMs,
            durationMs = durMs,
            route = route,
            routeDisplayLabel = routeDisplayLabel,
            nextRouteDisplayLabel = nextRouteDisplayLabel
        )
    }

    fun getPreviewDurationMs(item: RecordingItem): Long {
        val playerDur = if (playingUri == item.uri && isPlayerPrepared) {
            runCatching { mediaPlayer?.duration?.toLong() ?: 0L }.getOrDefault(0L)
        } else {
            0L
        }
        return if (playerDur > 0L) playerDur else item.durationMs
    }

    fun createAndPrepare(
        item: RecordingItem,
        route: PlaybackAudioRoute,
        audioAttributes: AudioAttributes,
        initialSeekFraction: Float?,
        initialSeekMs: Int?,
        autoStart: Boolean,
        onBeforePrepare: (MediaPlayer) -> Unit,
        onPrepared: (MediaPlayer, Boolean) -> Unit,
        onCompleteOrError: (isError: Boolean) -> Unit
    ): Boolean {
        val player = MediaPlayer()
        mediaPlayer = player
        playingUri = item.uri
        playingItem = item
        isPlayerPrepared = false
        playerPreparedRoute = route
        pendingSeekFraction = initialSeekFraction
        pendingSeekMs = initialSeekMs
        pendingAutoStart = autoStart

        onBeforePrepare(player)
        return try {
            player.setAudioAttributes(audioAttributes)
            player.setDataSource(activity, item.uri)
            player.setOnPreparedListener { preparedPlayer ->
                if (mediaPlayer !== preparedPlayer || activity.isFinishing || activity.isDestroyed) {
                    runCatching { preparedPlayer.release() }
                    return@setOnPreparedListener
                }
                isPlayerPrepared = true
                applyInitialSeek(preparedPlayer)
                onPrepared(preparedPlayer, pendingAutoStart)
            }
            player.setOnCompletionListener { onCompleteOrError(false) }
            player.setOnErrorListener { _, _, _ ->
                onCompleteOrError(true)
                true
            }
            player.prepareAsync()
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun applyInitialSeek(preparedPlayer: MediaPlayer) {
        val targetMs = pendingSeekMs
        val targetFraction = pendingSeekFraction
        pendingSeekMs = null
        pendingSeekFraction = null
        if (preparedPlayer.duration <= 0) return

        if (targetMs != null) {
            seekSafely(preparedPlayer, targetMs.coerceIn(0, preparedPlayer.duration))
        } else if (targetFraction != null) {
            val fracMs = (preparedPlayer.duration * targetFraction)
                .toInt()
                .coerceIn(0, preparedPlayer.duration)
            seekSafely(preparedPlayer, fracMs)
        }
    }

    fun seekSafely(player: MediaPlayer, targetMs: Int) {
        val clampedMs = targetMs.coerceAtLeast(0)
        runCatching {
            player.seekTo(clampedMs.toLong(), MediaPlayer.SEEK_CLOSEST_SYNC)
        }.onFailure {
            runCatching { player.seekTo(clampedMs) }
        }
    }

    fun reset(): Uri? {
        val prevUri = playingUri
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
        return prevUri
    }

    fun releasePlayerOnly(player: MediaPlayer?) {
        if (player != null) {
            runCatching { if (player.isPlaying) player.stop() }
            runCatching { player.release() }
        }
    }
}
