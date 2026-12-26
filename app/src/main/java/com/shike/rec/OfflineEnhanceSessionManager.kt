package com.shike.rec

import android.content.Context
import java.lang.ref.WeakReference

internal fun interface EnhanceRunner {
    fun start(
        attenuationLimitDb: Float,
        cancelToken: OfflineDeepFilterEnhancer.CancelToken,
        callback: OfflineDeepFilterEnhancer.Callback
    )
}

/**
 * 纯 Kotlin 精修会话状态控制器，绑定单调递增 [activeSessionId] 与对应 [OfflineDeepFilterEnhancer.CancelToken]，
 * 隔离过期工作线程的延迟回调并支持 JVM 单元测试确定性驱动。
 */
internal class EnhanceSessionController {

    private val lock = Any()

    @Volatile
    var isRunning: Boolean = false
        private set

    private var activeSessionId: Long = 0L
    private var displayName: String = ""
    private var targetExt: String = "m4a"
    private var lastPercent: Int = 0
    private var lastStage: String = ""
    private var cancelToken: OfflineDeepFilterEnhancer.CancelToken? = null
    private var pendingToastMessage: String? = null
    private var listenerRef: WeakReference<OfflineEnhanceSessionManager.Listener>? = null

    fun attach(listener: OfflineEnhanceSessionManager.Listener) {
        var bindSnapshot: (() -> Unit)? = null
        var deferredToast: String? = null
        synchronized(lock) {
            listenerRef = WeakReference(listener)
            if (isRunning) {
                val name = displayName
                val ext = targetExt
                val pct = lastPercent
                val stage = lastStage
                val cancelled = cancelToken?.isCancelled == true
                bindSnapshot = {
                    listener.onBindActiveDialog(
                        displayName = name,
                        targetExt = ext,
                        percent = pct,
                        stageLabel = stage,
                        isCancelled = cancelled
                    )
                }
            } else {
                val pending = pendingToastMessage
                if (!pending.isNullOrBlank()) {
                    pendingToastMessage = null
                    deferredToast = pending
                }
            }
        }
        bindSnapshot?.invoke()
        deferredToast?.let { listener.onShowDeferredToast(it) }
    }

    fun detach(listener: OfflineEnhanceSessionManager.Listener? = null) {
        synchronized(lock) {
            if (listener == null || listenerRef?.get() === listener) {
                listenerRef = null
            }
        }
    }

    fun requestCancel() {
        val token = synchronized(lock) { cancelToken }
        token?.cancel()
    }

    fun cancelAndClear() {
        val token: OfflineDeepFilterEnhancer.CancelToken?
        synchronized(lock) {
            token = cancelToken
            activeSessionId++
            isRunning = false
            cancelToken = null
            pendingToastMessage = null
            listenerRef = null
        }
        token?.cancel()
    }

    fun start(
        displayName: String,
        targetExt: String,
        attenuationLimitDb: Float = 50f,
        runner: EnhanceRunner
    ): Boolean {
        val sessionId: Long
        val token: OfflineDeepFilterEnhancer.CancelToken
        val listener: OfflineEnhanceSessionManager.Listener?
        synchronized(lock) {
            if (isRunning) return false
            activeSessionId++
            sessionId = activeSessionId
            token = OfflineDeepFilterEnhancer.CancelToken()
            this.displayName = displayName
            this.targetExt = targetExt
            this.lastPercent = 0
            this.lastStage = "准备中"
            this.cancelToken = token
            this.isRunning = true
            listener = listenerRef?.get()
        }

        listener?.onBindActiveDialog(
            displayName = displayName,
            targetExt = targetExt,
            percent = 0,
            stageLabel = "准备中",
            isCancelled = false
        )

        runner.start(
            attenuationLimitDb = attenuationLimitDb,
            cancelToken = token,
            callback = object : OfflineDeepFilterEnhancer.Callback {
                override fun onProgress(percent: Int, stageLabel: String) {
                    dispatchProgress(sessionId, token, percent, stageLabel)
                }

                override fun onSuccess(outputDisplayName: String) {
                    dispatchSuccess(sessionId, outputDisplayName)
                }

                override fun onError(message: String) {
                    dispatchError(sessionId, token, message)
                }
            }
        )
        return true
    }

