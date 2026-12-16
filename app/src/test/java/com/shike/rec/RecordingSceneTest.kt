package com.shike.rec

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingSceneTest {

    @Test
    fun recordingScene_ordinalsMetadataAndInitialDetectedSceneMatchContract() {
        assertEquals(3, RecordingScene.entries.size)
        for (scene in RecordingScene.entries) {
            assertEquals(scene.ordinal, scene.sceneOrdinal)
            assertTrue("label 不应为空: $scene", scene.label.isNotBlank())
            assertTrue("shortLabel 不应为空: $scene", scene.shortLabel.isNotBlank())
            assertTrue("summary 不应为空: $scene", scene.summary.isNotBlank())
        }

        assertEquals(DetectedScene.ANALYZING, RecordingScene.AUTO.initialDetectedScene())
        assertEquals(DetectedScene.MEETING, RecordingScene.MEETING.initialDetectedScene())
        assertEquals(DetectedScene.NEAR_FIELD, RecordingScene.NEAR_FIELD.initialDetectedScene())
    }

    @Test
    fun detectedScene_codesAndFromCodeFallbackAreSafe() {
        assertEquals(3, DetectedScene.entries.size)
        for (scene in DetectedScene.entries) {
            assertEquals(scene.ordinal, scene.code)
            assertEquals(scene, DetectedScene.fromCode(scene.code))
            assertTrue("shortLabel 不应为空: $scene", scene.shortLabel.isNotBlank())
        }

        // 越界与非法编码安全回退到 ANALYZING
        assertEquals(DetectedScene.ANALYZING, DetectedScene.fromCode(-1))
        assertEquals(DetectedScene.ANALYZING, DetectedScene.fromCode(3))
        assertEquals(DetectedScene.ANALYZING, DetectedScene.fromCode(99))
        assertEquals(DetectedScene.ANALYZING, DetectedScene.fromCode(Int.MIN_VALUE))
        assertEquals(DetectedScene.ANALYZING, DetectedScene.fromCode(Int.MAX_VALUE))
    }
}
