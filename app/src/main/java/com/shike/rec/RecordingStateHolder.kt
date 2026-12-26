package com.shike.rec

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicLong

data class RecordingSnapshot(
    val isRecording: Boolean = false,
    val startElapsedRealtime: Long = 0L,
    val activeProfile: MicCaptureProfile? = null,
    val activeEngineLabel: String? = null,
    val activeScene: RecordingScene? = null,
    val detectedScene: DetectedScene = DetectedScene.ANALYZING,
    val amplitudeLevel: Float = 0f,
    val lastSavedName: String? = null,
    val lastError: String? = null
)

internal class RecordingStateStore(
    private val dispatcher: (() -> Unit) -> Unit,
    private val clockMs: () -> Long
) {
    private companion object {
        const val AMPLITUDE_THROTTLE_MS = 60L
    }

    private val listeners = CopyOnWriteArraySet<(RecordingSnapshot) -> Unit>()
    private val startAttemptSeq = AtomicLong(0L)

    @Volatile
    private var lastAmplitudeDispatchMs = -1L

    @Volatile
    var snapshot: RecordingSnapshot = RecordingSnapshot()
        private set

    fun isRecordingNow(): Boolean = snapshot.isRecording

    fun currentStartAttemptSeq(): Long = startAttemptSeq.get()

    fun nextStartAttemptSeq(): Long = startAttemptSeq.incrementAndGet()

    fun update(transform: (RecordingSnapshot) -> RecordingSnapshot) {
        synchronized(this) {
            val updated = transform(snapshot)
            if (!updated.isRecording) {
                lastAmplitudeDispatchMs = -1L
            }
            snapshot = updated
            dispatch(updated)
        }
    }

    fun updateAmplitude(level: Float) {
        val normalized = if (level.isNaN()) 0f else level.coerceIn(0f, 1f)
        val now = clockMs()
        synchronized(this) {
            if (!snapshot.isRecording) return
            if (lastAmplitudeDispatchMs >= 0L && now - lastAmplitudeDispatchMs < AMPLITUDE_THROTTLE_MS) return
            lastAmplitudeDispatchMs = now
            val updated = snapshot.copy(amplitudeLevel = normalized)
            snapshot = updated
            dispatch(updated)
        }
    }

    fun updateDetectedScene(detected: DetectedScene) {
        synchronized(this) {
            if (!snapshot.isRecording || snapshot.detectedScene == detected) return
            val updated = snapshot.copy(detectedScene = detected)
            snapshot = updated
            dispatch(updated)
        }
    }

    fun addListener(listener: (RecordingSnapshot) -> Unit) {
        listeners.add(listener)
        dispatcher {
            if (listeners.contains(listener)) {
                listener(snapshot)
            }
        }
    }

    fun removeListener(listener: (RecordingSnapshot) -> Unit) {
        listeners.remove(listener)
    }

    private fun dispatch(next: RecordingSnapshot) {
        dispatcher {
            listeners.forEach { listener ->
                if (listeners.contains(listener)) {
                    listener(next)
                }
            }
        }
    }
}

object RecordingStateHolder {
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val store = RecordingStateStore(
        dispatcher = { action -> mainHandler.post(action) },
        clockMs = { SystemClock.elapsedRealtime() }
    )

    val snapshot: RecordingSnapshot
        get() = store.snapshot

    fun isRecordingNow(): Boolean = store.isRecordingNow()

    fun currentStartAttemptSeq(): Long = store.currentStartAttemptSeq()

    fun nextStartAttemptSeq(): Long = store.nextStartAttemptSeq()

    fun update(transform: (RecordingSnapshot) -> RecordingSnapshot) = store.update(transform)

    fun updateAmplitude(level: Float) = store.updateAmplitude(level)

    fun updateDetectedScene(detected: DetectedScene) = store.updateDetectedScene(detected)

    fun addListener(listener: (RecordingSnapshot) -> Unit) = store.addListener(listener)

    fun removeListener(listener: (RecordingSnapshot) -> Unit) = store.removeListener(listener)
}
