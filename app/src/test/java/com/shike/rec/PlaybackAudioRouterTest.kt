package com.shike.rec

import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackAudioRouterTest {

    private class FakeRouteStore(
        override var savedRoute: PlaybackAudioRoute? = null,
        override var savedWithHeadsetConnected: Boolean? = null
    ) : PlaybackAudioRouteStore

    private class FakeAudioRoutingBackend(
        var earpieceAvailable: Boolean = true,
        var headsetKind: ConnectedHeadsetKind = ConnectedHeadsetKind.NONE,
        var currentMode: Int = AudioManager.MODE_NORMAL
    ) : AudioRoutingBackend {
        val modeHistory = mutableListOf<Int>()
        var routeToHeadsetCalls = 0
        var routeToEarpieceCalls = 0
        var routeToSpeakerCalls = 0
        var clearRoutingCalls = 0
        var volumeStream = AudioManager.USE_DEFAULT_STREAM_TYPE

        override fun isEarpieceAvailable(): Boolean = earpieceAvailable

        override fun getConnectedHeadsetKind(): ConnectedHeadsetKind = headsetKind

        override fun getAudioMode(): Int = currentMode

        override fun setAudioMode(mode: Int) {
            currentMode = mode
            modeHistory.add(mode)
        }

        override fun routeToHeadset(player: MediaPlayer?) {
            routeToHeadsetCalls++
        }

        override fun routeToEarpiece(player: MediaPlayer?) {
            routeToEarpieceCalls++
        }

        override fun routeToSpeaker(player: MediaPlayer?) {
            routeToSpeakerCalls++
        }

        override fun clearRouting(player: MediaPlayer?) {
            clearRoutingCalls++
        }

        override fun setVolumeControlStream(streamType: Int) {
            volumeStream = streamType
        }
    }

    @Test
    fun initialState_defaultsToEarpieceWhenAvailableAndNoHeadset_andStaysIdleUntilPlayback() {
        val backend = FakeAudioRoutingBackend(
            earpieceAvailable = true,
            headsetKind = ConnectedHeadsetKind.NONE
        )
        val router = PlaybackAudioRouter(backend, FakeRouteStore())

        assertEquals(PlaybackAudioRoute.EARPIECE, router.currentRoute)
        assertEquals("听筒", router.displayLabelFor())
        assertFalse(router.isEarpieceSessionActive())
        assertEquals(AudioManager.MODE_NORMAL, backend.currentMode)
        assertEquals(AudioAttributes.USAGE_VOICE_COMMUNICATION, router.audioUsageForRoute())
    }

    @Test
    fun initialState_defaultsToHeadsetWhenWirelessOrWiredConnected_elseSpeakerIfNoEarpiece() {
        val wirelessRouter = PlaybackAudioRouter(
            FakeAudioRoutingBackend(earpieceAvailable = true, headsetKind = ConnectedHeadsetKind.WIRELESS_MEDIA),
            FakeRouteStore()
        )
        assertEquals(PlaybackAudioRoute.HEADSET, wirelessRouter.currentRoute)
        assertEquals("无线耳机", wirelessRouter.displayLabelFor())
        assertEquals(AudioAttributes.USAGE_MEDIA, wirelessRouter.audioUsageForRoute())

        val wiredRouter = PlaybackAudioRouter(
            FakeAudioRoutingBackend(earpieceAvailable = true, headsetKind = ConnectedHeadsetKind.WIRED),
            FakeRouteStore()
        )
        assertEquals(PlaybackAudioRoute.HEADSET, wiredRouter.currentRoute)
        assertEquals("耳机", wiredRouter.displayLabelFor())
        assertEquals(AudioAttributes.USAGE_MEDIA, wiredRouter.audioUsageForRoute())

        val tabletRouter = PlaybackAudioRouter(
            FakeAudioRoutingBackend(earpieceAvailable = false, headsetKind = ConnectedHeadsetKind.NONE),
            FakeRouteStore()
        )
        assertEquals(PlaybackAudioRoute.SPEAKER, tabletRouter.currentRoute)
        assertEquals(AudioAttributes.USAGE_MEDIA, tabletRouter.audioUsageForRoute())

        val result = tabletRouter.toggleRoute()
        assertFalse(result.changed)
        assertEquals(PlaybackAudioRoute.SPEAKER, result.route)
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
    fun toggleRoute_cyclesThreeRoutesOnPhoneWithWirelessHeadset_andTwoRoutesOnTablet() {
        val phoneBackend = FakeAudioRoutingBackend(
            earpieceAvailable = true,
            headsetKind = ConnectedHeadsetKind.WIRELESS_MEDIA
        )
        val phoneRouter = PlaybackAudioRouter(phoneBackend, FakeRouteStore())
        assertEquals(PlaybackAudioRoute.HEADSET, phoneRouter.currentRoute)
        assertEquals("听筒", phoneRouter.nextRoutePreviewLabel())

        val toEarpiece = phoneRouter.toggleRoute()
        assertTrue(toEarpiece.changed)
        assertEquals(PlaybackAudioRoute.EARPIECE, toEarpiece.route)
        assertEquals("扬声器", phoneRouter.nextRoutePreviewLabel())

        val toSpeaker = phoneRouter.toggleRoute()
        assertTrue(toSpeaker.changed)
        assertEquals(PlaybackAudioRoute.SPEAKER, toSpeaker.route)
        assertEquals("无线耳机", phoneRouter.nextRoutePreviewLabel())

        val toHeadset = phoneRouter.toggleRoute()
        assertTrue(toHeadset.changed)
        assertEquals(PlaybackAudioRoute.HEADSET, toHeadset.route)
        assertEquals("已切至无线耳机播放", toHeadset.message)

        val tabletBackend = FakeAudioRoutingBackend(
            earpieceAvailable = false,
            headsetKind = ConnectedHeadsetKind.WIRELESS_MEDIA
        )
        val tabletRouter = PlaybackAudioRouter(tabletBackend, FakeRouteStore())
        assertEquals(PlaybackAudioRoute.HEADSET, tabletRouter.currentRoute)
        assertEquals("扬声器", tabletRouter.nextRoutePreviewLabel())
        assertEquals(PlaybackAudioRoute.SPEAKER, tabletRouter.toggleRoute().route)
        assertEquals("无线耳机", tabletRouter.nextRoutePreviewLabel())
        assertEquals(PlaybackAudioRoute.HEADSET, tabletRouter.toggleRoute().route)
    }

    @Test
    fun activateAndRelease_wirelessMediaKeepsNormalMode_andSpeakerExplicitlyRoutesSpeaker() {
        val backend = FakeAudioRoutingBackend(
            earpieceAvailable = true,
            headsetKind = ConnectedHeadsetKind.WIRELESS_MEDIA
        )
        val router = PlaybackAudioRouter(backend, FakeRouteStore())

        router.activateForPlayback(player = null)
        assertFalse(router.isCommunicationSessionActive())
        assertEquals(AudioManager.MODE_NORMAL, backend.currentMode)
        assertTrue(backend.modeHistory.isEmpty())
        assertEquals(1, backend.routeToHeadsetCalls)
        assertEquals(AudioManager.STREAM_MUSIC, backend.volumeStream)

        // 切至听筒
        router.toggleRoute()
        router.activateForPlayback(player = null)
        assertTrue(router.isEarpieceSessionActive())
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, backend.currentMode)
        assertEquals(1, backend.routeToEarpieceCalls)
        assertEquals(AudioManager.STREAM_VOICE_CALL, backend.volumeStream)

        // 切至扬声器（即使无线耳机仍连接，也应显式调用 routeToSpeaker）
        router.toggleRoute()
        router.activateForPlayback(player = null)
        assertFalse(router.isCommunicationSessionActive())
        assertEquals(AudioManager.MODE_NORMAL, backend.currentMode)
        assertEquals(1, backend.routeToSpeakerCalls)
        assertEquals(AudioManager.STREAM_MUSIC, backend.volumeStream)

        router.releasePlaybackRoute(player = null)
        assertEquals(AudioManager.USE_DEFAULT_STREAM_TYPE, backend.volumeStream)
    }

    @Test
    fun scoOnlyWirelessHeadset_entersCommunicationMode_andRestoresSafelyWithoutClobberingCall() {
        val backend = FakeAudioRoutingBackend(
            earpieceAvailable = true,
            headsetKind = ConnectedHeadsetKind.WIRELESS_SCO_ONLY
        )
        val router = PlaybackAudioRouter(backend, FakeRouteStore())

        assertEquals(PlaybackAudioRoute.HEADSET, router.currentRoute)
        assertEquals("无线耳机", router.displayLabelFor())
        assertEquals(AudioAttributes.USAGE_VOICE_COMMUNICATION, router.audioUsageForRoute())

        router.activateForPlayback(player = null)
        assertTrue(router.isCommunicationSessionActive())
        assertFalse(router.isEarpieceSessionActive())
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, backend.currentMode)
        assertEquals(1, backend.routeToHeadsetCalls)
        assertEquals(AudioManager.STREAM_VOICE_CALL, backend.volumeStream)

        // 正常释放
        router.releasePlaybackRoute(player = null)
        assertFalse(router.isCommunicationSessionActive())
        assertEquals(AudioManager.MODE_NORMAL, backend.currentMode)
        assertEquals(1, backend.clearRoutingCalls)

        // 来电打断不得覆盖 MODE_IN_CALL
        router.activateForPlayback(player = null)
        backend.currentMode = AudioManager.MODE_IN_CALL
        backend.modeHistory.clear()
        router.releasePlaybackRoute(player = null)
        assertEquals(AudioManager.MODE_IN_CALL, backend.currentMode)
        assertTrue(backend.modeHistory.isEmpty())
    }

    @Test
    fun hotPlug_connectDisconnectAndProfileUpgrade_behaveCorrectly() {
        val backend = FakeAudioRoutingBackend(
            earpieceAvailable = true,
            headsetKind = ConnectedHeadsetKind.NONE
        )
        val store = FakeRouteStore()
        val router = PlaybackAudioRouter(backend, store)

        // 无耳机时手动切至扬声器
        router.toggleRoute()
        assertEquals(PlaybackAudioRoute.SPEAKER, router.currentRoute)

        // 插入/连接无线耳机：自动抢回至无线耳机并重路由播放
        backend.headsetKind = ConnectedHeadsetKind.WIRELESS_SCO_ONLY
        val onConnect = router.onHardwareDevicesChanged()
        assertTrue(onConnect.routeChanged)
        assertTrue(onConnect.shouldRerouteActivePlayback)
        assertFalse(onConnect.shouldPauseActivePlayback)
        assertEquals(PlaybackAudioRoute.HEADSET, router.currentRoute)
        assertEquals("已连接无线耳机 · 耳机播放", onConnect.bannerMessage)

        // SCO 升级至 A2DP：不弹提示、不暂停，触发无缝重路由到宽带立体声
        backend.headsetKind = ConnectedHeadsetKind.WIRELESS_MEDIA
        val onUpgrade = router.onHardwareDevicesChanged()
        assertFalse(onUpgrade.routeChanged)
        assertTrue(onUpgrade.shouldRerouteActivePlayback)
        assertFalse(onUpgrade.shouldPauseActivePlayback)
        assertNull(onUpgrade.bannerMessage)

        // 断开无线耳机：自动回退听筒并要求立即暂停播放防外放
        backend.headsetKind = ConnectedHeadsetKind.NONE
        val onDisconnect = router.onHardwareDevicesChanged()
        assertTrue(onDisconnect.routeChanged)
        assertTrue(onDisconnect.shouldPauseActivePlayback)
        assertFalse(onDisconnect.shouldRerouteActivePlayback)
        assertEquals(PlaybackAudioRoute.EARPIECE, router.currentRoute)
        assertEquals("无线耳机已断开 · 已切回听筒", onDisconnect.bannerMessage)

        // 平板断开无线耳机：回退扬声器
        val tabletBackend = FakeAudioRoutingBackend(
            earpieceAvailable = false,
            headsetKind = ConnectedHeadsetKind.WIRELESS_MEDIA
        )
        val tabletRouter = PlaybackAudioRouter(tabletBackend, FakeRouteStore())
        tabletBackend.headsetKind = ConnectedHeadsetKind.NONE
        val tabletDisconnect = tabletRouter.onHardwareDevicesChanged()
        assertEquals(PlaybackAudioRoute.SPEAKER, tabletRouter.currentRoute)
        assertTrue(tabletDisconnect.shouldPauseActivePlayback)
        assertEquals("无线耳机已断开 · 已切回扬声器", tabletDisconnect.bannerMessage)
    }

    @Test
    fun routeSelection_persistsAcrossScreenReentryWithinAppSession_andResetsOnNextAppOpen() {
        val backend = FakeAudioRoutingBackend(earpieceAvailable = true)
        val sessionStore = FakeRouteStore()

        // 1) 无耳机首次进入列表：默认听筒，切换为扬声器
        val firstListRouter = PlaybackAudioRouter(backend, sessionStore)
        assertEquals(PlaybackAudioRoute.EARPIECE, firstListRouter.currentRoute)
        firstListRouter.toggleRoute()
        assertEquals(PlaybackAudioRoute.SPEAKER, firstListRouter.currentRoute)

        // 2) 未关闭软件重进列表页：无耳机状态下仍保持扬声器
        val secondListRouter = PlaybackAudioRouter(backend, sessionStore)
        secondListRouter.restoreRoute(null)
        assertEquals(PlaybackAudioRoute.SPEAKER, secondListRouter.currentRoute)

        // 3) 关闭列表页期间连上无线耳机，再进入列表页：优先自动切至无线耳机
        backend.headsetKind = ConnectedHeadsetKind.WIRELESS_MEDIA
        val headsetReentryRouter = PlaybackAudioRouter(backend, sessionStore)
        assertEquals(PlaybackAudioRoute.HEADSET, headsetReentryRouter.currentRoute)

        // 4) 有耳机时手动切至扬声器，同一打开周期重进仍保持扬声器
        headsetReentryRouter.toggleRoute() // -> EARPIECE
        headsetReentryRouter.toggleRoute() // -> SPEAKER
        val persistWithHeadset = PlaybackAudioRouter(backend, sessionStore)
        assertEquals(PlaybackAudioRoute.SPEAKER, persistWithHeadset.currentRoute)

        // 5) 关闭软件并重新打开（store 清空）：恢复默认（有耳机用耳机，无耳机用听筒）
        sessionStore.savedRoute = null
        sessionStore.savedWithHeadsetConnected = null
        val nextLaunchWithHeadset = PlaybackAudioRouter(backend, sessionStore)
        assertEquals(PlaybackAudioRoute.HEADSET, nextLaunchWithHeadset.currentRoute)

        backend.headsetKind = ConnectedHeadsetKind.NONE
        val nextLaunchNoHeadset = PlaybackAudioRouter(backend, sessionStore)
        assertEquals(PlaybackAudioRoute.EARPIECE, nextLaunchNoHeadset.currentRoute)
    }

    @Test
    fun routeSelection_headsetManualOverrideDegradesWhenDisconnectedWhileAway() {
        val backend = FakeAudioRoutingBackend(
            earpieceAvailable = true,
            headsetKind = ConnectedHeadsetKind.WIRELESS_MEDIA
        )
        val store = FakeRouteStore(
            savedRoute = PlaybackAudioRoute.HEADSET,
            savedWithHeadsetConnected = true
        )
        backend.headsetKind = ConnectedHeadsetKind.NONE
        val router = PlaybackAudioRouter(backend, store)
        assertEquals(PlaybackAudioRoute.EARPIECE, router.currentRoute)
        assertNull(store.savedRoute)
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
        assertEquals(1, backend.clearRoutingCalls)
        assertEquals(1, backend.routeToSpeakerCalls)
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
        assertEquals(1, backend.clearRoutingCalls)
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

        withEarpiece.restoreRoute("HEADSET")
        assertEquals(PlaybackAudioRoute.EARPIECE, withEarpiece.currentRoute)

        withEarpiece.restoreRoute("UNKNOWN_VALUE")
        assertEquals(PlaybackAudioRoute.EARPIECE, withEarpiece.currentRoute)

        val tablet = PlaybackAudioRouter(FakeAudioRoutingBackend(earpieceAvailable = false), FakeRouteStore())
        tablet.restoreRoute("EARPIECE")
        assertEquals(PlaybackAudioRoute.SPEAKER, tablet.currentRoute)
    }
}
