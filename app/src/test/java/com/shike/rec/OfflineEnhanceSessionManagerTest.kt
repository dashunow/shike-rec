package com.shike.rec

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OfflineEnhanceSessionManagerTest {

    private class RecordingListener : OfflineEnhanceSessionManager.Listener {
        val boundSnapshots = mutableListOf<String>()
        val deferredToasts = mutableListOf<String>()
        val progressEvents = mutableListOf<Pair<Int, String>>()
        val finishedEvents = mutableListOf<Triple<String?, String?, Boolean>>()

        override fun onBindActiveDialog(
            displayName: String,
            targetExt: String,
            percent: Int,
            stageLabel: String,
            isCancelled: Boolean
        ) {
            boundSnapshots.add("$displayName|$targetExt|$percent|$stageLabel|$isCancelled")
        }

        override fun onShowDeferredToast(message: String) {
            deferredToasts.add(message)
        }

        override fun onEnhanceProgress(percent: Int, stageLabel: String) {
            progressEvents.add(percent to stageLabel)
        }

        override fun onEnhanceFinished(
            successName: String?,
            errorMsg: String?,
            isCancelMessage: Boolean
        ) {
            finishedEvents.add(Triple(successName, errorMsg, isCancelMessage))
        }
    }

    @Test
    fun staleCallbacksAfterCancelAndClear_neverCorruptImmediateSecondSession() {
        val controller = EnhanceSessionController()
        val firstListener = RecordingListener()
        val secondListener = RecordingListener()

        var staleToken: OfflineDeepFilterEnhancer.CancelToken? = null
        var staleCallback: OfflineDeepFilterEnhancer.Callback? = null
        var activeCallback: OfflineDeepFilterEnhancer.Callback? = null

        controller.attach(firstListener)
        assertTrue(
            controller.start("clip1.wav", "wav", attenuationLimitDb = 45f) { _, token, callback ->
                staleToken = token
                staleCallback = callback
            }
        )
        assertTrue(controller.isRunning)

        // Cancel & clear (simulating Activity destroy/dismiss) then immediately start session 2
        controller.cancelAndClear()
        assertFalse(controller.isRunning)
        assertTrue(staleToken!!.isCancelled)

        controller.attach(secondListener)
        assertTrue(
            controller.start("clip2.m4a", "m4a", attenuationLimitDb = 50f) { _, _, callback ->
                activeCallback = callback
            }
        )
        assertTrue(controller.isRunning)

        // Delayed callbacks from cancelled session 1 arrive after session 2 started
        staleCallback!!.onProgress(80, "旧会话阶段")
        staleCallback!!.onError("旧线程中断")
        staleCallback!!.onSuccess("clip1_精修.wav")

        assertTrue("Session 2 must remain running despite stale callbacks", controller.isRunning)
        assertTrue(secondListener.progressEvents.isEmpty())
        assertTrue(secondListener.finishedEvents.isEmpty())
        assertTrue(secondListener.deferredToasts.isEmpty())

        // Session 2 completes normally
        activeCallback!!.onProgress(65, "AI 降噪中")
        activeCallback!!.onSuccess("clip2_精修.m4a")

        assertFalse(controller.isRunning)
        assertEquals(listOf(65 to "AI 降噪中"), secondListener.progressEvents)
        assertEquals(listOf(Triple("clip2_精修.m4a", null, false)), secondListener.finishedEvents)
    }

    @Test
    fun requestCancel_reportsCancelledToastMessage_andSuppressesDeferredErrorToastWhenDetached() {
        val controller = EnhanceSessionController()
        val listener = RecordingListener()
        var capturedCallback: OfflineDeepFilterEnhancer.Callback? = null
        var capturedToken: OfflineDeepFilterEnhancer.CancelToken? = null

        controller.attach(listener)
        assertTrue(
            controller.start("meeting.wav", "wav") { _, token, callback ->
                capturedToken = token
                capturedCallback = callback
            }
        )

        // Duplicate start while running must be rejected
        assertFalse(controller.start("other.wav", "wav") { _, _, _ -> })

        controller.requestCancel()
        assertTrue(capturedToken!!.isCancelled)
        capturedCallback!!.onProgress(50, "should_be_ignored")
        capturedCallback!!.onError("worker stopped")

        assertFalse(controller.isRunning)
        assertTrue(listener.progressEvents.isEmpty())
        assertEquals(
            listOf(Triple<String?, String?, Boolean>(null, "已取消精修", true)),
            listener.finishedEvents
        )

        // Also verify detached cancel does not emit a spurious error toast on re-attach
        val reattached = RecordingListener()
        assertTrue(
            controller.start("meeting2.wav", "wav") { _, _, callback ->
                capturedCallback = callback
            }
        )
        controller.detach()
        controller.requestCancel()
        capturedCallback!!.onError("cancelled while detached")
        controller.attach(reattached)
        assertTrue(reattached.deferredToasts.isEmpty())
    }

    @Test
    fun detachedCompletionAndReattach_rebindsActiveProgressOrDeliversDeferredToast() {
        val controller = EnhanceSessionController()
        val listenerA = RecordingListener()
        val listenerB = RecordingListener()
        var capturedCallback: OfflineDeepFilterEnhancer.Callback? = null

        controller.attach(listenerA)
        controller.start("voice.ogg", "ogg") { _, _, callback ->
            capturedCallback = callback
        }
        capturedCallback!!.onProgress(42, "DeepFilter 推理中")

        // Detach old UI and re-attach new UI (e.g. configuration change)
        controller.detach(listenerA)
        controller.attach(listenerB)
        assertEquals(
            listOf("voice.ogg|ogg|42|DeepFilter 推理中|false"),
            listenerB.boundSnapshots
        )

        // Detach again before completion -> deferred toast delivered on next attach
        controller.detach(listenerB)
        capturedCallback!!.onSuccess("voice_精修.ogg")
        assertFalse(controller.isRunning)

        val listenerC = RecordingListener()
        controller.attach(listenerC)
        assertEquals(listOf("已保存：voice_精修.ogg"), listenerC.deferredToasts)

        // Non-cancel failure while detached also queues deferred error toast
        controller.detach(listenerC)
        controller.start("broken.wav", "wav") { _, _, callback ->
            capturedCallback = callback
        }
        capturedCallback!!.onError("编码失败")

        val listenerD = RecordingListener()
        controller.attach(listenerD)
        assertEquals(listOf("精修失败：编码失败"), listenerD.deferredToasts)
    }

    @Test
    fun singletonStartWithRunner_delegatesAndResetsCleanly() {
        OfflineEnhanceSessionManager.cancelAndClear()
        try {
            var callbackRef: OfflineDeepFilterEnhancer.Callback? = null
            val started = OfflineEnhanceSessionManager.startWithRunner(
                displayName = "singleton.m4a",
                targetExt = "m4a",
                attenuationLimitDb = 40f
            ) { _, _, callback ->
                callbackRef = callback
            }
            assertTrue(started)
            assertTrue(OfflineEnhanceSessionManager.isRunning)

            callbackRef!!.onSuccess("singleton_精修.m4a")
            assertFalse(OfflineEnhanceSessionManager.isRunning)
        } finally {
            OfflineEnhanceSessionManager.cancelAndClear()
        }
    }
}
