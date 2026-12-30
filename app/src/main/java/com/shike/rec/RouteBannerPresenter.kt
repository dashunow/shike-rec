package com.shike.rec

import android.app.Activity
import android.content.res.ColorStateList
import android.os.Handler
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.widget.ImageViewCompat

internal class RouteBannerPresenter(
    private val activity: Activity,
    private val mainHandler: Handler
) {

    private lateinit var btnListAudioRoute: LinearLayout
    private lateinit var ivListAudioRouteIcon: ImageView
    private lateinit var tvListAudioRouteLabel: TextView
    private lateinit var pillAudioRouteHint: LinearLayout
    private lateinit var ivAudioRouteHintIcon: ImageView
    private lateinit var tvAudioRouteHintText: TextView

    private val hideRouteHintRunnable = Runnable { hideRouteHintBanner() }

    fun bindViews(root: View) {
        btnListAudioRoute = root.findViewById(R.id.btnListAudioRoute)
        ivListAudioRouteIcon = root.findViewById(R.id.ivListAudioRouteIcon)
        tvListAudioRouteLabel = root.findViewById(R.id.tvListAudioRouteLabel)
        pillAudioRouteHint = root.findViewById(R.id.pillAudioRouteHint)
        ivAudioRouteHintIcon = root.findViewById(R.id.ivAudioRouteHintIcon)
        tvAudioRouteHintText = root.findViewById(R.id.tvAudioRouteHintText)
    }

    fun setupClick(onToggleRoute: () -> Unit) {
        btnListAudioRoute.setOnClickListener { onToggleRoute() }
        PorcelainFormatters.expandTouchTarget(btnListAudioRoute, 48)
    }

    fun syncHeaderAudioRouteUi(
        route: PlaybackAudioRoute,
        displayLabel: String = route.shortLabel,
        nextDisplayLabel: String = ""
    ) {
        val isSpeaker = route == PlaybackAudioRoute.SPEAKER
        btnListAudioRoute.setBackgroundResource(
            if (isSpeaker) R.drawable.bg_porcelain_pill_active else R.drawable.bg_porcelain_pill
        )
        ivListAudioRouteIcon.setImageResource(route.iconResId())
        val tintColor = ContextCompat.getColor(
            activity,
            if (isSpeaker) R.color.porcelain_vermilion else R.color.porcelain_ink_secondary
        )
        ImageViewCompat.setImageTintList(ivListAudioRouteIcon, ColorStateList.valueOf(tintColor))
        tvListAudioRouteLabel.text = displayLabel
        tvListAudioRouteLabel.setTextColor(tintColor)
        btnListAudioRoute.contentDescription =
            if (nextDisplayLabel.isNotBlank() && nextDisplayLabel != displayLabel) {
                "当前${displayLabel}播放，点击切换为${nextDisplayLabel}"
            } else {
                "当前${displayLabel}播放"
            }
    }

    fun showRouteHintBanner(route: PlaybackAudioRoute, message: String) {
        mainHandler.removeCallbacks(hideRouteHintRunnable)
        pillAudioRouteHint.animate().cancel()

        ivAudioRouteHintIcon.setImageResource(route.iconResId())
        val onDarkColor = ContextCompat.getColor(activity, R.color.porcelain_on_dark_btn)
        ImageViewCompat.setImageTintList(ivAudioRouteHintIcon, ColorStateList.valueOf(onDarkColor))
        tvAudioRouteHintText.text = message

        if (pillAudioRouteHint.visibility != View.VISIBLE) {
            pillAudioRouteHint.alpha = 0f
            pillAudioRouteHint.translationY = PorcelainFormatters.dpToPx(activity, 8).toFloat()
            pillAudioRouteHint.visibility = View.VISIBLE
        }
        pillAudioRouteHint.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(160L)
            .setListener(null)
            .start()
        pillAudioRouteHint.announceForAccessibility(message)
        mainHandler.postDelayed(hideRouteHintRunnable, 1800L)
    }

    fun dismissTransientHint() {
        mainHandler.removeCallbacks(hideRouteHintRunnable)
        pillAudioRouteHint.animate().cancel()
        pillAudioRouteHint.visibility = View.GONE
    }

    private fun hideRouteHintBanner() {
        if (pillAudioRouteHint.visibility != View.VISIBLE) return
        pillAudioRouteHint.animate().cancel()
        pillAudioRouteHint.animate()
            .alpha(0f)
            .translationY(PorcelainFormatters.dpToPx(activity, 6).toFloat())
            .setDuration(180L)
            .withEndAction { pillAudioRouteHint.visibility = View.GONE }
            .start()
    }
}
