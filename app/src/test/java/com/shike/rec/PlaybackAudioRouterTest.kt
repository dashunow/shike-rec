package com.shike.rec

import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackAudioRouterTest {

    private class FakeRouteStore(
        override var savedRoute: PlaybackAudioRoute? = null
    ) : PlaybackAudioRouteStore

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
    fun initialState_defaultsToEarpieceWhenAvailable_andStaysIdleUntilPlayback() {
        val backend = FakeAudioRoutingBackend(earpieceAvailable = true)
        val router = PlaybackAudioRouter(backend, FakeRouteStore())

        assertEquals(PlaybackAudioRoute.EARPIECE, router.currentRoute)
        assertFalse(router.isEarpieceSessionActive())
        assertEquals(AudioManager.MODE_NORMAL, backend.currentMode)
        assertEquals(AudioAttributes.USAGE_VOICE_COMMUNICATION, router.audioUsageForRoute())
    }

    @Test
    fun initialState_andToggle_staySpeakerWhenHardwareHasNoEarpiece() {
        val backend = FakeAudioRoutingBackend(earpieceAvailable = false)
        val router = PlaybackAudioRouter(backend, FakeRouteStore())

        assertEquals(PlaybackAudioRoute.SPEAKER, router.currentRoute)
        assertEquals(AudioAttributes.USAGE_MEDIA, router.audioUsageForRoute())

        val result = router.toggleRoute()
        assertFalse(result.changed)
        assertEquals(PlaybackAudioRoute.SPEAKER, result.route)
        assertEquals(PlaybackAudioRoute.SPEAKER, router.currentRoute)
        assertEquals("当前设备不支持听筒播放", result.message)
    }

    @Test
    fun toggleRoute_switchesFromEarpieceToSpeakerAndBackWithExpectedCopy() {
        val backend = FakeAudioRoutingBackend(earpieceAvailable = true)
        val router = PlaybackAudioRouter(backend, FakeRouteStore())

        val toSpeaker = router.toggleRoute()
        assertTrue(toSpeaker.changed)
        assertEquals(PlaybackAudioRoute.SPEAKER, toSpeaker.route)
        assertEquals("扬声器", toSpeaker.route.shortLabel)
        assertEquals("已切至扬声器外放", toSpeaker.message)
        assertEquals(AudioAttributes.USAGE_MEDIA, router.audioUsageForRoute())

        val toEarpiece = router.toggleRoute()
        assertTrue(toEarpiece.changed)
        assertEquals(PlaybackAudioRoute.EARPIECE, toEarpiece.route)
        assertEquals("听筒", toEarpiece.route.shortLabel)
        assertEquals("已切至听筒 · 贴耳收听", toEarpiece.message)
        assertEquals(AudioAttributes.USAGE_VOICE_COMMUNICATION, router.audioUsageForRoute())
    }

    @Test
    fun routeSelection_persistsAcrossScreenReentryWithinAppSession_andResetsOnNextAppOpen() {
        val backend = FakeAudioRoutingBackend(earpieceAvailable = true)
        val sessionStore = FakeRouteStore()

        // 1) 首次进入列表：默认听筒，切换为扬声器
        val firstListRouter = PlaybackAudioRouter(backend, sessionStore)
        assertEquals(PlaybackAudioRoute.EARPIECE, firstListRouter.currentRoute)
        firstListRouter.toggleRoute()
        assertEquals(PlaybackAudioRoute.SPEAKER, firstListRouter.currentRoute)

        // 2) 未关闭软件（返回首页再重进列表页）：savedInstanceState 为空，restoreRoute(null) 仍应保持扬声器
        val secondListRouter = PlaybackAudioRouter(backend, sessionStore)
        secondListRouter.restoreRoute(null)
        assertEquals(PlaybackAudioRoute.SPEAKER, secondListRouter.currentRoute)

        // 3) 关闭软件并第二次打开应用（MainActivity 重置 store）：重新进入列表恢复为默认听筒
        sessionStore.savedRoute = null
        val nextLaunchRouter = PlaybackAudioRouter(backend, sessionStore)
        nextLaunchRouter.restoreRoute(null)
        assertEquals(PlaybackAudioRoute.EARPIECE, nextLaunchRouter.currentRoute)
    }

    @Test
    fun activateAndRelease_managesAudioModeAndVolumeStreamCleanly() {
        val backend = FakeAudioRoutingBackend(earpieceAvailable = true)
        val router = PlaybackAudioRouter(backend, FakeRouteStore())

        // 默认听筒开始播放
        router.activateForPlayback(player = null)
        assertTrue(router.isEarpieceSessionActive())
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, backend.currentMode)
        assertEquals(1, backend.routeToEarpieceCalls)
        assertEquals(AudioManager.STREAM_VOICE_CALL, backend.volumeStream)

        // 切到扬声器并继续播放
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
        val router = PlaybackAudioRouter(backend, FakeRouteStore())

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
    fun releasePlaybackRoute_doesNotTouchAudioMode_whenPureSpeakerSession() {
        val backend = FakeAudioRoutingBackend(
            earpieceAvailable = true,
            currentMode = AudioManager.MODE_NORMAL
        )
        val router = PlaybackAudioRouter(backend, FakeRouteStore())
        router.toggleRoute() // 切至扬声器

        router.activateForPlayback(player = null)
        assertEquals(AudioManager.STREAM_MUSIC, backend.volumeStream)
        router.releasePlaybackRoute(player = null)

        assertTrue(backend.modeHistory.isEmpty())
        assertEquals(AudioManager.USE_DEFAULT_STREAM_TYPE, backend.volumeStream)
    }

    @Test
    fun restoreRoute_respectsExplicitValuesAndHardwareFallback() {
        val store = FakeRouteStore()
        val withEarpiece = PlaybackAudioRouter(FakeAudioRoutingBackend(earpieceAvailable = true), store)
        withEarpiece.restoreRoute("SPEAKER")
        assertEquals(PlaybackAudioRoute.SPEAKER, withEarpiece.currentRoute)
        assertEquals(PlaybackAudioRoute.SPEAKER, store.savedRoute)

        withEarpiece.restoreRoute("EARPIECE")
        assertEquals(PlaybackAudioRoute.EARPIECE, withEarpiece.currentRoute)
        assertEquals(PlaybackAudioRoute.EARPIECE, store.savedRoute)

        withEarpiece.restoreRoute("UNKNOWN_VALUE")
        assertEquals(PlaybackAudioRoute.EARPIECE, withEarpiece.currentRoute)

        val tablet = PlaybackAudioRouter(FakeAudioRoutingBackend(earpieceAvailable = false), FakeRouteStore())
        tablet.restoreRoute("EARPIECE")
        assertEquals(PlaybackAudioRoute.SPEAKER, tablet.currentRoute)
    }
}
