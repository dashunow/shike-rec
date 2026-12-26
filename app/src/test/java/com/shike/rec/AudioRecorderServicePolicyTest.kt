package com.shike.rec

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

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
}
