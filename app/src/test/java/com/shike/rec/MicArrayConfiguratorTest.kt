package com.shike.rec

import android.media.AudioDeviceInfo
import android.media.MicrophoneDirection
import android.media.MicrophoneInfo
import org.junit.Assert.assertEquals
import org.junit.Test

class MicArrayConfiguratorTest {

    @Test
    fun deduplicatePhysicalMics_sevenMixedHalNodes_collapsesToFourPhysicalMics() {
        val rawNodes = listOf(
            // 4 个真实内置物理麦（不同 3D 坐标）
            RawMicEndpoint(
                id = 1,
                type = AudioDeviceInfo.TYPE_BUILTIN_MIC,
                location = MicrophoneInfo.LOCATION_MAINBODY,
                directionality = MicrophoneInfo.DIRECTIONALITY_OMNI,
                description = "bottom_mic",
                address = "bottom",
                x = 0.032f,
                y = 0.005f,
                z = 0.004f
            ),
            RawMicEndpoint(
                id = 2,
                type = AudioDeviceInfo.TYPE_BUILTIN_MIC,
                location = MicrophoneInfo.LOCATION_MAINBODY,
                directionality = MicrophoneInfo.DIRECTIONALITY_OMNI,
                description = "top_mic",
                address = "top",
                x = 0.041f,
                y = 0.160f,
                z = 0.004f
            ),
            RawMicEndpoint(
                id = 3,
                type = AudioDeviceInfo.TYPE_BUILTIN_MIC,
                location = MicrophoneInfo.LOCATION_MAINBODY,
                directionality = MicrophoneInfo.DIRECTIONALITY_CARDIOID,
                description = "back_mic",
                address = "back",
                x = 0.020f,
                y = 0.140f,
                z = 0.008f
            ),
            RawMicEndpoint(
                id = 4,
                type = AudioDeviceInfo.TYPE_BUILTIN_MIC,
                location = MicrophoneInfo.LOCATION_MAINBODY,
                directionality = MicrophoneInfo.DIRECTIONALITY_CARDIOID,
                description = "front_mic",
                address = "front",
                x = 0.035f,
                y = 0.155f,
                z = 0.001f
            ),
            // 重复 HAL 路由 #5：与 bottom_mic 同一厘米级坐标
            RawMicEndpoint(
                id = 5,
                type = AudioDeviceInfo.TYPE_BUILTIN_MIC,
                location = MicrophoneInfo.LOCATION_MAINBODY,
                directionality = MicrophoneInfo.DIRECTIONALITY_OMNI,
                description = "bottom_mic_voip",
                address = "bottom_voip",
                x = 0.031f,
                y = 0.004f,
                z = 0.004f
            ),
            // 重复 HAL 路由 #6：无效坐标 (-Float.MAX_VALUE) 但复用 top 地址
            RawMicEndpoint(
                id = 6,
                type = AudioDeviceInfo.TYPE_BUILTIN_MIC,
                location = MicrophoneInfo.LOCATION_MAINBODY,
                directionality = MicrophoneInfo.DIRECTIONALITY_OMNI,
                description = "top_mic_camcorder",
                address = "top",
                x = -Float.MAX_VALUE,
                y = -Float.MAX_VALUE,
                z = -Float.MAX_VALUE
            ),
            // 外接设备 #7：非内置或外设应被过滤
            RawMicEndpoint(
                id = 7,
                type = AudioDeviceInfo.TYPE_WIRED_HEADSET,
                location = MicrophoneInfo.LOCATION_PERIPHERAL,
                directionality = MicrophoneInfo.DIRECTIONALITY_OMNI,
                description = "headset_mic",
                address = "headset",
                x = 0.2f,
                y = 0.3f,
                z = 0.4f
            )
        )

        val deduped = MicArrayConfigurator.deduplicatePhysicalMics(rawNodes)
        assertEquals(4, deduped.size)
        assertEquals(listOf(1, 2, 3, 4), deduped.map { it.id })
    }

