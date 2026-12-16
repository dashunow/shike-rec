package com.shike.rec

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyEventTriggerEngineTest {

    private class FakeScheduler : KeyEventTriggerEngine.Scheduler {
        var nowMs = 1_000L
        private data class Scheduled(val runAt: Long, val action: () -> Unit, var cancelled: Boolean = false)
        private val tasks = mutableListOf<Scheduled>()

        override fun postDelayed(delayMs: Long, action: () -> Unit): KeyEventTriggerEngine.Cancellable {
            val item = Scheduled(nowMs + delayMs, action)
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
                val due = tasks
                    .filter { !it.cancelled && it.runAt <= nowMs }
                    .minByOrNull { it.runAt } ?: break
                due.cancelled = true
                due.action()
            }
        }
    }

    private fun newHarness(
        onWaitingChanged: (Boolean, Long) -> Unit = { _, _ -> },
        shouldTriggerNow: () -> Boolean = { true }
    ): Triple<KeyEventTriggerEngine, FakeScheduler, MutableList<String>> {
        val scheduler = FakeScheduler()
        val events = mutableListOf<String>()
        val engine = KeyEventTriggerEngine(
            scheduler = scheduler,
            clockMs = { scheduler.nowMs },
            onTrigger = { events.add("TRIGGER") },
            onSinglePressFallback = { keyCode -> events.add("FALLBACK:$keyCode") },
            onLongPressWaitingChanged = onWaitingChanged,
            shouldTriggerNow = shouldTriggerNow
        )
        return Triple(engine, scheduler, events)
    }

    @Test
    fun doublePressVolumeUp_triggersAndSwallowsSecondPress() {
        val (engine, scheduler, events) = newHarness()
        val cfg = KeyEventTriggerEngine.Config(enabled = true, mode = TriggerMode.VOLUME_UP_DOUBLE_PRESS)

        // 第 1 次短按完全放行
        assertFalse(engine.onKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_UP, 0, false, cfg))
        scheduler.advanceBy(80L)
        assertFalse(engine.onKeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_VOLUME_UP, 0, false, cfg))
        assertTrue(events.isEmpty())

        // 窗口内第 2 次按下立即吞掉并触发
        scheduler.advanceBy(180L)
        assertTrue(engine.onKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_UP, 0, false, cfg))
        assertTrue(engine.onKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_UP, 1, false, cfg))
        assertTrue(engine.onKeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_VOLUME_UP, 0, false, cfg))
        assertEquals(listOf("TRIGGER"), events)
    }

    @Test
    fun doublePress_singleTapTimeout_earlyRepeat_andCanceledTap_neverFalseTrigger() {
        val (engine, scheduler, events) = newHarness()
        val cfg = KeyEventTriggerEngine.Config(enabled = true, mode = TriggerMode.VOLUME_UP_DOUBLE_PRESS)

        // 1) 单击后超出双击窗口不会触发
        assertFalse(engine.onKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_UP, 0, false, cfg))
        scheduler.advanceBy(70L)
        assertFalse(engine.onKeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_VOLUME_UP, 0, false, cfg))
        scheduler.advanceBy(600L)
        assertFalse(engine.onKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_UP, 0, false, cfg))
        scheduler.advanceBy(70L)
        assertFalse(engine.onKeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_VOLUME_UP, 0, false, cfg))
        assertTrue(events.isEmpty())

        // 清空上一次短按时间窗口
        scheduler.advanceBy(600L)

        // 2) 按下总时长 < 300ms 内出现 repeatCount > 0（连续调音量），独立验证 repeatCount 取消第 1 下记录
        assertFalse(engine.onKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_UP, 0, false, cfg))
        scheduler.advanceBy(120L)
        assertFalse(engine.onKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_UP, 1, false, cfg))
        scheduler.advanceBy(60L) // 总按下仅 180ms (< 300ms)
        assertFalse(engine.onKeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_VOLUME_UP, 0, false, cfg))
        scheduler.advanceBy(100L) // 处于 450ms 窗口内紧接按下也不应误触发
        assertFalse(engine.onKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_UP, 0, false, cfg))
        scheduler.advanceBy(60L)
        assertFalse(engine.onKeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_VOLUME_UP, 0, false, cfg))
        assertTrue(events.isEmpty())

        scheduler.advanceBy(600L)

        // 3) 第 1 下短按抬起时被系统标记 isCanceled = true，不应记录为有效首击
        assertFalse(engine.onKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_UP, 0, false, cfg))
        scheduler.advanceBy(80L)
        assertFalse(engine.onKeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_VOLUME_UP, 0, true, cfg))
        scheduler.advanceBy(120L)
        assertFalse(engine.onKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_UP, 0, false, cfg))
        assertTrue(events.isEmpty())
    }

    @Test
    fun longPress_recoversIfActionUpWasDropped_andRespectsCanceled() {
        val (engine, scheduler, events) = newHarness()
        val cfg = KeyEventTriggerEngine.Config(
            enabled = true,
            mode = TriggerMode.VOLUME_DOWN_LONG_PRESS,
            longPressThresholdMs = 600L
        )

        // 模拟按下但因熄屏丢失 ACTION_UP
        assertTrue(engine.onKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_DOWN, 0, false, cfg))
        scheduler.advanceBy(200L)

        // 再次全新按下，必须能自动复位并正常触发（不能永久卡死）
        assertTrue(engine.onKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_DOWN, 0, false, cfg))
        scheduler.advanceBy(600L)
        assertEquals(listOf("TRIGGER"), events)
        assertTrue(engine.onKeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_VOLUME_DOWN, 0, false, cfg))

        // 短按但被系统取消（isCanceled = true），不应补发音量变化
        scheduler.advanceBy(1000L)
        assertTrue(engine.onKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_DOWN, 0, false, cfg))
        scheduler.advanceBy(100L)
        assertTrue(engine.onKeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_VOLUME_DOWN, 0, true, cfg))
        assertEquals(listOf("TRIGGER"), events)

        // 正常短按放开应补发一次音量减
        scheduler.advanceBy(200L)
        assertTrue(engine.onKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_DOWN, 0, false, cfg))
        scheduler.advanceBy(100L)
        assertTrue(engine.onKeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_VOLUME_DOWN, 0, false, cfg))
        assertEquals(listOf("TRIGGER", "FALLBACK:${KeyEvent.KEYCODE_VOLUME_DOWN}"), events)
    }

    @Test
    fun cooldownAndCallState_blocksTrigger() {
        val (engine, scheduler, events) = newHarness()
        val cfg = KeyEventTriggerEngine.Config(
            enabled = true,
            mode = TriggerMode.VOLUME_UP_DOUBLE_PRESS,
            cooldownMs = 800L
        )

        // 第一次双击成功
        engine.onKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_UP, 0, false, cfg)
        scheduler.advanceBy(50L)
        engine.onKeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_VOLUME_UP, 0, false, cfg)
        scheduler.advanceBy(120L)
        engine.onKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_UP, 0, false, cfg)
        engine.onKeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_VOLUME_UP, 0, false, cfg)
        assertEquals(1, events.size)

        // 800ms 冷却期内再次双击应被忽略
        scheduler.advanceBy(150L)
        engine.onKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_UP, 0, false, cfg)
        scheduler.advanceBy(50L)
        engine.onKeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_VOLUME_UP, 0, false, cfg)
        scheduler.advanceBy(100L)
        assertFalse(engine.onKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_UP, 0, false, cfg))
        assertEquals(1, events.size)

        // 通话中全部放行
        scheduler.advanceBy(1000L)
        val inCallCfg = cfg.copy(inCallOrRinging = true)
        assertFalse(engine.onKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_UP, 0, false, inCallCfg))
        assertEquals(1, events.size)
    }

    @Test
    fun reset_cancelsPendingLongPressAndNotifiesWaitingState() {
        val waitingCallbacks = mutableListOf<Pair<Boolean, Long>>()
        val (engine, scheduler, events) = newHarness(
            onWaitingChanged = { waiting, threshold ->
                waitingCallbacks.add(waiting to threshold)
            }
        )
        val cfg = KeyEventTriggerEngine.Config(
            enabled = true,
            mode = TriggerMode.VOLUME_UP_LONG_PRESS,
            longPressThresholdMs = 600L
        )

        assertTrue(engine.onKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_UP, 0, false, cfg))
        assertEquals(listOf(true to 600L), waitingCallbacks)

        scheduler.advanceBy(250L)
        engine.reset()
        assertEquals(listOf(true to 600L, false to 0L), waitingCallbacks)

        // 超过原长按阈值后不应误触发，残留抬起亦不应误调音量
        scheduler.advanceBy(500L)
        assertTrue(events.isEmpty())
        assertTrue(engine.onKeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_VOLUME_UP, 0, false, cfg))
        assertTrue(events.isEmpty())
    }

    @Test
    fun longPress_abortsAndReleasesWakeLockIfCallStartsMidHold() {
        var allowTrigger = true
        val waitingCallbacks = mutableListOf<Pair<Boolean, Long>>()
        val (engine, scheduler, events) = newHarness(
            onWaitingChanged = { waiting, threshold -> waitingCallbacks.add(waiting to threshold) },
            shouldTriggerNow = { allowTrigger }
        )
        val cfg = KeyEventTriggerEngine.Config(
            enabled = true,
            mode = TriggerMode.VOLUME_UP_LONG_PRESS,
            longPressThresholdMs = 600L
        )

        // 1) 长按过程中进入通话状态且后续收到 UP：立即复位并释放等待状态
        assertTrue(engine.onKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_UP, 0, false, cfg))
        scheduler.advanceBy(200L)
        assertFalse(
            engine.onKeyEvent(
                KeyEvent.ACTION_UP,
                KeyEvent.KEYCODE_VOLUME_UP,
                0,
                false,
                cfg.copy(inCallOrRinging = true)
            )
        )
        scheduler.advanceBy(500L)
        assertTrue(events.isEmpty())
        assertEquals(listOf(true to 600L, false to 0L), waitingCallbacks)

        // 2) 长按等待期间（无后续按键事件）通话打断，定时器到期时 shouldTriggerNow() 拦截触发并复位
        waitingCallbacks.clear()
        allowTrigger = true
        assertTrue(engine.onKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_UP, 0, false, cfg))
        allowTrigger = false
        scheduler.advanceBy(600L)
        assertTrue(events.isEmpty())
        assertEquals(listOf(true to 600L, false to 0L), waitingCallbacks)
    }
}
