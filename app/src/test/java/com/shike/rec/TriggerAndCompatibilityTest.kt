package com.shike.rec

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TriggerAndCompatibilityTest {

    private class FakeScheduler : KeyEventTriggerEngine.Scheduler {
        var nowMs = 5_000L
        private data class Task(val runAt: Long, val action: () -> Unit, var cancelled: Boolean = false)
        private val tasks = mutableListOf<Task>()

        override fun postDelayed(delayMs: Long, action: () -> Unit): KeyEventTriggerEngine.Cancellable {
            val item = Task(nowMs + delayMs, action)
            tasks.add(item)
            return object : KeyEventTriggerEngine.Cancellable {
                override fun cancel() {
                    item.cancelled = true
                }
            }
        }

        fun advanceBy(deltaMs: Long) {
            nowMs += deltaMs
            while (true) {
                val next = tasks.filter { !it.cancelled && it.runAt <= nowMs }.minByOrNull { it.runAt } ?: break
                next.cancelled = true
                next.action()
            }
        }
    }

    @Test
    fun keyEventTriggerEngine_modeSwitchCancelsDetectorAndPreservesSharedCooldown() {
        val scheduler = FakeScheduler()
        val events = mutableListOf<String>()
        val waitingStates = mutableListOf<Pair<Boolean, Long>>()
        val engine = KeyEventTriggerEngine(
            scheduler = scheduler,
            clockMs = { scheduler.nowMs },
            onTrigger = { events.add("TRIGGER") },
            onSinglePressFallback = { events.add("FALLBACK:$it") },
            onLongPressWaitingChanged = { waiting, ms -> waitingStates.add(waiting to ms) }
        )

        val longUpCfg = KeyEventTriggerEngine.Config(
            enabled = true,
            mode = TriggerMode.VOLUME_UP_LONG_PRESS,
            longPressThresholdMs = 600L,
            cooldownMs = 800L
        )
        val doubleDownCfg = KeyEventTriggerEngine.Config(
            enabled = true,
            mode = TriggerMode.VOLUME_DOWN_DOUBLE_PRESS,
            doublePressWindowMs = 450L,
            cooldownMs = 800L
        )

        // Start long press on VOLUME_UP, then switch mode mid-hold
        assertTrue(engine.onKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_UP, 0, false, longUpCfg))
        assertEquals(listOf(true to 600L), waitingStates)
        scheduler.advanceBy(200L)

        // First press of VOLUME_DOWN_DOUBLE_PRESS triggers reset() on prior detector
        assertFalse(engine.onKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_DOWN, 0, false, doubleDownCfg))
        assertEquals(listOf(true to 600L, false to 0L), waitingStates)

        // Advancing past original long-press threshold must NOT fire stale long press
        scheduler.advanceBy(500L)
        assertTrue(events.isEmpty())

        // Fresh double press on VOLUME_DOWN triggers
        scheduler.advanceBy(500L)
        assertFalse(engine.onKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_DOWN, 0, false, doubleDownCfg))
        scheduler.advanceBy(60L)
        assertFalse(engine.onKeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_VOLUME_DOWN, 0, false, doubleDownCfg))
        scheduler.advanceBy(120L)
        assertTrue(engine.onKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_DOWN, 0, false, doubleDownCfg))
        assertTrue(engine.onKeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_VOLUME_DOWN, 0, false, doubleDownCfg))
        assertEquals(listOf("TRIGGER"), events)

        // Shared cooldown gate blocks immediate trigger in another mode (VOLUME_UP_DOWN_COMBO)
        val pairCfg = KeyEventTriggerEngine.Config(
            enabled = true,
            mode = TriggerMode.VOLUME_UP_DOWN_COMBO,
            cooldownMs = 800L,
            comboWindowMs = 600L
        )
        scheduler.advanceBy(150L)
        assertFalse(engine.onKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_UP, 0, false, pairCfg))
        assertFalse(engine.onKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_DOWN, 0, false, pairCfg))
        assertEquals(listOf("TRIGGER"), events)
    }

    @Test
    fun audioDspProcessor_partialSampleCount_handlesEdgeLengthsSafely() {
        val dsp = AudioDspProcessor(sampleRateHz = 48_000, channels = 2)
        val samples = shortArrayOf(1000, -1000, 2000, -2000, 3000, -3000)

        assertEquals(0f, dsp.process(samples, sampleCount = 0), 1e-6f)
        assertEquals(0f, dsp.process(samples, sampleCount = 1), 1e-6f) // < 1 stereo frame
        val amp = dsp.process(samples, sampleCount = 4)
        assertTrue(amp in 0f..1f)
    }
}
