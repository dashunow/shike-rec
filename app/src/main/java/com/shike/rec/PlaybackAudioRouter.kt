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
    HEADSET(
        shortLabel = "耳机",
        switchToastMessage = "已切至耳机播放"
    ),
    EARPIECE(
        shortLabel = "听筒",
        switchToastMessage = "已切至听筒 · 贴耳收听"
    ),
    SPEAKER(
        shortLabel = "扬声器",
        switchToastMessage = "已切至扬声器外放"
    )
}

internal fun PlaybackAudioRoute.iconResId(): Int = when (this) {
    PlaybackAudioRoute.HEADSET -> R.drawable.ic_route_headset
    PlaybackAudioRoute.EARPIECE -> R.drawable.ic_route_earpiece
    PlaybackAudioRoute.SPEAKER -> R.drawable.ic_route_speaker
}

internal enum class ConnectedHeadsetKind {
    NONE,
    WIRELESS_MEDIA,
    WIRELESS_SCO_ONLY,
    WIRED;

    val isConnected: Boolean
        get() = this != NONE

    val isWireless: Boolean
        get() = this == WIRELESS_MEDIA || this == WIRELESS_SCO_ONLY

    val requiresCommunicationMode: Boolean
        get() = this == WIRELESS_SCO_ONLY
}

internal data class RouteToggleResult(
    val changed: Boolean,
    val route: PlaybackAudioRoute,
    val message: String
)

internal data class HardwareRouteSyncResult(
    val routeChanged: Boolean,
    val labelChanged: Boolean,
    val shouldPauseActivePlayback: Boolean,
    val shouldRerouteActivePlayback: Boolean,
    val route: PlaybackAudioRoute,
    val bannerMessage: String?
)

internal interface PlaybackAudioRouteStore {
    var savedRoute: PlaybackAudioRoute?
    var savedWithHeadsetConnected: Boolean?
        get() = null
        set(_) {}
}

internal object ProcessPlaybackAudioRouteStore : PlaybackAudioRouteStore {
    @Volatile
    override var savedRoute: PlaybackAudioRoute? = null

    @Volatile
    override var savedWithHeadsetConnected: Boolean? = null

    fun reset() {
        savedRoute = null
        savedWithHeadsetConnected = null
    }
}

internal interface AudioRoutingBackend {
    fun isEarpieceAvailable(): Boolean
    fun getConnectedHeadsetKind(): ConnectedHeadsetKind = ConnectedHeadsetKind.NONE
    fun getAudioMode(): Int
    fun setAudioMode(mode: Int)
    fun routeToHeadset(player: MediaPlayer?)
    fun routeToEarpiece(player: MediaPlayer?)
    fun routeToSpeaker(player: MediaPlayer?)
    fun clearRouting(player: MediaPlayer?)
    fun setVolumeControlStream(streamType: Int)
}

