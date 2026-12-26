package com.shike.rec

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

internal fun computeBottomPickerOffsetY(baseOffsetPx: Int, navInsetBottomPx: Int): Int {
    return baseOffsetPx + navInsetBottomPx.coerceAtLeast(0)
}

internal object PorcelainPickerDialogBuilder {

    private data class PickerPalette(
        val inkPrimary: Int,
        val inkSecondary: Int,
        val vermilion: Int,
        val hairline: Int,
        val selectedBg: Int,
        val selectedSub: Int,
        val selectableResId: Int
    )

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
        val root = PorcelainDialogs.inflateDialogView(context, R.layout.dialog_porcelain_picker)
        dialog.setContentView(root)
        dialog.setCancelable(true)
        dialog.setCanceledOnTouchOutside(true)

        root.findViewById<TextView>(R.id.tvPickerTitle).text = title
        root.findViewById<TextView>(R.id.btnPickerClose).setOnClickListener { dialog.dismiss() }
        root.findViewById<View>(R.id.pickerRootOverlay)?.setOnClickListener { dialog.dismiss() }

        val optionsContainer = root.findViewById<LinearLayout>(R.id.layoutPickerOptions)
        populateOptions(context, dialog, optionsContainer, options, selected, onSelect)
        dialog.setOnDismissListener { onDismiss?.invoke() }
        configureBottomWindow(context, dialog, root)

        dialog.show()
        return dialog
    }

    private fun <T> populateOptions(
        context: Context,
        dialog: Dialog,
        container: LinearLayout,
        options: List<SpecOption<T>>,
        selected: T,
        onSelect: (T) -> Unit
    ) {
        val outValue = TypedValue()
        context.theme.resolveAttribute(android.R.attr.selectableItemBackground, outValue, true)
        val palette = PickerPalette(
            inkPrimary = ContextCompat.getColor(context, R.color.porcelain_ink_primary),
            inkSecondary = ContextCompat.getColor(context, R.color.porcelain_ink_secondary),
            vermilion = ContextCompat.getColor(context, R.color.porcelain_vermilion),
            hairline = ContextCompat.getColor(context, R.color.porcelain_hairline),
            selectedBg = ContextCompat.getColor(context, R.color.porcelain_picker_selected_bg),
            selectedSub = ContextCompat.getColor(context, R.color.porcelain_picker_selected_sub),
            selectableResId = outValue.resourceId
        )

        options.forEachIndexed { index, option ->
            val row = buildOptionRow(context, option, option.value == selected, palette) {
                onSelect(option.value)
                dialog.dismiss()
            }
            container.addView(row)
            if (index < options.lastIndex) {
                addDivider(context, container, palette.hairline)
            }
        }
    }

    private fun <T> buildOptionRow(
        context: Context,
        option: SpecOption<T>,
        isSelected: Boolean,
        palette: PickerPalette,
        onClick: () -> Unit
    ): LinearLayout {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = PorcelainFormatters.dpToPx(context, 48)
            val padV = PorcelainFormatters.dpToPx(context, 10)
            setPadding(
                PorcelainFormatters.dpToPx(context, 18),
                padV,
                PorcelainFormatters.dpToPx(context, 16),
                padV
            )
            isClickable = true
            isFocusable = true
            if (isSelected) {
                setBackgroundColor(palette.selectedBg)
            } else if (palette.selectableResId != 0) {
                setBackgroundResource(palette.selectableResId)
            }
        }

        val labelRow = buildOptionLabelRow(context, option, isSelected, palette)
        row.addView(labelRow, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val radioSize = PorcelainFormatters.dpToPx(context, 20)
        row.addView(
            ImageView(context).apply {
                setImageResource(
                    if (isSelected) R.drawable.ic_radio_porcelain_on
                    else R.drawable.ic_radio_porcelain_off
                )
            },
            LinearLayout.LayoutParams(radioSize, radioSize).apply {
                marginStart = PorcelainFormatters.dpToPx(context, 10)
            }
        )
        row.setOnClickListener { onClick() }
        return row
    }

    private fun <T> buildOptionLabelRow(
        context: Context,
        option: SpecOption<T>,
        isSelected: Boolean,
        palette: PickerPalette
    ): LinearLayout {
        val textRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        textRow.addView(
            TextView(context).apply {
                text = option.title
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(if (isSelected) palette.vermilion else palette.inkPrimary)
                maxLines = 1
            }
        )
        if (option.subtitle.isNotBlank()) {
            textRow.addView(
                TextView(context).apply {
                    text = option.subtitle
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    setTextColor(if (isSelected) palette.selectedSub else palette.inkSecondary)
                    maxLines = 1
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        marginStart = PorcelainFormatters.dpToPx(context, 9)
                    }
                }
            )
        }
        return textRow
    }

    private fun addDivider(context: Context, container: LinearLayout, hairlineColor: Int) {
        val margin = PorcelainFormatters.dpToPx(context, 1)
        val divider = View(context).apply { setBackgroundColor(hairlineColor) }
        container.addView(
            divider,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                margin.coerceAtLeast(1)
            ).apply {
                marginStart = margin
                marginEnd = margin
            }
        )
    }

    private fun configureBottomWindow(context: Context, dialog: Dialog, root: View) {
        val win = dialog.window ?: return
        win.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        win.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        win.setDimAmount(0.24f)

        val baseOffsetPx = PorcelainFormatters.dpToPx(context, 56)
        val initialNavInset = (context as? Activity)?.window?.decorView?.let { decor ->
            ViewCompat.getRootWindowInsets(decor)
                ?.getInsets(WindowInsetsCompat.Type.navigationBars())
                ?.bottom
        } ?: 0

        val lp = win.attributes
        lp.width = WindowManager.LayoutParams.MATCH_PARENT
        lp.height = WindowManager.LayoutParams.WRAP_CONTENT
        lp.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        lp.y = computeBottomPickerOffsetY(baseOffsetPx, initialNavInset)
        win.attributes = lp

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val navInset = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            val targetY = computeBottomPickerOffsetY(baseOffsetPx, navInset)
            val currentLp = win.attributes
            if (currentLp.y != targetY) {
                currentLp.y = targetY
                win.attributes = currentLp
            }
            insets
        }
        root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                ViewCompat.requestApplyInsets(v)
            }

            override fun onViewDetachedFromWindow(v: View) = Unit
        })
    }
}
