package com.shike.rec

import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler

/**
 * 列表内联播放音频焦点助手：按当前声道路由申请与释放瞬时音频焦点，并转发抢占丢失回调。
 */
internal class PlaybackAudioFocusHelper(
    private val audioManager: AudioManager?,
    private val mainHandler: Handler,
    private val onFocusLoss: (isPermanent: Boolean) -> Unit
) {

    private var audioFocusRequest: AudioFocusRequest? = null
    private var audioFocusRoute: PlaybackAudioRoute? = null

    fun requestFocus(
        route: PlaybackAudioRoute,
        audioAttributes: AudioAttributes
    ): Boolean {
        val am = audioManager ?: return true
        val existingReq = audioFocusRequest
        if (existingReq != null && audioFocusRoute != route) {
            runCatching { am.abandonAudioFocusRequest(existingReq) }
            audioFocusRequest = null
        }
        val req = audioFocusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(audioAttributes)
            .setOnAudioFocusChangeListener { focusChange ->
                if (focusChange == AudioManager.AUDIOFOCUS_LOSS ||
                    focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
                ) {
                    mainHandler.post {
                        onFocusLoss(focusChange == AudioManager.AUDIOFOCUS_LOSS)
                    }
                }
            }
            .build()
            .also {
                audioFocusRequest = it
                audioFocusRoute = route
            }
        val status = runCatching { am.requestAudioFocus(req) }
            .getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        return status != AudioManager.AUDIOFOCUS_REQUEST_FAILED
    }

    fun abandonFocus() {
        val am = audioManager ?: return
        audioFocusRequest?.let { req ->
            runCatching { am.abandonAudioFocusRequest(req) }
        }
    }
}
