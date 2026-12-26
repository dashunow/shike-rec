package com.shike.rec

import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.util.TypedValue
import android.view.MotionEvent
import android.view.TouchDelegate
import android.view.View
import android.widget.Toast
import java.util.Locale

internal object PorcelainFormatters {

    private class CompositeTouchDelegate(parentView: View) : TouchDelegate(Rect(), parentView) {
        private val delegates = LinkedHashMap<View, TouchDelegate>()
        private var currentTarget: TouchDelegate? = null

        fun put(target: View, delegate: TouchDelegate) {
            delegates[target] = delegate
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    currentTarget = null
                    val snapshot = delegates.entries.toList()
                    for ((view, delegate) in snapshot) {
                        if (view.visibility != View.VISIBLE || !view.isEnabled) continue
                        if (delegate.onTouchEvent(event)) {
                            currentTarget = delegate
                            return true
                        }
                    }
                    return false
                }
                MotionEvent.ACTION_MOVE -> {
                    return currentTarget?.onTouchEvent(event) ?: false
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val handled = currentTarget?.onTouchEvent(event) ?: false
                    currentTarget = null
                    return handled
                }
                else -> return currentTarget?.onTouchEvent(event) ?: false
            }
        }
    }

    fun expandTouchTarget(target: View, minDp: Int = 48) {
        val parentView = target.parent as? View ?: return
        val alreadyBound = target.getTag(R.id.tag_touch_delegate_bound) != null
        target.setTag(R.id.tag_touch_delegate_bound, minDp)

        if (target.isLaidOut && target.visibility == View.VISIBLE && target.width > 0 && target.height > 0) {
            applyTouchDelegate(target, parentView)
        }
        if (alreadyBound) {
            return
        }
        target.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (target.visibility == View.VISIBLE && target.width > 0 && target.height > 0) {
                parentView.post { applyTouchDelegate(target, parentView) }
            }
        }
    }

    private fun applyTouchDelegate(target: View, parentView: View) {
        if (target.visibility != View.VISIBLE || target.width == 0 || target.height == 0) {
            return
        }
        val minDp = (target.getTag(R.id.tag_touch_delegate_bound) as? Int) ?: return
        val minSizePx = dpToPx(target.context, minDp)
        val rect = Rect()
        target.getHitRect(rect)
        val extraW = ((minSizePx - rect.width()).coerceAtLeast(0)) / 2
        val extraH = ((minSizePx - rect.height()).coerceAtLeast(0)) / 2
        rect.inset(-extraW, -extraH)
        val composite = (parentView.touchDelegate as? CompositeTouchDelegate)
            ?: CompositeTouchDelegate(parentView).also { parentView.touchDelegate = it }
        composite.put(target, TouchDelegate(rect, target))
    }

    fun dpToPx(context: Context, dp: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            dp.toFloat(),
            context.resources.displayMetrics
        ).toInt()
    }

    fun formatHmsDuration(totalSeconds: Long): String {
        val safeSec = totalSeconds.coerceAtLeast(0L)
        val hours = safeSec / 3600L
        val mins = (safeSec % 3600L) / 60L
        val secs = safeSec % 60L
        return String.format(Locale.US, "%02d:%02d:%02d", hours, mins, secs)
    }

    fun formatShortDuration(durationMs: Long): String {
        val totalSec = (durationMs / 1000L).coerceAtLeast(0L)
        val hours = totalSec / 3600L
        val mins = (totalSec % 3600L) / 60L
        val secs = totalSec % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%02d:%02d:%02d", hours, mins, secs)
        } else {
            String.format(Locale.US, "%02d:%02d", mins, secs)
        }
    }

    fun formatConciseSize(bytes: Long): String {
        if (bytes < 1024L) return "${bytes}B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.0fK", kb)
        val mb = kb / 1024.0
        return if (mb >= 100.0) {
            String.format(Locale.US, "%.0fM", mb)
        } else {
            String.format(Locale.US, "%.1fM", mb)
        }
    }

    fun conciseStoragePath(raw: String): String {
        return raw.removePrefix("内部存储/")
            .removePrefix("自定义目录/")
            .trimEnd('/')
            .ifBlank { raw }
    }

    fun startActivitySafely(
        context: Context,
        intent: Intent,
        fallbackError: String = "无法打开系统设置页面"
    ): Boolean {
        return runCatching {
            context.startActivity(intent)
            true
        }.getOrElse {
            Toast.makeText(context, fallbackError, Toast.LENGTH_SHORT).show()
            false
        }
    }
}
