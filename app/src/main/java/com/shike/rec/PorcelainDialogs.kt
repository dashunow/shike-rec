package com.shike.rec

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.google.android.material.progressindicator.LinearProgressIndicator
import java.util.Locale

typealias SpecOption<T> = PorcelainDialogs.SpecOption<T>

/**
 * Plan A V1.0 统一暖瓷 / 玄瓷极简弹窗体系外观入口，保持 6 个对外弹窗构建 API 不变，
 * 内部将底部快选面板与首次启动/法律协议弹窗拆分至独立构建器模块。
 */
object PorcelainDialogs {

    data class SpecOption<T>(
        val value: T,
        val title: String,
        val subtitle: String = ""
    )

    class EnhanceDialogHandle(
        val dialog: Dialog,
        private val tvPercent: TextView,
        private val progressBar: LinearProgressIndicator,
        private val tvStage: TextView,
        private val btnCancel: TextView,
        private val targetExt: String
    ) {
        fun updateProgress(percent: Int, stageLabel: String) {
            progressBar.setProgressCompat(percent, true)
            tvPercent.text = "$percent%"
            if (stageLabel.isNotBlank()) {
                tvStage.text = "$stageLabel · 另存 *_精修.$targetExt"
            }
        }

        fun markCancelling() {
            btnCancel.isEnabled = false
            btnCancel.alpha = 0.6f
            btnCancel.text = "取消中..."
            tvStage.text = "正在释放资源..."
        }
    }

    internal fun inflateDialogView(context: Context, layoutResId: Int): View {
        val tempRoot = FrameLayout(context)
        return LayoutInflater.from(context).inflate(layoutResId, tempRoot, false)
    }

    fun <T> showBottomSpecPicker(
        context: Context,
        title: String,
        options: List<SpecOption<T>>,
        selected: T,
        onDismiss: (() -> Unit)? = null,
        onSelect: (T) -> Unit
    ): Dialog = PorcelainPickerDialogBuilder.showBottomSpecPicker(
        context = context,
        title = title,
        options = options,
        selected = selected,
        onDismiss = onDismiss,
        onSelect = onSelect
    )

