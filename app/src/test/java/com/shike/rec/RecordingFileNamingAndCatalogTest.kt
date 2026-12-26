package com.shike.rec

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingFileNamingAndCatalogTest {

    @Test
    fun sanitizeAndBuildFileName_handlesDefaultIllegalCharsDupExtAndFallback() {
        val fixedDate = Date(1_700_000_000_000L)
        val expectedStamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(fixedDate)

        // Default timestamp filename
        assertEquals(
            "ShiKe_${expectedStamp}.m4a",
            RecordingFileNaming.buildFileName(ArchiveFormat.M4A, null, fixedDate)
        )
        assertEquals(
            "ShiKe_${expectedStamp}.wav",
            RecordingFileNaming.buildFileName(ArchiveFormat.WAV, "   ", fixedDate)
        )

        // Illegal chars replaced cleanly
        assertEquals("a_b_c_d_", RecordingFileNaming.sanitizeBaseName(".. a/b:c*d? "))
        assertEquals(
            "a_b_c_d_.ogg",
            RecordingFileNaming.buildFileName(ArchiveFormat.OGG, "a/b:c*d?", fixedDate)
        )

        // Duplicate extension deduplication (case-insensitive)
        assertEquals(
            "notes.wav",
            RecordingFileNaming.buildFileName(ArchiveFormat.WAV, "notes.WAV", fixedDate)
        )

        // Dots-only / blank after sanitization falls back to ShiKe_<millis>
        assertEquals(
            "ShiKe_${fixedDate.time}.m4a",
            RecordingFileNaming.buildFileName(ArchiveFormat.M4A, "...", fixedDate)
        )
    }

    @Test
    fun resolveRenameTargetDisplayName_andFormatInference() {
        assertEquals(
            "meeting_refined.m4a",
            RecordingFileNaming.resolveRenameTargetDisplayName("old.m4a", "audio/mp4", "meeting_refined.M4A")
        )
        assertEquals(
            "part_1_2.wav",
            RecordingFileNaming.resolveRenameTargetDisplayName("old.wav", "audio/wav", "part/1:2")
        )
        assertNull(
            RecordingFileNaming.resolveRenameTargetDisplayName("old.ogg", "audio/ogg", "...")
        )

        assertTrue(RecordingFileNaming.hasSupportedAudioExtension("clip.M4A"))
        assertTrue(RecordingFileNaming.hasSupportedAudioExtension("clip.wav"))
        assertTrue(RecordingFileNaming.hasSupportedAudioExtension("clip.ogg"))
        assertFalse(RecordingFileNaming.hasSupportedAudioExtension("clip.mp3"))

        assertEquals(ArchiveFormat.WAV, RecordingFileNaming.inferFormat("sample.wav", null))
        assertEquals(ArchiveFormat.WAV, RecordingFileNaming.inferFormat("sample", "audio/x-wav"))
        assertEquals(ArchiveFormat.OGG, RecordingFileNaming.inferFormat("sample.ogg", null))
        assertEquals(ArchiveFormat.M4A, RecordingFileNaming.inferFormat("sample.unknown", "audio/mp4"))

        assertEquals("audio/wav", RecordingFileNaming.inferMimeType("a.wav", "application/octet-stream"))
        assertEquals("audio/flac", RecordingFileNaming.inferMimeType("a.flac", "audio/flac"))
        assertEquals("audio/mp4", RecordingFileNaming.inferMimeType("a.bin", null))
    }

    @Test
    fun recordingSpecCatalog_coversEveryEnumEntryWithNonBlankLabelsAndOptions() {
        for (level in NoiseReductionLevel.entries) {
            assertTrue(RecordingSpecCatalog.conciseNoiseLabel(level).isNotBlank())
        }
        assertEquals(
            NoiseReductionLevel.entries.toSet(),
            RecordingSpecCatalog.noisePickerOptions.map { it.value }.toSet()
        )
        assertEquals(
            NoiseReductionLevel.entries.toSet(),
            RecordingSpecCatalog.noiseRadioOptions.map { it.first }.toSet()
        )

        for (profile in MicCaptureProfile.entries) {
            assertTrue(RecordingSpecCatalog.conciseProfileLabel(profile).isNotBlank())
        }
        assertEquals(
            MicCaptureProfile.entries.toSet(),
            RecordingSpecCatalog.profilePickerOptions.map { it.value }.toSet()
        )
        assertEquals(
            MicCaptureProfile.entries.toSet(),
            RecordingSpecCatalog.profileRadioOptions.map { it.first }.toSet()
        )

        for (format in ArchiveFormat.entries) {
            assertTrue(RecordingSpecCatalog.conciseFormatLabel(format).isNotBlank())
        }
        assertEquals(
            ArchiveFormat.entries.toSet(),
            RecordingSpecCatalog.formatPickerOptions.map { it.value }.toSet()
        )
        assertEquals(
            ArchiveFormat.entries.toSet(),
            RecordingSpecCatalog.formatRadioOptions.map { it.first }.toSet()
        )

        for (scene in RecordingScene.entries) {
            assertTrue(RecordingSpecCatalog.conciseSceneLabel(scene).isNotBlank())
        }
        assertEquals(
            RecordingScene.entries.toSet(),
            RecordingSpecCatalog.scenePickerOptions.map { it.value }.toSet()
        )
        assertEquals(
            RecordingScene.entries.toSet(),
            RecordingSpecCatalog.sceneRadioOptions.map { it.first }.toSet()
        )

        for (detected in DetectedScene.entries) {
            assertTrue(RecordingSpecCatalog.conciseDetectedSceneLabel(detected).isNotBlank())
        }

        for (mode in TriggerMode.entries) {
            assertTrue(mode.shortLabel.isNotBlank())
        }
        assertEquals(
            TriggerMode.entries.toSet(),
            RecordingSpecCatalog.triggerModeRadioOptions.map { it.first }.toSet()
        )
        assertTrue(RecordingSpecCatalog.comboWindowRadioOptions.all { it.first > 0L && it.second.isNotBlank() })
        assertTrue(RecordingSpecCatalog.longPressThresholdRadioOptions.all { it.first > 0L && it.second.isNotBlank() })
    }
}
