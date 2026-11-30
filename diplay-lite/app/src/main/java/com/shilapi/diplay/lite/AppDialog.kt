package com.shilapi.diplay.lite

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class AppDialog private constructor(
    private val activity: Activity,
    private val overlay: FrameLayout,
    private val card: LinearLayout,
    private val scroller: MaxHeightScrollView,
    private val messageView: TextView?,
    private val buttonBar: LinearLayout,
    private var spec: Spec,
) {
    private var dismissListener: ((AppDialog) -> Unit)? = null
    private var cancelListener: ((AppDialog) -> Unit)? = null
    private var showing = false
    private var cancelled = false

    internal var maxHeightFraction = 0.7f

    internal var buttonHeightDp = 46

    internal var singleItems: Array<out String>? = null
    internal var singleChecked = -1
    internal var onSingleChoice: ((AppDialog, Int) -> Unit)? = null
    internal var singleContainer: LinearLayout? = null

    fun setMessage(text: CharSequence) {
        messageView?.text = text
    }

    fun getCheckedItemPosition(): Int = singleChecked

    fun setPositiveButton(text: String, onClick: ((AppDialog) -> Unit)? = null) {
        spec = spec.copy(
            positive = if (onClick == null) {
                ButtonSpec(text) { it.dismiss() }
            } else {
                ButtonSpec(text, onClick = onClick)
            },
        )
        renderButtons()
    }

    internal fun setButtons(negative: ButtonSpec?, positive: ButtonSpec?) {
        spec = spec.copy(negative = negative, positive = positive)
        renderButtons()
    }

    fun setOnDismissListener(listener: ((AppDialog) -> Unit)?) {
        dismissListener = listener
    }

    fun setOnCancelListener(listener: ((AppDialog) -> Unit)?) {
        cancelListener = listener
    }

    fun show() {
        if (showing) return
        val content = activity.findViewById<FrameLayout>(android.R.id.content) ?: return
        if (overlay.parent != null) (overlay.parent as? ViewGroup)?.removeView(overlay)

        val hostW = content.width.takeIf { it > 0 } ?: activity.resources.displayMetrics.widthPixels
        val hostH = content.height.takeIf { it > 0 } ?: activity.resources.displayMetrics.heightPixels
        card.layoutParams = FrameLayout.LayoutParams(
            (hostW * 0.9f).toInt().coerceAtMost(hostW),
            FrameLayout.LayoutParams.WRAP_CONTENT,
        ).apply { gravity = Gravity.CENTER }

        scroller.maxHeight = (hostH * maxHeightFraction).toInt()
        scroller.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        )

        content.addView(
            overlay,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        showing = true
    }

    internal fun cancel() {
        cancelled = true
        dismiss()
    }

    fun dismiss() {
        if (!showing) return
        (overlay.parent as? ViewGroup)?.removeView(overlay)
        showing = false
        if (cancelled) {
            cancelled = false
            cancelListener?.invoke(this)
        }
        dismissListener?.invoke(this)
    }

    fun isShowing(): Boolean = showing

    internal fun contentViewportHeight(): Int {
        if (scroller.height <= 0) return 0
        val content = scroller.getChildAt(0) ?: return 0
        return scroller.height - content.paddingTop - content.paddingBottom
    }

    internal fun wire(cancelable: Boolean) {
        overlay.setOnClickListener { if (cancelable) cancel() }
        overlay.isFocusableInTouchMode = true
        overlay.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                if (cancelable) cancel()
                true
            } else {
                false
            }
        }
    }

    internal fun renderSingleChoice() {
        val box = singleContainer ?: return
        val list = singleItems ?: return
        box.removeAllViews()
        list.forEachIndexed { index, label ->
            val picked = index == singleChecked
            box.addView(TextView(activity).apply {
                text = (if (picked) "● " else "○ ") + label
                textSize = 15f
                setTextColor(if (picked) Ui.ACCENT else Ui.TEXT)
                setPadding(dp(8), dp(10), dp(8), dp(10))
                setOnClickListener {
                    singleChecked = index
                    renderSingleChoice()
                    onSingleChoice?.invoke(this@AppDialog, index)
                }
            })
        }
    }

    internal fun renderButtons() {
        buttonBar.removeAllViews()
        val specs = listOfNotNull(spec.negative, spec.neutral, spec.positive)
        if (specs.isEmpty()) {
            buttonBar.visibility = View.GONE
            return
        }
        buttonBar.visibility = View.VISIBLE
        specs.forEachIndexed { index, bs ->
            if (index > 0) {
                buttonBar.addView(View(activity).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(10), 1)
                })
            }
            buttonBar.addView(
                pillButton(bs),
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    dp(buttonHeightDp),
                ),
            )
        }
    }

    private fun dp(v: Int): Int = (v * activity.resources.displayMetrics.density).toInt()

    private fun pillButton(bs: ButtonSpec): TextView =
        TextView(activity).apply {
            text = bs.text
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(dp(18), 0, dp(18), 0)
            when (bs.style) {
                ButtonSpec.STYLE_LINE -> {

                    setTextColor(Ui.ACCENT)
                    background = GradientDrawable().apply {
                        setColor(Color.TRANSPARENT)
                        cornerRadius = dp(6).toFloat()
                        setStroke(dp(1), Ui.ACCENT)
                    }
                }
                ButtonSpec.STYLE_GRAY -> {
                    setTextColor(0xFF7F91AB.toInt())
                    background = GradientDrawable().apply {
                        setColor(0x852E3B52.toInt())
                        cornerRadius = dp(6).toFloat()
                    }
                }
                else -> {
                    setTextColor(Ui.PRIMARY_ON)
                    background = GradientDrawable().apply {
                        setColor(Ui.ACCENT)
                        cornerRadius = dp(6).toFloat()
                    }
                }
            }
            isEnabled = bs.enabled
            if (bs.enabled) {
                setOnClickListener { bs.onClick(this@AppDialog) }
            }
        }

    internal data class ButtonSpec(
        val text: String,
        val style: Int = STYLE_PRIMARY,
        val enabled: Boolean = true,
        val onClick: (AppDialog) -> Unit,
    ) {
        companion object {

            const val STYLE_PRIMARY = 0

            const val STYLE_LINE = 1

            const val STYLE_GRAY = 2
        }
    }

    internal data class Spec(
        val negative: ButtonSpec?,
        val neutral: ButtonSpec?,
        val positive: ButtonSpec?,
    )

    class Builder(private val activity: Activity) {
        private var title: String? = null
        private var message: CharSequence? = null
        private var customView: View? = null
        private var items: Array<out String>? = null
        private var onItem: ((AppDialog, Int) -> Unit)? = null
        private var singleItems: Array<out String>? = null
        private var singleChecked = -1
        private var onSingleChoice: ((AppDialog, Int) -> Unit)? = null
        private var positive: ButtonSpec? = null
        private var negative: ButtonSpec? = null
        private var neutral: ButtonSpec? = null
        private var cancelable = true
        private var onDismiss: ((AppDialog) -> Unit)? = null
        private var onCancel: ((AppDialog) -> Unit)? = null

        fun setTitle(text: String) = apply { title = text }
        fun setMessage(text: CharSequence) = apply { message = text }
        fun setView(v: View) = apply { customView = v }

        fun setItems(list: Array<out String>, listener: (AppDialog, Int) -> Unit) = apply {
            items = list
            onItem = { d, which ->
                listener(d, which)
                d.dismiss()
            }
        }

        fun setSingleChoiceItems(
            list: Array<out String>,
            checkedItem: Int,
            listener: (AppDialog, Int) -> Unit,
        ) = apply {
            singleItems = list
            singleChecked = checkedItem
            onSingleChoice = listener
        }

        fun setPositiveButton(text: String, listener: ((AppDialog, Int) -> Unit)? = null) = apply {
            positive = buttonSpec(text, listener)
        }

        fun setNegativeButton(text: String, listener: ((AppDialog, Int) -> Unit)? = null) = apply {
            negative = buttonSpec(text, listener)
        }

        fun setNeutralButton(text: String, listener: ((AppDialog, Int) -> Unit)? = null) = apply {
            neutral = buttonSpec(text, listener)
        }

        private fun buttonSpec(
            text: String,
            listener: ((AppDialog, Int) -> Unit)?,
        ): ButtonSpec = ButtonSpec(text) { d ->
            listener?.invoke(d, 0)
            d.dismiss()
        }

        fun setCancelable(flag: Boolean) = apply { cancelable = flag }
        fun setOnDismissListener(listener: ((AppDialog) -> Unit)?) = apply { onDismiss = listener }
        fun setOnCancelListener(listener: ((AppDialog) -> Unit)?) = apply { onCancel = listener }

        fun create(): AppDialog = build()
        fun show(): AppDialog = build().also { it.show() }

        private fun build(): AppDialog {
            val density = activity.resources.displayMetrics.density
            fun dp(v: Int) = (v * density).toInt()

            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply {
                    setColor(Ui.CARD)
                    cornerRadius = dp(12).toFloat()
                    setStroke(dp(1), Ui.BORDER)
                }
                setPadding(dp(20), dp(18), dp(20), dp(14))
            }

            if (!title.isNullOrBlank()) {
                card.addView(TextView(activity).apply {
                    text = title
                    textSize = 17f
                    setTextColor(Ui.TEXT)
                })
            }

            val content = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(12), 0, 0)
            }
            var messageView: TextView? = null
            if (!message.isNullOrEmpty()) {
                messageView = TextView(activity).apply {
                    text = message
                    textSize = 14f
                    setTextColor(Ui.SUB)
                    setLineSpacing(dp(2).toFloat(), 1f)
                }
                content.addView(messageView)
            }
            customView?.let { content.addView(it) }

            val singleBox = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            content.addView(singleBox)
            val itemCb = onItem
            items?.let { list ->
                list.forEachIndexed { index, label ->
                    content.addView(TextView(activity).apply {
                        text = label
                        textSize = 15f
                        setTextColor(Ui.TEXT)
                        setPadding(dp(8), dp(12), dp(8), dp(12))
                        setOnClickListener { pending?.let { d -> itemCb?.invoke(d, index) } }
                    })
                }
            }

            val scroller = MaxHeightScrollView(activity).apply {
                addView(content)
                isFillViewport = false
            }
            card.addView(
                scroller,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )

            val buttonBar = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                setPadding(0, dp(14), 0, 0)
            }
            card.addView(
                buttonBar,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )

            val overlay = FrameLayout(activity).apply {
                setBackgroundColor(0xAA000000.toInt())
                addView(
                    card,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { gravity = Gravity.CENTER },
                )
            }

            val dialog = AppDialog(
                activity = activity,
                overlay = overlay,
                card = card,
                scroller = scroller,
                messageView = messageView,
                buttonBar = buttonBar,
                spec = Spec(negative, neutral, positive),
            )

            pending = dialog
            dialog.singleContainer = singleBox
            dialog.singleItems = singleItems
            dialog.singleChecked = singleChecked
            dialog.onSingleChoice = onSingleChoice
            dialog.renderSingleChoice()
            dialog.wire(cancelable)
            dialog.setOnDismissListener(onDismiss)
            dialog.setOnCancelListener(onCancel)
            dialog.renderButtons()
            return dialog
        }

        private var pending: AppDialog? = null
    }
}

private class MaxHeightScrollView(context: android.content.Context) : ScrollView(context) {
    var maxHeight = Int.MAX_VALUE

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(
            widthMeasureSpec,
            View.MeasureSpec.makeMeasureSpec(maxHeight, View.MeasureSpec.AT_MOST),
        )
    }
}