    private fun dispatchProgress(
        sessionId: Long,
        token: OfflineDeepFilterEnhancer.CancelToken,
        percent: Int,
        stageLabel: String
    ) {
        val listener = synchronized(lock) {
            if (sessionId != activeSessionId || token.isCancelled) return
            lastPercent = percent
            if (stageLabel.isNotBlank()) {
                lastStage = stageLabel
            }
            listenerRef?.get()
        } ?: return
        listener.onEnhanceProgress(percent, stageLabel)
    }

    private fun dispatchSuccess(sessionId: Long, outputDisplayName: String) {
        val listener = synchronized(lock) {
            if (sessionId != activeSessionId) return
            isRunning = false
            cancelToken = null
            val activeListener = listenerRef?.get()
            if (activeListener == null) {
                pendingToastMessage = "已保存：$outputDisplayName"
            }
            activeListener
        }
        listener?.onEnhanceFinished(
            successName = outputDisplayName,
            errorMsg = null,
            isCancelMessage = false
        )
    }

    private fun dispatchError(
        sessionId: Long,
        token: OfflineDeepFilterEnhancer.CancelToken,
        message: String
    ) {
        val wasCancelled = token.isCancelled
        val msg = if (wasCancelled) "已取消精修" else "精修失败：$message"
        val listener = synchronized(lock) {
            if (sessionId != activeSessionId) return
            isRunning = false
            cancelToken = null
            val activeListener = listenerRef?.get()
            if (activeListener == null && !wasCancelled) {
                pendingToastMessage = msg
            }
            activeListener
        }
        listener?.onEnhanceFinished(
            successName = null,
            errorMsg = msg,
            isCancelMessage = wasCancelled
        )
    }
}

/**
 * 进程级离线 AI 精修任务会话管理器：
 * 支持配置变更（如旋转屏幕、深浅色切换）后重新挂载进度弹窗并保留状态；
 * 若完成时 UI 暂不可用，缓存提示语在下次挂载时补发。
 */
internal object OfflineEnhanceSessionManager {

    interface Listener {
        fun onBindActiveDialog(
            displayName: String,
            targetExt: String,
            percent: Int,
            stageLabel: String,
            isCancelled: Boolean
        )

        fun onShowDeferredToast(message: String)
        fun onEnhanceProgress(percent: Int, stageLabel: String)
        fun onEnhanceFinished(
            successName: String?,
            errorMsg: String?,
            isCancelMessage: Boolean
        )
    }

    private val controller = EnhanceSessionController()

    val isRunning: Boolean
        get() = controller.isRunning

    fun attach(listener: Listener) = controller.attach(listener)

    fun detach(listener: Listener? = null) = controller.detach(listener)

    fun requestCancel() = controller.requestCancel()

    fun cancelAndClear() = controller.cancelAndClear()

    fun start(
        context: Context,
        item: RecordingItem,
        attenuationLimitDb: Float = 50f
    ): Boolean {
        val sourceFormat = RecordingStorage.inferFormat(item.displayName, item.mimeType)
        val ext = OfflineDeepFilterEnhancer.targetFormatFor(sourceFormat).ext
        return startWithRunner(
            displayName = item.displayName,
            targetExt = ext,
            attenuationLimitDb = attenuationLimitDb
        ) { limitDb, token, callback ->
            OfflineDeepFilterEnhancer.enhanceAsync(
                context = context,
                item = item,
                attenuationLimitDb = limitDb,
                cancelToken = token,
                callback = callback
            )
        }
    }

    internal fun startWithRunner(
        displayName: String,
        targetExt: String,
        attenuationLimitDb: Float = 50f,
        runner: EnhanceRunner
    ): Boolean = controller.start(
        displayName = displayName,
        targetExt = targetExt,
        attenuationLimitDb = attenuationLimitDb,
        runner = runner
    )
}
