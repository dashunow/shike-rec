package com.shike.rec

import android.app.Activity
import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.provider.Settings
import android.transition.AutoTransition
import android.transition.TransitionManager
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.google.android.material.materialswitch.MaterialSwitch

internal object SettingsSectionWidgets {

    fun toggleSection(container: LinearLayout, content: View, arrow: ImageView) {
        val expand = content.visibility != View.VISIBLE
        TransitionManager.beginDelayedTransition(
            container,
            AutoTransition().apply { duration = 180L }
        )
        content.visibility = if (expand) View.VISIBLE else View.GONE
        arrow.contentDescription = if (expand) "收起" else "展开"
        arrow.animate()
            .rotation(if (expand) 180f else 0f)
            .setDuration(180L)
            .start()
    }

    fun setSectionExpandedImmediate(content: View, arrow: ImageView, expanded: Boolean) {
        content.visibility = if (expanded) View.VISIBLE else View.GONE
        arrow.contentDescription = if (expanded) "收起" else "展开"
        arrow.rotation = if (expanded) 180f else 0f
    }

    fun applyPorcelainSwitchTint(activity: Activity, sw: MaterialSwitch) {
        val vermilion = ContextCompat.getColor(activity, R.color.porcelain_vermilion)
        val trackOff = ContextCompat.getColor(activity, R.color.porcelain_switch_track_off)
        val thumb = ContextCompat.getColor(activity, R.color.porcelain_switch_thumb)
        val states = arrayOf(
            intArrayOf(android.R.attr.state_checked),
            intArrayOf(-android.R.attr.state_checked)
        )
        sw.trackTintList = ColorStateList(states, intArrayOf(vermilion, trackOff))
        sw.trackDecorationTintList = ColorStateList(states, intArrayOf(vermilion, trackOff))
        sw.thumbTintList = ColorStateList(states, intArrayOf(thumb, thumb))
    }

    fun <T : Any> bindRadioGroup(
        activity: Activity,
        group: RadioGroup,
        options: List<Pair<T, String>>,
        selectedValue: T,
        padStartDp: Int = 8,
        padEndDp: Int = 6,
        guard: (() -> Boolean)? = null,
        onSelected: (T) -> Unit
    ) {
        val primaryText = ContextCompat.getColor(activity, R.color.porcelain_ink_primary)
        val accentTint = ColorStateList.valueOf(ContextCompat.getColor(activity, R.color.porcelain_vermilion))
        val minH = PorcelainFormatters.dpToPx(activity, 44)
        val padStart = PorcelainFormatters.dpToPx(activity, padStartDp)
        val padEnd = PorcelainFormatters.dpToPx(activity, padEndDp)
        val padVert = PorcelainFormatters.dpToPx(activity, 6)

        options.forEach { (value, labelText) ->
            val rb = RadioButton(activity).apply {
                id = View.generateViewId()
                text = labelText
                tag = value
                textSize = 13f
                fontFeatureSettings = "tnum"
                minHeight = minH
                setTextColor(primaryText)
                buttonTintList = accentTint
                setPadding(padStart, padVert, padEnd, padVert)
            }
            group.addView(rb)
            if (value == selectedValue) {
                rb.isChecked = true
            }
        }

        group.setOnCheckedChangeListener { rg, checkedId ->
            if (guard?.invoke() == true) return@setOnCheckedChangeListener
            @Suppress("UNCHECKED_CAST")
            val picked = rg.findViewById<RadioButton>(checkedId)?.tag as? T ?: return@setOnCheckedChangeListener
            onSelected(picked)
        }
    }

    fun checkRadioByTag(group: RadioGroup, targetTag: Any) {
        for (i in 0 until group.childCount) {
            val rb = group.getChildAt(i) as? RadioButton ?: continue
            if (rb.tag == targetTag) {
                if (!rb.isChecked) rb.isChecked = true
                break
            }
        }
    }

    fun openBatteryWhitelist(activity: Activity) {
        if (SystemEnvHelper.isIgnoringBatteryOptimizations(activity)) {
            Toast.makeText(activity, "已在后台白名单", Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${activity.packageName}")
        }
        val launched = runCatching {
            activity.startActivity(intent)
            true
        }.getOrDefault(false)
        if (!launched) {
            PorcelainFormatters.startActivitySafely(
                activity,
                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
                "无法打开电池优化设置"
            )
        }
    }

    fun openAppDetailsSettings(activity: Activity) {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", activity.packageName, null)
        }
        PorcelainFormatters.startActivitySafely(activity, intent, "无法打开应用详情页")
    }
}