    fun showRenameDialog(
        context: Context,
        currentDisplayName: String,
        onSave: (newBaseName: String) -> Unit
    ): Dialog {
        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val root = inflateDialogView(context, R.layout.dialog_porcelain_rename)
        dialog.setContentView(root)
        dialog.setCancelable(true)
        dialog.setCanceledOnTouchOutside(true)

        val etInput = root.findViewById<EditText>(R.id.etRenameInput)
        val tvExt = root.findViewById<TextView>(R.id.tvRenameExt)
        val btnCancel = root.findViewById<TextView>(R.id.btnRenameCancel)
        val btnSave = root.findViewById<TextView>(R.id.btnRenameSave)

        val dotIdx = currentDisplayName.lastIndexOf('.')
        val baseName = if (dotIdx > 0) currentDisplayName.substring(0, dotIdx) else currentDisplayName
        val ext = if (dotIdx > 0 && dotIdx < currentDisplayName.lastIndex) {
            "." + currentDisplayName.substring(dotIdx + 1).lowercase(Locale.US)
        } else {
            "." + RecordingStorage.inferFormat(currentDisplayName).ext
        }

        tvExt.text = ext
        etInput.setText(baseName)
        etInput.setSelection(baseName.length)

        fun submitSave() {
            val candidate = etInput.text?.toString()?.trim().orEmpty()
            if (candidate.isBlank()) return
            dialog.dismiss()
            onSave(candidate)
        }

        btnCancel.setOnClickListener { dialog.dismiss() }
        btnSave.setOnClickListener { submitSave() }
        etInput.setOnEditorActionListener { _, actionId, event ->
            val isDone = actionId == EditorInfo.IME_ACTION_DONE ||
                (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            if (isDone) {
                submitSave()
                true
            } else {
                false
            }
        }

        configureCenteredWindow(dialog, dimAmount = 0.24f, showSoftInput = true)
        dialog.show()
        etInput.requestFocus()
        return dialog
    }

    fun showConfirmDialog(
        context: Context,
        title: String,
        message: String,
        confirmText: String = "删除",
        isDanger: Boolean = true,
        onConfirm: () -> Unit
    ): Dialog {
        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val root = inflateDialogView(context, R.layout.dialog_porcelain_confirm)
        dialog.setContentView(root)
        dialog.setCancelable(true)
        dialog.setCanceledOnTouchOutside(true)

        root.findViewById<TextView>(R.id.tvConfirmTitle).text = title
        root.findViewById<TextView>(R.id.tvConfirmMessage).text = message
        val btnAction = root.findViewById<TextView>(R.id.btnConfirmAction)
        btnAction.text = confirmText
        if (isDanger) {
            btnAction.setBackgroundResource(R.drawable.bg_porcelain_btn_vermilion)
            btnAction.setTextColor(ContextCompat.getColor(context, R.color.on_accent_text))
        } else {
            btnAction.setBackgroundResource(R.drawable.bg_porcelain_btn_dark)
            btnAction.setTextColor(ContextCompat.getColor(context, R.color.porcelain_on_dark_btn))
        }

        root.findViewById<TextView>(R.id.btnConfirmCancel).setOnClickListener { dialog.dismiss() }
        btnAction.setOnClickListener {
            dialog.dismiss()
            onConfirm()
        }

        configureCenteredWindow(dialog, dimAmount = 0.24f, showSoftInput = false)
        dialog.show()
        return dialog
    }

    fun showEnhanceProgressDialog(
        context: Context,
        displayName: String,
        targetExt: String,
        onCancelClick: () -> Unit
    ): EnhanceDialogHandle {
        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val root = inflateDialogView(context, R.layout.dialog_ai_enhance)
        dialog.setContentView(root)
        dialog.setCancelable(false)
        dialog.setCanceledOnTouchOutside(false)

        val tvPercent = root.findViewById<TextView>(R.id.tvEnhancePercent)
        val tvFileName = root.findViewById<TextView>(R.id.tvEnhanceFileName)
        val progressBar = root.findViewById<LinearProgressIndicator>(R.id.progressEnhance)
        val tvStage = root.findViewById<TextView>(R.id.tvEnhanceStage)
        val btnCancel = root.findViewById<TextView>(R.id.btnCancelEnhance)

        tvFileName.text = displayName
        tvPercent.text = "0%"
        progressBar.progress = 0
        tvStage.text = "准备中 · 另存 *_精修.$targetExt"

        val handle = EnhanceDialogHandle(
            dialog = dialog,
            tvPercent = tvPercent,
            progressBar = progressBar,
            tvStage = tvStage,
            btnCancel = btnCancel,
            targetExt = targetExt
        )

        btnCancel.setOnClickListener {
            handle.markCancelling()
            onCancelClick()
        }

        configureCenteredWindow(dialog, dimAmount = 0.24f, showSoftInput = false)
        dialog.show()
        return handle
    }

    fun showFirstLaunchOfflineNoticeDialog(
        context: Context,
        isZeroNetVerified: Boolean,
        onOpenDoc: (LegalDocType) -> Unit,
        onAgree: () -> Unit,
        onExit: () -> Unit
    ): Dialog = PorcelainOnboardingDialogs.showFirstLaunchOfflineNoticeDialog(
        context = context,
        isZeroNetVerified = isZeroNetVerified,
        onOpenDoc = onOpenDoc,
        onAgree = onAgree,
        onExit = onExit
    )

    fun showLegalDocumentDialog(
        context: Context,
        docType: LegalDocType
    ): Dialog = PorcelainOnboardingDialogs.showLegalDocumentDialog(context, docType)

    internal fun configureCenteredWindow(
        dialog: Dialog,
        dimAmount: Float,
        showSoftInput: Boolean
    ) {
        dialog.window?.let { win ->
            win.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            win.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            win.setDimAmount(dimAmount)
            if (showSoftInput) {
                win.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
            }
            val lp = win.attributes
            lp.width = WindowManager.LayoutParams.MATCH_PARENT
            lp.height = WindowManager.LayoutParams.WRAP_CONTENT
            lp.gravity = Gravity.CENTER
            win.attributes = lp
        }
    }
}