    @Test
    fun deduplicatePhysicalMics_unknownCoords_usesAddressMetaAndBuiltinCap() {
        val unknownZeroAndMinNodes = listOf(
            RawMicEndpoint(1, AudioDeviceInfo.TYPE_BUILTIN_MIC, MicrophoneInfo.LOCATION_MAINBODY, MicrophoneInfo.DIRECTIONALITY_OMNI, "Mic A", "bottom", 0f, 0f, 0f),
            RawMicEndpoint(2, AudioDeviceInfo.TYPE_BUILTIN_MIC, MicrophoneInfo.LOCATION_MAINBODY, MicrophoneInfo.DIRECTIONALITY_OMNI, "Mic A dup", "bottom", Float.MIN_VALUE, Float.MIN_VALUE, Float.MIN_VALUE),
            RawMicEndpoint(3, AudioDeviceInfo.TYPE_BUILTIN_MIC, MicrophoneInfo.LOCATION_MAINBODY, MicrophoneInfo.DIRECTIONALITY_OMNI, "Mic B", "top", Float.NaN, 0f, 0f),
            RawMicEndpoint(4, AudioDeviceInfo.TYPE_BUILTIN_MIC, MicrophoneInfo.LOCATION_MAINBODY, MicrophoneInfo.DIRECTIONALITY_CARDIOID, "Mic C", "", 0f, 0f, 0f),
            RawMicEndpoint(5, AudioDeviceInfo.TYPE_BUILTIN_MIC, MicrophoneInfo.LOCATION_MAINBODY, MicrophoneInfo.DIRECTIONALITY_CARDIOID, "  mic   c ", "", 0f, 0f, 0f)
        )

        val withoutCap = MicArrayConfigurator.deduplicatePhysicalMics(unknownZeroAndMinNodes)
        assertEquals(3, withoutCap.size)

        val withCap = MicArrayConfigurator.deduplicatePhysicalMics(
            rawNodes = unknownZeroAndMinNodes,
            maxBuiltinDeviceCount = 2
        )
        assertEquals(2, withCap.size)
    }

    @Test
    fun computeEffectiveMicCount_andHardwareOverloads_respectProfileAndPhysicalCount() {
        assertEquals(2, MicArrayConfigurator.computeEffectiveMicCount(allowedChannels = 2, physicalMicCount = 4))
        assertEquals(1, MicArrayConfigurator.computeEffectiveMicCount(allowedChannels = 2, physicalMicCount = 1))
        assertEquals(1, MicArrayConfigurator.computeEffectiveMicCount(allowedChannels = 1, physicalMicCount = 4))
        assertEquals(2, MicArrayConfigurator.computeEffectiveMicCount(allowedChannels = 2, physicalMicCount = 2))
        assertEquals(1, MicArrayConfigurator.computeEffectiveMicCount(allowedChannels = 2, physicalMicCount = 0))

        val hw = MicHardwareInfo(
            physicalMicCount = 3,
            supportsUnprocessed = true,
            nativeSampleRateHz = 48_000
        )
        assertEquals(2, MicArrayConfigurator.effectiveMicCount(hw, MicCaptureProfile.STUDIO_MAX))
        assertEquals(1, MicArrayConfigurator.effectiveMicCount(hw, MicCaptureProfile.VOICE_BALANCED))
        assertEquals(2, MicArrayConfigurator.resolveFallbackMicCount(builtinDeviceCount = 1, maxReportedChannels = 2))
        assertEquals(1, MicArrayConfigurator.resolveFallbackMicCount(builtinDeviceCount = 0, maxReportedChannels = 1))
    }

    @Test
    fun deduplicatePhysicalMics_emptyAddressWithCoords_dedupsAgainstNoCoordDuplicate() {
        val rawNodes = listOf(
            RawMicEndpoint(1, AudioDeviceInfo.TYPE_BUILTIN_MIC, MicrophoneInfo.LOCATION_MAINBODY, MicrophoneInfo.DIRECTIONALITY_OMNI, "bottom_mic", "", 0.03f, 0.01f, 0.004f),
            RawMicEndpoint(2, AudioDeviceInfo.TYPE_BUILTIN_MIC, MicrophoneInfo.LOCATION_MAINBODY, MicrophoneInfo.DIRECTIONALITY_OMNI, "  BOTTOM_MIC ", "", 0f, 0f, 0f)
        )
        val deduped = MicArrayConfigurator.deduplicatePhysicalMics(rawNodes)
        assertEquals(listOf(1), deduped.map { it.id })
    }

    @Test
    fun resolveSceneDirectionParams_matchesExpectedDirectionAndFieldDimension() {
        val meeting = MicArrayConfigurator.resolveSceneDirectionParams(RecordingScene.MEETING)
        assertEquals(MicrophoneDirection.MIC_DIRECTION_UNSPECIFIED, meeting.first)
        assertEquals(-1.0f, meeting.second, 1e-6f)

        val nearField = MicArrayConfigurator.resolveSceneDirectionParams(RecordingScene.NEAR_FIELD)
        assertEquals(MicrophoneDirection.MIC_DIRECTION_TOWARDS_USER, nearField.first)
        assertEquals(0.5f, nearField.second, 1e-6f)

        val auto = MicArrayConfigurator.resolveSceneDirectionParams(RecordingScene.AUTO)
        assertEquals(MicrophoneDirection.MIC_DIRECTION_UNSPECIFIED, auto.first)
        assertEquals(0.0f, auto.second, 1e-6f)
    }
}
