package com.shike.rec

import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackAudioRouterTest {

    private class FakeAudioRoutingBackend(
        var earpieceAvailable: Boolean = true,
        var currentMode: Int = AudioManager.MODE_NORMAL
    ) : AudioRoutingBackend {
        val modeHistory = mutableListOf<Int>()
        var routeToEarpieceCalls = 0
        var clearEarpieceCalls = 0
        var volumeStream = AudioManager.USE_DEFAULT_STREAM_TYPE

        override fun isEarpieceAvailable(): Boolean = earpieceAvailable

        override fun getAudioMode(): Int = currentMode

        override fun setAudioMode(mode: Int) {
            currentMode = mode
            modeHistory.add(mode)
        }

        override fun routeToEarpiece(player: MediaPlayer?) {
            routeToEarpieceCalls++
        }

        override fun clearEarpieceRouting(player: MediaPlayer?) {
            clearEarpieceCalls++
        }

        override fun setVolumeControlStream(streamType: Int) {
            volumeStream = streamType
        }
    }

    @Test
    fun initialState_defaultsToSpeaker_andIdleSession() {
        val backend = FakeAudioRoutingBackend()
        val router = PlaybackAudioRouter(backend)

        assertEquals(PlaybackAudioRoute.SPEAKER, router.currentRoute)
        assertFalse(router.isEarpieceSessionActive())
        assertEquals(AudioManager.MODE_NORMAL, backend.currentMode)
        assertEquals(AudioAttributes.USAGE_MEDIA, router.audioUsageForRoute())
    }

    @Test
    fun toggleRoute_switchesBetweenSpeakerAndEarpieceWithExpectedCopy() {
        val backend = FakeAudioRoutingBackend(earpieceAvailable = true)
        val router = PlaybackAudioRouter(backend)

        val toEarpiece = router.toggleRoute()
        assertTrue(toEarpiece.changed)
        assertEquals(PlaybackAudioRoute.EARPIECE, toEarpiece.route)
        assertEquals("听筒", toEarpiece.route.shortLabel)
        assertEquals("已切至听筒 · 贴耳收听", toEarpiece.message)
        assertEquals(AudioAttributes.USAGE_VOICE_COMMUNICATION, router.audioUsageForRoute())

        val toSpeaker = router.toggleRoute()
        assertTrue(toSpeaker.changed)
        assertEquals(PlaybackAudioRoute.SPEAKER, toSpeaker.route)
        assertEquals("扬声器", toSpeaker.route.shortLabel)
        assertEquals("已切至扬声器外放", toSpeaker.message)
        assertEquals(AudioAttributes.USAGE_MEDIA, router.audioUsageForRoute())
    }

    @Test
    fun toggleRoute_staysSpeaker_whenHardwareHasNoEarpiece() {
        val backend = FakeAudioRoutingBackend(earpieceAvailable = false)
        val router = PlaybackAudioRouter(backend)

        val result = router.toggleRoute()
        assertFalse(result.changed)
        assertEquals(PlaybackAudioRoute.SPEAKER, result.route)
        assertEquals(PlaybackAudioRoute.SPEAKER, router.currentRoute)
        assertEquals("当前设备不支持听筒播放", result.message)
    }

    @Test
    fun activateAndRelease_managesAudioModeAndVolumeStreamCleanly() {
        val backend = FakeAudioRoutingBackend(earpieceAvailable = true)
        val router = PlaybackAudioRouter(backend)

        // 切至听筒并开始播放
        router.toggleRoute()
        router.activateForPlayback(player = null)
        assertTrue(router.isEarpieceSessionActive())
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, backend.currentMode)
        assertEquals(1, backend.routeToEarpieceCalls)
        assertEquals(AudioManager.STREAM_VOICE_CALL, backend.volumeStream)

        // 切回扬声器并继续播放
        router.toggleRoute()
        router.activateForPlayback(player = null)
        assertFalse(router.isEarpieceSessionActive())
        assertEquals(AudioManager.MODE_NORMAL, backend.currentMode)
        assertEquals(1, backend.clearEarpieceCalls)
        assertEquals(AudioManager.STREAM_MUSIC, backend.volumeStream)

        // 再次切回听筒播放后停止释放
        router.toggleRoute()
        router.activateForPlayback(player = null)
        assertTrue(router.isEarpieceSessionActive())
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, backend.currentMode)

        router.releasePlaybackRoute(player = null)
        assertFalse(router.isEarpieceSessionActive())
        assertEquals(AudioManager.MODE_NORMAL, backend.currentMode)
        assertEquals(AudioManager.USE_DEFAULT_STREAM_TYPE, backend.volumeStream)
    }

    @Test
    fun releasePlaybackRoute_neverClobbersIncomingCellularCallMode() {
        val backend = FakeAudioRoutingBackend(earpieceAvailable = true)
        val router = PlaybackAudioRouter(backend)

        router.toggleRoute()
        router.activateForPlayback(player = null)
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, backend.currentMode)

        // 模拟来电打断：系统已将 AudioManager.mode 改为 MODE_IN_CALL / MODE_RINGTONE
        backend.currentMode = AudioManager.MODE_IN_CALL
        backend.modeHistory.clear()

        router.releasePlaybackRoute(player = null)
        assertFalse(router.isEarpieceSessionActive())
        assertEquals(AudioManager.MODE_IN_CALL, backend.currentMode)
        assertTrue(backend.modeHistory.isEmpty())
        assertEquals(1, backend.clearEarpieceCalls)
    }

    @Test
    fun releasePlaybackRoute_doesNotTouchAudioMode_whenNeverInEarpieceSession() {
        val backend = FakeAudioRoutingBackend(
            earpieceAvailable = true,
            currentMode = AudioManager.MODE_NORMAL
        )
        val router = PlaybackAudioRouter(backend)

        router.activateForPlayback(player = null)
        assertEquals(AudioManager.STREAM_MUSIC, backend.volumeStream)
        router.releasePlaybackRoute(player = null)

        assertTrue(backend.modeHistory.isEmpty())
        assertEquals(AudioManager.USE_DEFAULT_STREAM_TYPE, backend.volumeStream)
    }

    @Test
    fun restoreRoute_respectsHardwareCapabilityAndFallback() {
        val withEarpiece = PlaybackAudioRouter(FakeAudioRoutingBackend(earpieceAvailable = true))
        withEarpiece.restoreRoute("EARPIECE")
        assertEquals(PlaybackAudioRoute.EARPIECE, withEarpiece.currentRoute)

        withEarpiece.restoreRoute("UNKNOWN_VALUE")
        assertEquals(PlaybackAudioRoute.SPEAKER, withEarpiece.currentRoute)

        val tablet = PlaybackAudioRouter(FakeAudioRoutingBackend(earpieceAvailable = false))
        tablet.restoreRoute("EARPIECE")
        assertEquals(PlaybackAudioRoute.SPEAKER, tablet.currentRoute)
    }
}
