package com.shike.rec

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.NestedScrollView
import com.google.android.material.progressindicator.LinearProgressIndicator
import java.util.Locale

typealias SpecOption<T> = PorcelainDialogs.SpecOption<T>

/**
 * Plan A V1.0 统一暖瓷 / 玄瓷极简弹窗体系：
 * - showBottomSpecPicker：首屏底部单行胶囊点按原位上浮快选面板（适配系统导航栏安全边距）；
 * - showRenameDialog：居中 22dp 瓷感重命名弹窗（凹槽输入 + .ext 胶囊、左取消 / 右主按钮保存）；
 * - showConfirmDialog：居中 22dp 瓷感确认弹窗（左取消 / 右朱砂红破坏性操作或主按钮确认）；
 * - showEnhanceProgressDialog：居中 22dp AI 离线精修实时进度弹窗；
 * - showFirstLaunchOfflineNoticeDialog：首次启动纯本地无网声明与用户协议门禁弹窗；
 * - showLegalDocumentDialog：离线本地协议与开源许可全文阅读弹窗。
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

    private fun inflateDialogView(context: Context, layoutResId: Int): View {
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
    ): Dialog {
        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val root = inflateDialogView(context, R.layout.dialog_porcelain_picker)
        dialog.setContentView(root)
        dialog.setCancelable(true)
        dialog.setCanceledOnTouchOutside(true)

        val tvTitle = root.findViewById<TextView>(R.id.tvPickerTitle)
        val btnClose = root.findViewById<TextView>(R.id.btnPickerClose)
        val optionsContainer = root.findViewById<LinearLayout>(R.id.layoutPickerOptions)

        tvTitle.text = title
        btnClose.setOnClickListener { dialog.dismiss() }
        root.findViewById<View>(R.id.pickerRootOverlay)?.setOnClickListener { dialog.dismiss() }

        val inkPrimary = ContextCompat.getColor(context, R.color.porcelain_ink_primary)
        val inkSecondary = ContextCompat.getColor(context, R.color.porcelain_ink_secondary)
        val vermilion = ContextCompat.getColor(context, R.color.porcelain_vermilion)
        val hairlineColor = ContextCompat.getColor(context, R.color.porcelain_hairline)
        val selectedRowBg = ContextCompat.getColor(context, R.color.porcelain_picker_selected_bg)
        val selectedSubtitleColor = ContextCompat.getColor(context, R.color.porcelain_picker_selected_sub)

        val padH = PorcelainFormatters.dpToPx(context, 18)
        val padEnd = PorcelainFormatters.dpToPx(context, 16)
        val rowMinH = PorcelainFormatters.dpToPx(context, 48)
        val radioSize = PorcelainFormatters.dpToPx(context, 20)

        val outValue = TypedValue()
        context.theme.resolveAttribute(android.R.attr.selectableItemBackground, outValue, true)
        val selectableResId = outValue.resourceId

        options.forEachIndexed { index, option ->
            val isSelected = option.value == selected

            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = rowMinH
                setPadding(
                    padH,
                    PorcelainFormatters.dpToPx(context, 10),
                    padEnd,
                    PorcelainFormatters.dpToPx(context, 10)
                )
                isClickable = true
                isFocusable = true
                if (isSelected) {
                    setBackgroundColor(selectedRowBg)
                } else if (selectableResId != 0) {
                    setBackgroundResource(selectableResId)
                }
            }

            val textRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val tvOptTitle = TextView(context).apply {
                text = option.title
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(if (isSelected) vermilion else inkPrimary)
                maxLines = 1
            }
            textRow.addView(tvOptTitle)

            if (option.subtitle.isNotBlank()) {
                val tvOptSub = TextView(context).apply {
                    text = option.subtitle
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    setTextColor(if (isSelected) selectedSubtitleColor else inkSecondary)
                    maxLines = 1
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        marginStart = PorcelainFormatters.dpToPx(context, 9)
                    }
                }
                textRow.addView(tvOptSub)
            }

            row.addView(
                textRow,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )

            val ivRadio = ImageView(context).apply {
                setImageResource(
                    if (isSelected) R.drawable.ic_radio_porcelain_on
                    else R.drawable.ic_radio_porcelain_off
                )
            }
            row.addView(
                ivRadio,
                LinearLayout.LayoutParams(radioSize, radioSize).apply {
                    marginStart = PorcelainFormatters.dpToPx(context, 10)
                }
            )

            row.setOnClickListener {
                onSelect(option.value)
                dialog.dismiss()
            }
            optionsContainer.addView(row)

            if (index < options.lastIndex) {
                val divider = View(context).apply {
                    setBackgroundColor(hairlineColor)
                }
                optionsContainer.addView(
                    divider,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        PorcelainFormatters.dpToPx(context, 1).coerceAtLeast(1)
                    ).apply {
                        marginStart = PorcelainFormatters.dpToPx(context, 1)
                        marginEnd = PorcelainFormatters.dpToPx(context, 1)
                    }
                )
            }
        }

        dialog.setOnDismissListener {
            onDismiss?.invoke()
        }

        dialog.window?.let { win ->
            win.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            win.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            win.setDimAmount(0.24f)
            val lp = win.attributes
            lp.width = WindowManager.LayoutParams.MATCH_PARENT
            lp.height = WindowManager.LayoutParams.WRAP_CONTENT
            lp.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            val navInsetBottom = ViewCompat.getRootWindowInsets(root)
                ?.getInsets(WindowInsetsCompat.Type.navigationBars())
                ?.bottom ?: 0
            lp.y = PorcelainFormatters.dpToPx(context, 56) + navInsetBottom
            win.attributes = lp
        }

        dialog.show()
        return dialog
    }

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

        val tvTitle = root.findViewById<TextView>(R.id.tvConfirmTitle)
        val tvMessage = root.findViewById<TextView>(R.id.tvConfirmMessage)
        val btnCancel = root.findViewById<TextView>(R.id.btnConfirmCancel)
        val btnAction = root.findViewById<TextView>(R.id.btnConfirmAction)

        tvTitle.text = title
        tvMessage.text = message
        btnAction.text = confirmText
        if (isDanger) {
            btnAction.setBackgroundResource(R.drawable.bg_porcelain_btn_vermilion)
            btnAction.setTextColor(ContextCompat.getColor(context, R.color.on_accent_text))
        } else {
            btnAction.setBackgroundResource(R.drawable.bg_porcelain_btn_dark)
            btnAction.setTextColor(ContextCompat.getColor(context, R.color.porcelain_on_dark_btn))
        }

        btnCancel.setOnClickListener { dialog.dismiss() }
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
    ): Dialog {
        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val root = inflateDialogView(context, R.layout.dialog_porcelain_onboarding)
        dialog.setContentView(root)
        dialog.setCancelable(false)
        dialog.setCanceledOnTouchOutside(false)

        val dotZeroNet = root.findViewById<View>(R.id.dotOnboardingZeroNet)
        val tvZeroNetStatus = root.findViewById<TextView>(R.id.tvOnboardingZeroNetStatus)
        val scrollBody = root.findViewById<NestedScrollView>(R.id.scrollOnboardingBody)
        val btnTerms = root.findViewById<TextView>(R.id.btnOnboardingTerms)
        val btnPrivacy = root.findViewById<TextView>(R.id.btnOnboardingPrivacy)
        val btnLicenses = root.findViewById<TextView>(R.id.btnOnboardingLicenses)
        val btnExit = root.findViewById<TextView>(R.id.btnOnboardingExit)
        val btnAgree = root.findViewById<TextView>(R.id.btnOnboardingAgree)

        dotZeroNet.setBackgroundResource(R.drawable.bg_dot_ready)
        tvZeroNetStatus.text = if (isZeroNetVerified) {
            "本机权限自检通过：无 INTERNET 联网权限"
        } else {
            "纯本地架构：未申请任何联网权限"
        }

        btnTerms.setOnClickListener { onOpenDoc(LegalDocType.TERMS_OF_USE) }
        btnPrivacy.setOnClickListener { onOpenDoc(LegalDocType.PRIVACY_OFFLINE) }
        btnLicenses.setOnClickListener { onOpenDoc(LegalDocType.OPEN_SOURCE_NOTICES) }

        btnExit.setOnClickListener {
            dialog.dismiss()
            onExit()
        }
        btnAgree.setOnClickListener {
            dialog.dismiss()
            onAgree()
        }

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
        } else {
            card?.layoutParams = card?.layoutParams?.apply {
                height = ViewGroup.LayoutParams.WRAP_CONTENT
            }
            if (scrollLp != null) {
                scrollLp.height = LinearLayout.LayoutParams.WRAP_CONTENT
                scrollLp.weight = 0f
                scrollBody.layoutParams = scrollLp
            }
        }

        configureCenteredWindow(dialog, dimAmount = 0.28f, showSoftInput = false)
        if (isOverflowing) {
            dialog.window?.let { win ->
                val lp = win.attributes
                lp.height = maxDialogHeight
                win.attributes = lp
            }
        }
        dialog.show()
        return dialog
    }

    fun showLegalDocumentDialog(
        context: Context,
        docType: LegalDocType
    ): Dialog {
        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val root = inflateDialogView(context, R.layout.dialog_porcelain_legal_doc)
        dialog.setContentView(root)
        dialog.setCancelable(true)
        dialog.setCanceledOnTouchOutside(true)

        val tvTitle = root.findViewById<TextView>(R.id.tvLegalDocTitle)
        val btnClose = root.findViewById<TextView>(R.id.btnLegalDocClose)
        val tvBody = root.findViewById<TextView>(R.id.tvLegalDocBody)
        val btnConfirmClose = root.findViewById<TextView>(R.id.btnLegalDocConfirmClose)

        tvTitle.text = docType.title
        tvBody.text = LegalDocs.loadDocumentText(context, docType)
        tvBody.setTextIsSelectable(true)

        btnClose.setOnClickListener { dialog.dismiss() }
        btnConfirmClose.setOnClickListener { dialog.dismiss() }

        configureCenteredWindow(dialog, dimAmount = 0.24f, showSoftInput = false)
        dialog.window?.let { win ->
            val lp = win.attributes
            lp.height = (context.resources.displayMetrics.heightPixels * 0.78f).toInt()
            win.attributes = lp
        }
        dialog.show()
        return dialog
    }

    private fun configureCenteredWindow(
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
