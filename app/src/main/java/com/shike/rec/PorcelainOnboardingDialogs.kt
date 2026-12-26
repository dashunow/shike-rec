package com.shike.rec

import android.app.Dialog
import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.widget.NestedScrollView

internal object PorcelainOnboardingDialogs {

    fun showFirstLaunchOfflineNoticeDialog(
        context: Context,
        isZeroNetVerified: Boolean,
        onOpenDoc: (LegalDocType) -> Unit,
        onAgree: () -> Unit,
        onExit: () -> Unit
    ): Dialog {
        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val root = PorcelainDialogs.inflateDialogView(context, R.layout.dialog_porcelain_onboarding)
        dialog.setContentView(root)
        dialog.setCancelable(false)
        dialog.setCanceledOnTouchOutside(false)

        val dotZeroNet = root.findViewById<View>(R.id.dotOnboardingZeroNet)
        val tvZeroNetStatus = root.findViewById<TextView>(R.id.tvOnboardingZeroNetStatus)
        val scrollBody = root.findViewById<NestedScrollView>(R.id.scrollOnboardingBody)

        dotZeroNet.setBackgroundResource(R.drawable.bg_dot_ready)
        tvZeroNetStatus.text = if (isZeroNetVerified) {
            "本机权限自检通过：无 INTERNET 联网权限"
        } else {
            "纯本地架构：未申请任何联网权限"
        }

        root.findViewById<TextView>(R.id.btnOnboardingTerms).setOnClickListener {
            onOpenDoc(LegalDocType.TERMS_OF_USE)
        }
        root.findViewById<TextView>(R.id.btnOnboardingPrivacy).setOnClickListener {
            onOpenDoc(LegalDocType.PRIVACY_OFFLINE)
        }
        root.findViewById<TextView>(R.id.btnOnboardingLicenses).setOnClickListener {
            onOpenDoc(LegalDocType.OPEN_SOURCE_NOTICES)
        }
        root.findViewById<TextView>(R.id.btnOnboardingExit).setOnClickListener {
            dialog.dismiss()
            onExit()
        }
        root.findViewById<TextView>(R.id.btnOnboardingAgree).setOnClickListener {
            dialog.dismiss()
            onAgree()
        }

        val overflowHeight = applyOnboardingOverflowLayout(context, root, scrollBody)
        PorcelainDialogs.configureCenteredWindow(dialog, dimAmount = 0.28f, showSoftInput = false)
        if (overflowHeight != null) {
            dialog.window?.let { win ->
                val lp = win.attributes
                lp.height = overflowHeight
                win.attributes = lp
            }
        }
        dialog.show()
        return dialog
    }

    private fun applyOnboardingOverflowLayout(
        context: Context,
        root: View,
        scrollBody: NestedScrollView
    ): Int? {
        val dm = context.resources.displayMetrics
        val maxDialogHeight = (dm.heightPixels * 0.84f).toInt()
        root.measure(
            View.MeasureSpec.makeMeasureSpec(dm.widthPixels, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val isOverflowing = root.measuredHeight > maxDialogHeight
        val card = (root as? ViewGroup)?.getChildAt(0)
        val scrollLp = scrollBody.layoutParams as? LinearLayout.LayoutParams
        if (isOverflowing) {
            card?.layoutParams = card?.layoutParams?.apply {
                height = ViewGroup.LayoutParams.MATCH_PARENT
            }
            if (scrollLp != null) {
                scrollLp.height = 0
                scrollLp.weight = 1f
                scrollBody.layoutParams = scrollLp
            }
            return maxDialogHeight
        }
        card?.layoutParams = card?.layoutParams?.apply {
            height = ViewGroup.LayoutParams.WRAP_CONTENT
        }
        if (scrollLp != null) {
            scrollLp.height = LinearLayout.LayoutParams.WRAP_CONTENT
            scrollLp.weight = 0f
            scrollBody.layoutParams = scrollLp
        }
        return null
    }

    fun showLegalDocumentDialog(
        context: Context,
        docType: LegalDocType
    ): Dialog {
        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val root = PorcelainDialogs.inflateDialogView(context, R.layout.dialog_porcelain_legal_doc)
        dialog.setContentView(root)
        dialog.setCancelable(true)
        dialog.setCanceledOnTouchOutside(true)

        root.findViewById<TextView>(R.id.tvLegalDocTitle).text = docType.title
        val tvBody = root.findViewById<TextView>(R.id.tvLegalDocBody)
        tvBody.text = LegalDocs.loadDocumentText(context, docType)
        tvBody.setTextIsSelectable(true)

        root.findViewById<TextView>(R.id.btnLegalDocClose).setOnClickListener { dialog.dismiss() }
        root.findViewById<TextView>(R.id.btnLegalDocConfirmClose).setOnClickListener {
            dialog.dismiss()
        }

        PorcelainDialogs.configureCenteredWindow(dialog, dimAmount = 0.24f, showSoftInput = false)
        dialog.window?.let { win ->
            val lp = win.attributes
            lp.height = (context.resources.displayMetrics.heightPixels * 0.78f).toInt()
            win.attributes = lp
        }
        dialog.show()
        return dialog
    }
}
