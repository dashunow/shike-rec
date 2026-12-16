package com.shike.rec

import android.app.Activity
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build

enum class PlaybackAudioRoute(
    val shortLabel: String,
    val switchToastMessage: String
) {
    SPEAKER(
        shortLabel = "扬声器",
        switchToastMessage = "已切至扬声器外放"
    ),
    EARPIECE(
        shortLabel = "听筒",
        switchToastMessage = "已切至听筒 · 贴耳收听"
    );

    fun toggled(): PlaybackAudioRoute = when (this) {
        SPEAKER -> EARPIECE
        EARPIECE -> SPEAKER
    }
}

internal data class RouteToggleResult(
    val changed: Boolean,
    val route: PlaybackAudioRoute,
    val message: String
)

internal interface AudioRoutingBackend {
    fun isEarpieceAvailable(): Boolean
    fun getAudioMode(): Int
    fun setAudioMode(mode: Int)
    fun routeToEarpiece(player: MediaPlayer?)
    fun clearEarpieceRouting(player: MediaPlayer?)
    fun setVolumeControlStream(streamType: Int)
}

internal class AndroidAudioRoutingBackend(
    private val audioManager: AudioManager?,
    private val activity: Activity
) : AudioRoutingBackend {

    private fun findBuiltinEarpiece(): AudioDeviceInfo? {
        val am = audioManager ?: return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val commHit = runCatching {
                am.availableCommunicationDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
                }
            }.getOrNull()
            if (commHit != null) return commHit
        }
        return runCatching {
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
            }
        }.getOrNull()
    }

    override fun isEarpieceAvailable(): Boolean = findBuiltinEarpiece() != null

    override fun getAudioMode(): Int {
        val am = audioManager ?: return AudioManager.MODE_NORMAL
        return runCatching { am.mode }.getOrDefault(AudioManager.MODE_NORMAL)
    }

    override fun setAudioMode(mode: Int) {
        val am = audioManager ?: return
        runCatching { am.mode = mode }
    }

    override fun routeToEarpiece(player: MediaPlayer?) {
        val am = audioManager
        val earpiece = findBuiltinEarpiece()
        if (am != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (earpiece != null) {
                    runCatching { am.setCommunicationDevice(earpiece) }
                }
            } else {
                @Suppress("DEPRECATION")
                runCatching { am.isSpeakerphoneOn = false }
            }
        }
        if (player != null && earpiece != null) {
            runCatching { player.setPreferredDevice(earpiece) }
        }
    }

    override fun clearEarpieceRouting(player: MediaPlayer?) {
        val am = audioManager
        if (am != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching { am.clearCommunicationDevice() }
            } else {
                @Suppress("DEPRECATION")
                runCatching { am.isSpeakerphoneOn = false }
            }
        }
        if (player != null) {
            runCatching { player.setPreferredDevice(null) }
        }
    }

    override fun setVolumeControlStream(streamType: Int) {
        runCatching { activity.volumeControlStream = streamType }
    }
}

/**
 * 列表播放声道路由器：
 * - 负责「扬声器 ⇄ 听筒」会话状态与硬件声道切换；
 * - 仅在听筒主动播放期间切入 `MODE_IN_COMMUNICATION`，并在暂停、停止、抢焦、录前或离页时立即复位，
 *   避免残留通信模式影响音量键盲录的通话防冲突判定。
 */
internal class PlaybackAudioRouter(
    private val backend: AudioRoutingBackend
) {

    constructor(activity: Activity, audioManager: AudioManager?) : this(
        AndroidAudioRoutingBackend(audioManager, activity)
    )

    var currentRoute: PlaybackAudioRoute = PlaybackAudioRoute.SPEAKER
        private set

    private var earpieceSessionActive: Boolean = false

    fun isEarpieceSessionActive(): Boolean = earpieceSessionActive

    fun restoreRoute(routeName: String?) {
        val parsed = routeName
            ?.let { raw -> runCatching { PlaybackAudioRoute.valueOf(raw) }.getOrNull() }
            ?: PlaybackAudioRoute.SPEAKER
        currentRoute = if (parsed == PlaybackAudioRoute.EARPIECE && !backend.isEarpieceAvailable()) {
            PlaybackAudioRoute.SPEAKER
        } else {
            parsed
        }
    }

    fun toggleRoute(): RouteToggleResult {
        val target = currentRoute.toggled()
        if (target == PlaybackAudioRoute.EARPIECE && !backend.isEarpieceAvailable()) {
            currentRoute = PlaybackAudioRoute.SPEAKER
            return RouteToggleResult(
                changed = false,
                route = PlaybackAudioRoute.SPEAKER,
                message = "当前设备不支持听筒播放"
            )
        }
        currentRoute = target
        return RouteToggleResult(
            changed = true,
            route = target,
            message = target.switchToastMessage
        )
    }

    fun audioUsageForRoute(route: PlaybackAudioRoute = currentRoute): Int {
        return if (route == PlaybackAudioRoute.EARPIECE) {
            AudioAttributes.USAGE_VOICE_COMMUNICATION
        } else {
            AudioAttributes.USAGE_MEDIA
        }
    }

    fun buildAudioAttributes(route: PlaybackAudioRoute = currentRoute): AudioAttributes {
        return AudioAttributes.Builder()
            .setUsage(audioUsageForRoute(route))
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
    }

    fun activateForPlayback(player: MediaPlayer?) {
        if (currentRoute == PlaybackAudioRoute.EARPIECE) {
            if (backend.getAudioMode() != AudioManager.MODE_IN_COMMUNICATION) {
                backend.setAudioMode(AudioManager.MODE_IN_COMMUNICATION)
            }
            earpieceSessionActive = true
            backend.routeToEarpiece(player)
            backend.setVolumeControlStream(AudioManager.STREAM_VOICE_CALL)
        } else {
            releaseEarpieceHardware(player)
            backend.setVolumeControlStream(AudioManager.STREAM_MUSIC)
        }
    }

    fun releasePlaybackRoute(player: MediaPlayer? = null) {
        releaseEarpieceHardware(player)
        backend.setVolumeControlStream(AudioManager.USE_DEFAULT_STREAM_TYPE)
    }

    private fun releaseEarpieceHardware(player: MediaPlayer?) {
        if (earpieceSessionActive) {
            earpieceSessionActive = false
            backend.clearEarpieceRouting(player)
            if (backend.getAudioMode() == AudioManager.MODE_IN_COMMUNICATION) {
                backend.setAudioMode(AudioManager.MODE_NORMAL)
            }
        } else if (player != null) {
            backend.clearEarpieceRouting(player)
        }
    }
}