internal class AndroidAudioRoutingBackend(
    private val audioManager: AudioManager?,
    private val activity: Activity
) : AudioRoutingBackend {

    private companion object {
        // 使用数值常量以兼容 minSdk=28 并避免 API 31+/33+ 静态引用触发 Lint NewApi
        const val DEVICE_TYPE_BLE_HEADSET = 26
        const val DEVICE_TYPE_BLE_BROADCAST = 30

        val WIRELESS_MEDIA_TYPES = intArrayOf(
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            DEVICE_TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_HEARING_AID,
            DEVICE_TYPE_BLE_BROADCAST
        )

        val WIRED_HEADSET_TYPES = intArrayOf(
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES
        )
    }

    private var scoStartedByBackend = false

    private fun getOutputDevices(): Array<AudioDeviceInfo> {
        val am = audioManager ?: return emptyArray()
        return runCatching { am.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }
            .getOrNull()
            ?: emptyArray()
    }

    private fun findByPriority(devices: Array<AudioDeviceInfo>, priorityTypes: IntArray): AudioDeviceInfo? {
        for (type in priorityTypes) {
            val match = devices.firstOrNull { it.type == type }
            if (match != null) return match
        }
        return null
    }

    private fun findScoDevice(outputs: Array<AudioDeviceInfo>): AudioDeviceInfo? {
        val am = audioManager ?: return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val commHit = runCatching {
                am.availableCommunicationDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                }
            }.getOrNull()
            if (commHit != null) return commHit
        }
        return outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
    }

    private fun findPreferredHeadsetDevice(): Pair<ConnectedHeadsetKind, AudioDeviceInfo?> {
        val outputs = getOutputDevices()
        findByPriority(outputs, WIRELESS_MEDIA_TYPES)?.let {
            return ConnectedHeadsetKind.WIRELESS_MEDIA to it
        }
        findByPriority(outputs, WIRED_HEADSET_TYPES)?.let {
            return ConnectedHeadsetKind.WIRED to it
        }
        findScoDevice(outputs)?.let {
            return ConnectedHeadsetKind.WIRELESS_SCO_ONLY to it
        }
        return ConnectedHeadsetKind.NONE to null
    }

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
        return getOutputDevices().firstOrNull {
            it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
        }
    }

    private fun findBuiltinSpeaker(): AudioDeviceInfo? =
        getOutputDevices().firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }

    private fun clearCommunicationOnly() {
        val am = audioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { am.clearCommunicationDevice() }
        } else {
            @Suppress("DEPRECATION")
            runCatching {
                if (scoStartedByBackend) {
                    am.isBluetoothScoOn = false
                    am.stopBluetoothSco()
                    scoStartedByBackend = false
                }
                am.isSpeakerphoneOn = false
            }
        }
    }

    override fun isEarpieceAvailable(): Boolean = findBuiltinEarpiece() != null

    override fun getConnectedHeadsetKind(): ConnectedHeadsetKind =
        findPreferredHeadsetDevice().first

    override fun getAudioMode(): Int {
        val am = audioManager ?: return AudioManager.MODE_NORMAL
        return runCatching { am.mode }.getOrDefault(AudioManager.MODE_NORMAL)
    }

    override fun setAudioMode(mode: Int) {
        val am = audioManager ?: return
        runCatching { am.mode = mode }
    }

    override fun routeToHeadset(player: MediaPlayer?) {
        val am = audioManager
        val (kind, device) = findPreferredHeadsetDevice()
        if (kind == ConnectedHeadsetKind.WIRELESS_SCO_ONLY) {
            if (am != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    if (device != null) {
                        runCatching { am.setCommunicationDevice(device) }
                    }
                } else {
                    @Suppress("DEPRECATION")
                    runCatching {
                        am.isSpeakerphoneOn = false
                        am.startBluetoothSco()
                        am.isBluetoothScoOn = true
                        scoStartedByBackend = true
                    }
                }
            }
            if (player != null && device != null) {
                runCatching { player.setPreferredDevice(device) }
            }
        } else {
            clearCommunicationOnly()
            if (player != null && device != null) {
                runCatching { player.setPreferredDevice(device) }
            }
        }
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
                runCatching {
                    if (scoStartedByBackend) {
                        am.isBluetoothScoOn = false
                        am.stopBluetoothSco()
                        scoStartedByBackend = false
                    }
                    am.isSpeakerphoneOn = false
                }
            }
        }
        if (player != null && earpiece != null) {
            runCatching { player.setPreferredDevice(earpiece) }
        }
    }

    override fun routeToSpeaker(player: MediaPlayer?) {
        clearCommunicationOnly()
        val builtinSpeaker = findBuiltinSpeaker()
        if (player != null) {
            runCatching { player.setPreferredDevice(builtinSpeaker) }
        }
    }

    override fun clearRouting(player: MediaPlayer?) {
        clearCommunicationOnly()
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
 * - 有耳机（无线蓝牙/BLE/助听器 或 有线/USB）时默认优先「耳机」；
 * - 无耳机且支持听筒硬件时默认「听筒」，无听筒设备自动回退「扬声器」；
 * - 无线媒体耳机（A2DP/LE Audio）保持 MODE_NORMAL + USAGE_MEDIA 宽带立体声，避免影响盲录防通话冲突；
 * - 仅「听筒」与「纯 SCO 蓝牙耳机」在主动播放期间进入 MODE_IN_COMMUNICATION，并在暂停/停止/离页时立即复位。
 */
internal class PlaybackAudioRouter(
    private val backend: AudioRoutingBackend,
    private val store: PlaybackAudioRouteStore = ProcessPlaybackAudioRouteStore
) {

    constructor(activity: Activity, audioManager: AudioManager?) : this(
        backend = AndroidAudioRoutingBackend(audioManager, activity),
        store = ProcessPlaybackAudioRouteStore
    )

    private var lastKnownHeadsetKind: ConnectedHeadsetKind = backend.getConnectedHeadsetKind()

    var currentRoute: PlaybackAudioRoute = resolveInitialRoute()
        private set

    private var communicationSessionActive: Boolean = false

    fun isEarpieceSessionActive(): Boolean =
        communicationSessionActive && currentRoute == PlaybackAudioRoute.EARPIECE

    fun isCommunicationSessionActive(): Boolean = communicationSessionActive

    private fun resolveDefaultRoute(headsetKind: ConnectedHeadsetKind): PlaybackAudioRoute = when {
        headsetKind.isConnected -> PlaybackAudioRoute.HEADSET
        backend.isEarpieceAvailable() -> PlaybackAudioRoute.EARPIECE
        else -> PlaybackAudioRoute.SPEAKER
    }

    private fun resolveInitialRoute(): PlaybackAudioRoute {
        val headsetKind = backend.getConnectedHeadsetKind()
        lastKnownHeadsetKind = headsetKind
        val stored = store.savedRoute
        if (stored != null) {
            if (store.savedWithHeadsetConnected == false && headsetKind.isConnected) {
                store.savedRoute = null
                store.savedWithHeadsetConnected = null
                return PlaybackAudioRoute.HEADSET
            }
            if (stored == PlaybackAudioRoute.HEADSET && !headsetKind.isConnected) {
                store.savedRoute = null
                store.savedWithHeadsetConnected = null
                return resolveDefaultRoute(headsetKind)
            }
            if (stored == PlaybackAudioRoute.EARPIECE && !backend.isEarpieceAvailable()) {
                return resolveDefaultRoute(headsetKind)
            }
            return stored
        }
        return resolveDefaultRoute(headsetKind)
    }

    fun restoreRoute(routeName: String?) {
        if (routeName == null) {
            currentRoute = resolveInitialRoute()
            return
        }
        val parsed = runCatching { PlaybackAudioRoute.valueOf(routeName) }.getOrNull()
        if (parsed == null) {
            currentRoute = resolveInitialRoute()
            return
        }
        val headsetKind = backend.getConnectedHeadsetKind()
        lastKnownHeadsetKind = headsetKind
        val effective = when {
            parsed == PlaybackAudioRoute.HEADSET && !headsetKind.isConnected ->
                resolveDefaultRoute(headsetKind)
            parsed == PlaybackAudioRoute.EARPIECE && !backend.isEarpieceAvailable() ->
                resolveDefaultRoute(headsetKind)
            else -> parsed
        }
        currentRoute = effective
        store.savedRoute = effective
        store.savedWithHeadsetConnected = headsetKind.isConnected
    }

    fun availableRoutes(
        headsetKind: ConnectedHeadsetKind = backend.getConnectedHeadsetKind()
    ): List<PlaybackAudioRoute> {
        val list = ArrayList<PlaybackAudioRoute>(3)
        if (headsetKind.isConnected) list.add(PlaybackAudioRoute.HEADSET)
        if (backend.isEarpieceAvailable()) list.add(PlaybackAudioRoute.EARPIECE)
        list.add(PlaybackAudioRoute.SPEAKER)
        return list
    }

    fun displayLabelFor(route: PlaybackAudioRoute = currentRoute): String = when (route) {
        PlaybackAudioRoute.HEADSET ->
            if (backend.getConnectedHeadsetKind().isWireless) "无线耳机" else "耳机"
        else -> route.shortLabel
    }

    fun nextRoutePreviewLabel(): String {
        val routes = availableRoutes()
        if (routes.size <= 1) return displayLabelFor(currentRoute)
        val idx = routes.indexOf(currentRoute)
        val next = if (idx >= 0) routes[(idx + 1) % routes.size] else routes.first()
        return displayLabelFor(next)
    }

    fun toggleRoute(): RouteToggleResult {
        val headsetKind = backend.getConnectedHeadsetKind()
        lastKnownHeadsetKind = headsetKind
        val routes = availableRoutes(headsetKind)
        if (routes.size <= 1) {
            currentRoute = PlaybackAudioRoute.SPEAKER
            store.savedRoute = PlaybackAudioRoute.SPEAKER
            store.savedWithHeadsetConnected = false
            return RouteToggleResult(
                changed = false,
                route = PlaybackAudioRoute.SPEAKER,
                message = "当前设备不支持听筒播放"
            )
        }
        val idx = routes.indexOf(currentRoute)
        val target = if (idx >= 0) routes[(idx + 1) % routes.size] else routes.first()
        currentRoute = target
        store.savedRoute = target
        store.savedWithHeadsetConnected = headsetKind.isConnected
        val message = when (target) {
            PlaybackAudioRoute.HEADSET ->
                if (headsetKind.isWireless) "已切至无线耳机播放" else "已切至耳机播放"
            PlaybackAudioRoute.EARPIECE -> PlaybackAudioRoute.EARPIECE.switchToastMessage
            PlaybackAudioRoute.SPEAKER -> PlaybackAudioRoute.SPEAKER.switchToastMessage
        }
        return RouteToggleResult(
            changed = true,
            route = target,
            message = message
        )
    }

    fun syncHardwareSilently(): Boolean {
        val prevKind = lastKnownHeadsetKind
        val nowKind = backend.getConnectedHeadsetKind()
        lastKnownHeadsetKind = nowKind
        val prevRoute = currentRoute

        if (!prevKind.isConnected && nowKind.isConnected) {
            currentRoute = PlaybackAudioRoute.HEADSET
            store.savedRoute = null
            store.savedWithHeadsetConnected = null
            return true
        }
        if (currentRoute == PlaybackAudioRoute.HEADSET && !nowKind.isConnected) {
            currentRoute = resolveDefaultRoute(nowKind)
            store.savedRoute = null
            store.savedWithHeadsetConnected = null
            return true
        }
        return prevRoute != currentRoute || prevKind.isWireless != nowKind.isWireless
    }

    fun onHardwareDevicesChanged(): HardwareRouteSyncResult {
        val prevKind = lastKnownHeadsetKind
        val nowKind = backend.getConnectedHeadsetKind()
        lastKnownHeadsetKind = nowKind

        return when {
            !prevKind.isConnected && nowKind.isConnected -> {
                val prevRoute = currentRoute
                currentRoute = PlaybackAudioRoute.HEADSET
                store.savedRoute = null
                store.savedWithHeadsetConnected = null
                val msg = if (nowKind.isWireless) "已连接无线耳机 · 耳机播放" else "已连接耳机 · 耳机播放"
                HardwareRouteSyncResult(
                    routeChanged = prevRoute != PlaybackAudioRoute.HEADSET,
                    labelChanged = true,
                    shouldPauseActivePlayback = false,
                    shouldRerouteActivePlayback = true,
                    route = PlaybackAudioRoute.HEADSET,
                    bannerMessage = msg
                )
            }
            prevKind.isConnected && !nowKind.isConnected -> {
                if (currentRoute == PlaybackAudioRoute.HEADSET) {
                    val fallback = resolveDefaultRoute(nowKind)
                    currentRoute = fallback
                    store.savedRoute = null
                    store.savedWithHeadsetConnected = null
                    val prefix = if (prevKind.isWireless) "无线耳机已断开" else "耳机已断开"
                    HardwareRouteSyncResult(
                        routeChanged = true,
                        labelChanged = true,
                        shouldPauseActivePlayback = true,
                        shouldRerouteActivePlayback = false,
                        route = fallback,
                        bannerMessage = "$prefix · 已切回${fallback.shortLabel}"
                    )
                } else {
                    if (store.savedRoute != null) {
                        store.savedWithHeadsetConnected = false
                    }
                    HardwareRouteSyncResult(
                        routeChanged = false,
                        labelChanged = false,
                        shouldPauseActivePlayback = false,
                        shouldRerouteActivePlayback = false,
                        route = currentRoute,
                        bannerMessage = null
                    )
                }
            }
            prevKind.isConnected && nowKind.isConnected && prevKind != nowKind -> {
                HardwareRouteSyncResult(
                    routeChanged = false,
                    labelChanged = prevKind.isWireless != nowKind.isWireless,
                    shouldPauseActivePlayback = false,
                    shouldRerouteActivePlayback = currentRoute == PlaybackAudioRoute.HEADSET,
                    route = currentRoute,
                    bannerMessage = null
                )
            }
            else -> HardwareRouteSyncResult(
                routeChanged = false,
                labelChanged = false,
                shouldPauseActivePlayback = false,
                shouldRerouteActivePlayback = false,
                route = currentRoute,
                bannerMessage = null
            )
        }
    }

    fun audioUsageForRoute(route: PlaybackAudioRoute = currentRoute): Int = when (route) {
        PlaybackAudioRoute.EARPIECE -> AudioAttributes.USAGE_VOICE_COMMUNICATION
        PlaybackAudioRoute.HEADSET ->
            if (backend.getConnectedHeadsetKind().requiresCommunicationMode) {
                AudioAttributes.USAGE_VOICE_COMMUNICATION
            } else {
                AudioAttributes.USAGE_MEDIA
            }
        PlaybackAudioRoute.SPEAKER -> AudioAttributes.USAGE_MEDIA
    }

    fun buildAudioAttributes(route: PlaybackAudioRoute = currentRoute): AudioAttributes {
        return AudioAttributes.Builder()
            .setUsage(audioUsageForRoute(route))
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
    }

    fun activateForPlayback(player: MediaPlayer?) {
        if (currentRoute == PlaybackAudioRoute.HEADSET && !backend.getConnectedHeadsetKind().isConnected) {
            syncHardwareSilently()
        }
        when (currentRoute) {
            PlaybackAudioRoute.EARPIECE -> {
                if (backend.getAudioMode() != AudioManager.MODE_IN_COMMUNICATION) {
                    backend.setAudioMode(AudioManager.MODE_IN_COMMUNICATION)
                }
                communicationSessionActive = true
                backend.routeToEarpiece(player)
                backend.setVolumeControlStream(AudioManager.STREAM_VOICE_CALL)
            }
            PlaybackAudioRoute.HEADSET -> {
                if (backend.getConnectedHeadsetKind().requiresCommunicationMode) {
                    if (backend.getAudioMode() != AudioManager.MODE_IN_COMMUNICATION) {
                        backend.setAudioMode(AudioManager.MODE_IN_COMMUNICATION)
                    }
                    communicationSessionActive = true
                    backend.routeToHeadset(player)
                    backend.setVolumeControlStream(AudioManager.STREAM_VOICE_CALL)
                } else {
                    releaseCommunicationHardware(player)
                    backend.routeToHeadset(player)
                    backend.setVolumeControlStream(AudioManager.STREAM_MUSIC)
                }
            }
            PlaybackAudioRoute.SPEAKER -> {
                releaseCommunicationHardware(player)
                backend.routeToSpeaker(player)
                backend.setVolumeControlStream(AudioManager.STREAM_MUSIC)
            }
        }
    }

    fun releasePlaybackRoute(player: MediaPlayer? = null) {
        releaseCommunicationHardware(player)
        backend.setVolumeControlStream(AudioManager.USE_DEFAULT_STREAM_TYPE)
    }

    private fun releaseCommunicationHardware(player: MediaPlayer?) {
        if (communicationSessionActive) {
            communicationSessionActive = false
            backend.clearRouting(player)
            if (backend.getAudioMode() == AudioManager.MODE_IN_COMMUNICATION) {
                backend.setAudioMode(AudioManager.MODE_NORMAL)
            }
        } else if (player != null) {
            backend.clearRouting(player)
        }
    }
}
