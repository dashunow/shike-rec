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

object RecordingStateHolder {
    private const val AMPLITUDE_THROTTLE_MS = 60L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<(RecordingSnapshot) -> Unit>()
    private val startAttemptSeq = AtomicLong(0L)

    @Volatile
    private var lastAmplitudeDispatchMs = 0L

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
                lastAmplitudeDispatchMs = 0L
            }
            snapshot = updated
            dispatch(updated)
        }
    }

    fun updateAmplitude(level: Float) {
        val normalized = if (level.isNaN()) 0f else level.coerceIn(0f, 1f)
        val now = SystemClock.elapsedRealtime()
        synchronized(this) {
            if (!snapshot.isRecording) return
            if (now - lastAmplitudeDispatchMs < AMPLITUDE_THROTTLE_MS) return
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
        mainHandler.post { listener(snapshot) }
    }

    fun removeListener(listener: (RecordingSnapshot) -> Unit) {
        listeners.remove(listener)
    }

    private fun dispatch(next: RecordingSnapshot) {
        mainHandler.post {
            listeners.forEach { listener -> listener(next) }
        }
    }
}
