package com.shike.rec

import android.app.Activity
import android.content.Context
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Handler
import android.widget.Toast

internal data class PlaybackUiState(
    val activeUri: Uri?,
    val isPrepared: Boolean,
    val isPlayingOrAutoStarting: Boolean,
    val positionMs: Long,
    val durationMs: Long,
    val route: PlaybackAudioRoute
)

/**
 * 列表内联播放协调器：
 * 统一托管 MediaPlayer 会话、PlaybackAudioRouter 声道切换、AudioFocus 抢占/释放、
 * 180ms 播放进度轮询与声波拖拽跳转。
 */
internal class RecordingPlaybackCoordinator(
    private val activity: Activity,
    private val mainHandler: Handler,
    private val onPlaybackUiChanged: (changedUri: Uri?, previousUri: Uri?) -> Unit,
    private val onShowRouteBanner: (PlaybackAudioRoute, String) -> Unit
) {
    private val audioManager = activity.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val audioRouter = PlaybackAudioRouter(activity, audioManager)
    private val session = PlaybackMediaSession(activity)
    private val focusHelper = PlaybackAudioFocusHelper(audioManager, mainHandler) { isPermanent ->
        handleAudioFocusLoss(isPermanent)
    }

    private val playbackProgressTicker = object : Runnable {
        override fun run() {
            val activeUri = session.playingUri
            if (activeUri == null || !session.isPlayingNow()) return
            onPlaybackUiChanged(activeUri, null)
            mainHandler.postDelayed(this, 180L)
        }
    }

    val currentRoute: PlaybackAudioRoute
        get() = audioRouter.currentRoute

    val activeUri: Uri?
        get() = session.playingUri

    fun getCurrentAudioRouteName(): String = audioRouter.currentRoute.name

    fun restoreAudioRoute(routeName: String?) {
        audioRouter.restoreRoute(routeName)
        onPlaybackUiChanged(session.playingUri, null)
    }

    fun getUiStateFor(item: RecordingItem): PlaybackUiState =
        session.computeUiState(item, audioRouter.currentRoute)

    fun getPreviewDurationMs(item: RecordingItem): Long =
        session.getPreviewDurationMs(item)

    fun toggleAudioRoute() {
        val result = audioRouter.toggleRoute()
        onPlaybackUiChanged(session.playingUri, null)
        onShowRouteBanner(result.route, result.message)
        if (!result.changed) return

        val player = session.mediaPlayer ?: return
        val item = session.playingItem ?: return
        if (!session.isPlayerPrepared) {
            startItemPlayback(
                item = item,
                initialSeekFraction = session.pendingSeekFraction,
                initialSeekMs = session.pendingSeekMs,
                autoStart = session.pendingAutoStart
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

    fun togglePlayback(item: RecordingItem) {
        val player = session.mediaPlayer
        if (session.playingUri != item.uri || player == null) {
            startItemPlayback(item, initialSeekFraction = null, initialSeekMs = null, autoStart = true)
            return
        }
        if (!session.isPlayerPrepared) {
            stopPlayback()
            return
        }
        if (runCatching { player.isPlaying }.getOrDefault(false)) {
            mainHandler.removeCallbacks(playbackProgressTicker)
            runCatching { player.pause() }
            focusHelper.abandonFocus()
            audioRouter.releasePlaybackRoute(player)
            onPlaybackUiChanged(item.uri, null)
        } else if (session.playerPreparedRoute != audioRouter.currentRoute) {
            val posMs = runCatching { player.currentPosition }.getOrDefault(0).coerceAtLeast(0)
            startItemPlayback(item, initialSeekFraction = null, initialSeekMs = posMs, autoStart = true)
        } else {
            resumePreparedPlayer(item, player, "继续播放失败")
        }
    }

    fun seekOrStartPlayback(item: RecordingItem, fraction: Float) {
        val clamped = fraction.coerceIn(0f, 1f)
        val player = session.mediaPlayer
        if (session.playingUri != item.uri || player == null) {
            startItemPlayback(item, initialSeekFraction = clamped, initialSeekMs = null, autoStart = true)
            return
        }
        if (!session.isPlayerPrepared) {
            session.pendingSeekFraction = clamped
            session.pendingSeekMs = null
            return
        }
        val dur = runCatching { player.duration }.getOrDefault(0)
        val targetMs = if (dur > 0) (dur * clamped).toInt().coerceIn(0, dur) else 0
        if (runCatching { !player.isPlaying }.getOrDefault(false)) {
            if (session.playerPreparedRoute != audioRouter.currentRoute) {
                startItemPlayback(item, initialSeekFraction = null, initialSeekMs = targetMs, autoStart = true)
                return
            }
            if (dur > 0) session.seekSafely(player, targetMs)
            resumePreparedPlayer(item, player, "播放失败")
        } else if (dur > 0) {
            session.seekSafely(player, targetMs)
            onPlaybackUiChanged(item.uri, null)
        }
    }

    fun stopPlayback() {
        mainHandler.removeCallbacks(playbackProgressTicker)
        val prevUri = session.reset()
        focusHelper.abandonFocus()
        audioRouter.releasePlaybackRoute(null)
        if (prevUri != null) {
            onPlaybackUiChanged(null, prevUri)
        }
    }

    private fun resumePreparedPlayer(item: RecordingItem, player: MediaPlayer, failMessage: String) {
        val route = audioRouter.currentRoute
        if (!focusHelper.requestFocus(route, audioRouter.buildAudioAttributes(route))) {
            stopPlayback()
            Toast.makeText(activity, "当前音频通道被占用，无法播放", Toast.LENGTH_SHORT).show()
            return
        }
        audioRouter.activateForPlayback(player)
        runCatching { player.start() }.onSuccess {
            mainHandler.removeCallbacks(playbackProgressTicker)
            mainHandler.post(playbackProgressTicker)
            onPlaybackUiChanged(item.uri, null)
        }.onFailure {
            stopPlayback()
            Toast.makeText(activity, failMessage, Toast.LENGTH_SHORT).show()
        }
    }

    private fun startItemPlayback(
        item: RecordingItem,
        initialSeekFraction: Float?,
        initialSeekMs: Int? = null,
        autoStart: Boolean = true
    ) {
        val previousUri = session.playingUri
        mainHandler.removeCallbacks(playbackProgressTicker)
        session.releasePlayerOnly(session.mediaPlayer)

        val route = audioRouter.currentRoute
        if (autoStart && !focusHelper.requestFocus(route, audioRouter.buildAudioAttributes(route))) {
            session.reset()
            audioRouter.releasePlaybackRoute(null)
            if (previousUri != null) onPlaybackUiChanged(null, previousUri)
            Toast.makeText(activity, "当前音频通道被占用，无法播放", Toast.LENGTH_SHORT).show()
            return
        }

        val started = session.createAndPrepare(
            item = item,
            route = route,
            audioAttributes = audioRouter.buildAudioAttributes(route),
            initialSeekFraction = initialSeekFraction,
            initialSeekMs = initialSeekMs,
            autoStart = autoStart,
            onBeforePrepare = { player ->
                if (autoStart) audioRouter.activateForPlayback(player)
                onPlaybackUiChanged(item.uri, previousUri.takeIf { it != item.uri })
            },
            onPrepared = { preparedPlayer, shouldAutoStart ->
                handlePlayerPrepared(item, preparedPlayer, shouldAutoStart)
            },
            onCompleteOrError = { isError ->
                stopPlayback()
                if (isError) Toast.makeText(activity, "播放失败", Toast.LENGTH_SHORT).show()
            }
        )
        if (!started) {
            stopPlayback()
            Toast.makeText(activity, "无法播放该文件", Toast.LENGTH_SHORT).show()
        }
    }

    private fun handlePlayerPrepared(
        item: RecordingItem,
        preparedPlayer: MediaPlayer,
        shouldAutoStart: Boolean
    ) {
        if (!shouldAutoStart) {
            onPlaybackUiChanged(item.uri, null)
            return
        }
        audioRouter.activateForPlayback(preparedPlayer)
        runCatching { preparedPlayer.start() }.onSuccess {
            onPlaybackUiChanged(item.uri, null)
            mainHandler.removeCallbacks(playbackProgressTicker)
            mainHandler.post(playbackProgressTicker)
        }.onFailure {
            stopPlayback()
            Toast.makeText(activity, "播放失败", Toast.LENGTH_SHORT).show()
        }
    }

    private fun handleAudioFocusLoss(isPermanent: Boolean) {
        val player = session.mediaPlayer
        val pausedUri = session.playingUri
        if (player != null && session.isPlayingNow()) {
            mainHandler.removeCallbacks(playbackProgressTicker)
            runCatching { player.pause() }
            audioRouter.releasePlaybackRoute(player)
            if (isPermanent) focusHelper.abandonFocus()
            onPlaybackUiChanged(pausedUri, null)
        } else if (isPermanent) {
            focusHelper.abandonFocus()
        }
    }
}
