package com.shike.rec

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RecordingStorageAndStateTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun legacyFileRecordingBackend_resolveStorageDir_fallsBackToFilesDirWhenExternalNull() {
        val filesDir = tempFolder.newFolder("internal_files")
        val externalDir = tempFolder.newFolder("external_recordings")

        assertEquals(
            externalDir,
            LegacyFileRecordingBackend.resolveStorageDir(externalDir = externalDir, filesDir = filesDir)
        )
        assertEquals(
            File(filesDir, "Recordings"),
            LegacyFileRecordingBackend.resolveStorageDir(externalDir = null, filesDir = filesDir)
        )
    }

    @Test
    fun mediaStoreRecordingBackend_resolveEffectiveDurationMs_usesFallbackOnlyWhenMissing() {
        var fallbackCalls = 0
        val reported = MediaStoreRecordingBackend.resolveEffectiveDurationMs(12_345L) {
            fallbackCalls++
            99_999L
        }
        assertEquals(12_345L, reported)
        assertEquals(0, fallbackCalls)

        val zeroFallback = MediaStoreRecordingBackend.resolveEffectiveDurationMs(0L) {
            fallbackCalls++
            4_321L
        }
        assertEquals(4_321L, zeroFallback)
        assertEquals(1, fallbackCalls)

        val negativeFallback = MediaStoreRecordingBackend.resolveEffectiveDurationMs(-5L) {
            fallbackCalls++
            7_777L
        }
        assertEquals(7_777L, negativeFallback)
        assertEquals(2, fallbackCalls)
    }

    @Test
    fun recordingStateStore_skipsQueuedDispatchAfterRemoveListener() {
        val queued = ArrayDeque<() -> Unit>()
        var nowMs = 100L
        val store = RecordingStateStore(
            dispatcher = { action -> queued.addLast(action) },
            clockMs = { nowMs }
        )

        val receivedByRemoved = mutableListOf<RecordingSnapshot>()
        val receivedByActive = mutableListOf<RecordingSnapshot>()
        val removedListener: (RecordingSnapshot) -> Unit = { receivedByRemoved.add(it) }
        val activeListener: (RecordingSnapshot) -> Unit = { receivedByActive.add(it) }

        store.addListener(removedListener)
        store.addListener(activeListener)
        // Update before draining initial addListener posts
        store.update { it.copy(isRecording = true, activeScene = RecordingScene.AUTO) }
        // Remove listener before main looper drains queued callbacks
        store.removeListener(removedListener)

        while (queued.isNotEmpty()) {
            queued.removeFirst().invoke()
        }

        assertTrue(
            "Removed listener must never receive queued addListener or update callbacks",
            receivedByRemoved.isEmpty()
        )
        assertFalse(receivedByActive.isEmpty())
        assertTrue(receivedByActive.last().isRecording)
    }

    @Test
    fun recordingStateStore_handlesSequencesAmplitudeThrottlingAndSceneChanges() {
        val queued = ArrayDeque<() -> Unit>()
        var nowMs = 1_000L
        val store = RecordingStateStore(
            dispatcher = { action -> queued.addLast(action) },
            clockMs = { nowMs }
        )

        assertEquals(0L, store.currentStartAttemptSeq())
        assertEquals(1L, store.nextStartAttemptSeq())
        assertEquals(2L, store.nextStartAttemptSeq())
        assertEquals(2L, store.currentStartAttemptSeq())

        // Ignored while idle
        store.updateAmplitude(0.5f)
        store.updateDetectedScene(DetectedScene.MEETING)
        assertEquals(0f, store.snapshot.amplitudeLevel, 1e-6f)
        assertEquals(DetectedScene.ANALYZING, store.snapshot.detectedScene)

        // Start recording
        store.update { it.copy(isRecording = true) }
        assertTrue(store.isRecordingNow())

        // NaN normalized to 0f, >1f clamped to 1f, throttled within 60ms
        store.updateAmplitude(Float.NaN)
        assertEquals(0f, store.snapshot.amplitudeLevel, 1e-6f)

        nowMs += 30L
        store.updateAmplitude(0.9f)
        assertEquals(0f, store.snapshot.amplitudeLevel, 1e-6f) // throttled (<60ms)

        nowMs += 35L
        store.updateAmplitude(1.8f)
        assertEquals(1.0f, store.snapshot.amplitudeLevel, 1e-6f)

        // Scene change dispatches only when value changes
        queued.clear()
        store.updateDetectedScene(DetectedScene.MEETING)
        assertEquals(DetectedScene.MEETING, store.snapshot.detectedScene)
        assertEquals(1, queued.size)

        store.updateDetectedScene(DetectedScene.MEETING)
        assertEquals(1, queued.size)
    }
}
