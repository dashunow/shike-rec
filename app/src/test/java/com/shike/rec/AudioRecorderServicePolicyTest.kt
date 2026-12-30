package com.shike.rec

import android.app.NotificationManager
import androidx.core.app.NotificationCompat
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

class AudioRecorderServicePolicyTest {

    @Test
    fun routeIntentAction_routesStartStopAndIdleGuardsCorrectly() {
        assertEquals(
            RecordingIntentAction.START_RECORDING,
            RecordingStartPolicy.routeIntentAction(
                action = RecordingStartPolicy.ACTION_START_RECORDING,
                isRecording = false
            )
        )
        assertEquals(
            RecordingIntentAction.IGNORE,
            RecordingStartPolicy.routeIntentAction(
                action = RecordingStartPolicy.ACTION_START_RECORDING,
                isRecording = true
            )
        )
        assertEquals(
            RecordingIntentAction.STOP_RECORDING,
            RecordingStartPolicy.routeIntentAction(
                action = RecordingStartPolicy.ACTION_STOP_RECORDING,
                isRecording = true
            )
        )
        assertEquals(
            RecordingIntentAction.STOP_SELF_IF_IDLE,
            RecordingStartPolicy.routeIntentAction(
                action = RecordingStartPolicy.ACTION_STOP_RECORDING,
                isRecording = false
            )
        )

        val unexpectedActions = listOf(null, "", "com.shike.rec.ACTION_UNKNOWN")
        for (action in unexpectedActions) {
            assertEquals(
                RecordingIntentAction.STOP_SELF_IF_IDLE,
                RecordingStartPolicy.routeIntentAction(action = action, isRecording = false)
            )
            assertEquals(
                RecordingIntentAction.IGNORE,
                RecordingStartPolicy.routeIntentAction(action = action, isRecording = true)
            )
        }
    }

    @Test
    fun classifyForegroundStartFailure_distinguishesMicPermissionFromBackgroundRestriction() {
        val securityDecision = RecordingStartPolicy.classifyForegroundStartFailure(
            SecurityException("RECORD_AUDIO missing")
        )
        assertEquals(ForegroundStartFailureKind.MISSING_MIC_PERMISSION, securityDecision.kind)
        assertFalse(
            "Missing mic permission must not show background-restriction recovery notification",
            securityDecision.showBackgroundRecoveryNotification
        )
        assertTrue(securityDecision.errorMessage.contains("麦克风权限"))
        assertFalse(securityDecision.errorMessage.contains("后台"))

        val bgRestrictedDecision = RecordingStartPolicy.classifyForegroundStartFailure(
            IllegalStateException("FGS start not allowed from background")
        )
        assertEquals(ForegroundStartFailureKind.BACKGROUND_RESTRICTED, bgRestrictedDecision.kind)
        assertTrue(bgRestrictedDecision.showBackgroundRecoveryNotification)
        assertTrue(bgRestrictedDecision.errorMessage.contains("后台"))

        val unexpectedDecision = RecordingStartPolicy.classifyForegroundStartFailure(
            IllegalArgumentException("bad notification argument")
        )
        assertEquals(ForegroundStartFailureKind.UNEXPECTED_ERROR, unexpectedDecision.kind)
        assertFalse(unexpectedDecision.showBackgroundRecoveryNotification)
        assertTrue(unexpectedDecision.errorMessage.isNotBlank())
    }

    @Test
    fun recordingNotificationPolicy_enforcesImmediateVisibleStatusBarIconWithoutSilentSuppression() {
        assertNotEquals(
            "必须迁移到新通知渠道 ID，避免覆盖安装后仍沿用系统缓存的 IMPORTANCE_LOW 静默状态",
            RecordingNotificationFactory.LEGACY_QUIET_CHANNEL_ID,
            RecordingNotificationFactory.CHANNEL_ID
        )
        assertEquals(
            NotificationManager.IMPORTANCE_DEFAULT,
            RecordingNotificationFactory.RECORDING_CHANNEL_IMPORTANCE
        )
        assertEquals(
            NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE,
            RecordingNotificationFactory.RECORDING_FOREGROUND_BEHAVIOR
        )
        assertFalse(RecordingNotificationFactory.RECORDING_USE_SILENT_FLAG)
    }

    @Test
    fun statusBarAndHeadsetVectorDrawables_areValidAndFollowSystemUiConstraints() {
        val androidNs = "http://schemas.android.com/apk/res/android"
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }

        val statIconFile = resolveMainFile("res/drawable/ic_stat_recording.xml")
        assertTrue("缺少状态栏录音图标: ${statIconFile.path}", statIconFile.isFile)
        val statRaw = statIconFile.readText(Charsets.UTF_8)
        assertFalse(
            "状态栏图标由远端 SystemUI 渲染，禁止引用 @color/ 主题资源",
            statRaw.contains("@color/")
        )
        val statDoc = factory.newDocumentBuilder().parse(statIconFile)
        val statPaths = statDoc.getElementsByTagName("path")
        assertTrue("状态栏图标应包含至少 2 个 path（麦克风 + 录音点）", statPaths.length >= 2)
        for (i in 0 until statPaths.length) {
            val el = statPaths.item(i) as Element
            val fill = el.getAttributeNS(androidNs, "fillColor").ifEmpty { el.getAttribute("android:fillColor") }
            assertTrue(
                "状态栏图标 fillColor 必须为纯白 (#FFFFFF / #FFFFFFFF)，实际为: $fill",
                fill.equals("#FFFFFF", ignoreCase = true) || fill.equals("#FFFFFFFF", ignoreCase = true)
            )
            val data = el.getAttributeNS(androidNs, "pathData").ifEmpty { el.getAttribute("android:pathData") }
            assertTrue("状态栏图标 pathData 不能为空", data.isNotBlank())
        }

        val headsetIconFile = resolveMainFile("res/drawable/ic_route_headset.xml")
        assertTrue("缺少耳机路由图标: ${headsetIconFile.path}", headsetIconFile.isFile)
        val headsetDoc = factory.newDocumentBuilder().parse(headsetIconFile)
        val headsetPaths = headsetDoc.getElementsByTagName("path")
        assertTrue("耳机图标应包含至少 2 个 path", headsetPaths.length >= 2)
    }

    private fun resolveMainFile(relativePath: String): File {
        val direct = File("src/main/$relativePath")
        if (direct.exists()) return direct
        val fromRoot = File("app/src/main/$relativePath")
        if (fromRoot.exists()) return fromRoot
        throw AssertionError("找不到目标文件: $relativePath (user.dir=${System.getProperty("user.dir")})")
    }
}
