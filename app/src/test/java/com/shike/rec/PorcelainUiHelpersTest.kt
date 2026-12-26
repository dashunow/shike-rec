package com.shike.rec

import android.net.TestStubUri
import android.net.Uri
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PorcelainUiHelpersTest {

    private fun allocateStubUri(): Uri {
        val field = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe")
        field.isAccessible = true
        val unsafe = field.get(null)
        val allocateMethod = unsafe.javaClass.getMethod("allocateInstance", Class::class.java)
        return allocateMethod.invoke(unsafe, TestStubUri::class.java) as Uri
    }

    @Test
    fun waveformScrubController_cancelNeverCommits_andUpCommitsOnce() {
        val previews = mutableListOf<Float>()
        val commits = mutableListOf<Float>()
        var cancelCount = 0

        val controller = WaveformScrubController(
            onPreview = { previews.add(it) },
            onCommit = { commits.add(it) },
            onCancel = { cancelCount++ }
        )

        // 1) Cancelled scrub: DOWN -> MOVE -> CANCEL
        assertEquals(0.20f, controller.onDown(0.20f), 1e-6f)
        assertTrue(controller.isScrubbing)
        assertFalse(
            "External progress sync must be ignored while scrubbing",
            controller.syncExternalProgress(0.85f)
        )
        assertEquals(0.55f, controller.onMove(0.55f), 1e-6f)

        controller.onCancel()
        assertFalse(controller.isScrubbing)
        assertEquals(1, cancelCount)
        assertTrue("Cancelled scrub must NEVER invoke onCommit", commits.isEmpty())
        assertEquals(listOf(0.20f, 0.55f), previews)

        // External sync resumes working after cancel
        assertTrue(controller.syncExternalProgress(0.10f))
        assertEquals(0.10f, controller.currentProgress, 1e-6f)

        // 2) Normal scrub: DOWN -> MOVE -> UP (with out-of-range clamping)
        previews.clear()
        controller.onDown(0.30f)
        controller.onMove(0.60f)
        val committed = controller.onUp(1.25f)
        assertEquals(1.0f, committed, 1e-6f)
        assertFalse(controller.isScrubbing)
        assertEquals(listOf(1.0f), commits)
        assertEquals(listOf(0.30f, 0.60f, 1.0f), previews)

        // Duplicate UP without active scrub must not commit again
        controller.onUp(0.50f)
        assertEquals(listOf(1.0f), commits)
    }

    @Test
    fun waveformScrubController_handlesNaNAndAccessibilityProgress() {
        val commits = mutableListOf<Float>()
        val controller = WaveformScrubController(onCommit = { commits.add(it) })

        assertEquals(0f, controller.onDown(Float.NaN), 1e-6f)
        controller.resetScrubbing()
        assertFalse(controller.isScrubbing)

        assertEquals(0.75f, controller.setAccessibilityProgress(0.75f), 1e-6f)
        assertEquals(listOf(0.75f), commits)
    }

    @Test
    fun recordingsRowMapper_mapsMetadataBadgesAndFiltersByNameOrDate() {
        val uri = allocateStubUri()
        val ts1 = 1_700_000_000L
        val ts2 = 1_700_100_000L
        val items = listOf(
            RecordingItem(
                uri = uri,
                displayName = "BoardMeeting_精修.wav",
                dateAddedSec = ts1,
                durationMs = 65_000L,
                sizeBytes = 2_097_152L,
                isLegacyFile = false,
                mimeType = "audio/wav"
            ),
            RecordingItem(
                uri = uri,
                displayName = "QuickNote.m4a",
                dateAddedSec = ts2,
                durationMs = 0L,
                sizeBytes = 512L,
                isLegacyFile = true,
                mimeType = "audio/mp4"
            )
        )

        val models = RecordingsRowMapper.mapItems(items, Locale.US)
        assertEquals(2, models.size)

        val first = models[0]
        assertTrue(first.isRefined)
        assertEquals("精修 · WAV", first.badgeText)
        assertEquals("01:05", first.baseDurationText)
        assertTrue(first.metaText.contains("01:05"))
        assertTrue(first.metaText.contains("2.0M"))

        val second = models[1]
        assertFalse(second.isRefined)
        assertEquals("M4A", second.badgeText)
        assertEquals("--:--", second.baseDurationText)
        assertTrue(second.metaText.contains("--:--"))
        assertTrue(second.metaText.contains("512B"))

        assertEquals(2, RecordingsRowMapper.filterRows(models, "   ", Locale.US).size)
        assertEquals(listOf(first), RecordingsRowMapper.filterRows(models, "board", Locale.US))

        val secondDate = SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(ts2 * 1000L))
        assertEquals(listOf(second), RecordingsRowMapper.filterRows(models, secondDate, Locale.US))
        assertTrue(RecordingsRowMapper.filterRows(models, "no_match", Locale.US).isEmpty())
    }

    @Test
    fun computeBottomPickerOffsetY_addsPositiveNavInsetAndClampsNegative() {
        assertEquals(112, computeBottomPickerOffsetY(baseOffsetPx = 112, navInsetBottomPx = 0))
        assertEquals(160, computeBottomPickerOffsetY(baseOffsetPx = 112, navInsetBottomPx = 48))
        assertEquals(112, computeBottomPickerOffsetY(baseOffsetPx = 112, navInsetBottomPx = -24))
    }

    @Test
    fun specOptionTypeAlias_remainsCompatibleWithPorcelainDialogsSpecOption() {
        val aliasOpt: SpecOption<ArchiveFormat> = SpecOption(ArchiveFormat.WAV, "WAV", "无损")
        val nestedOpt = PorcelainDialogs.SpecOption(ArchiveFormat.WAV, "WAV", "无损")
        assertEquals(nestedOpt, aliasOpt)
    }
}
