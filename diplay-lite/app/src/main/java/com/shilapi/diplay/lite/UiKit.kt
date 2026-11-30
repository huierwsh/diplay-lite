package com.shilapi.diplay.lite

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton

class WrapRadioGroup(context: Context) : LinearLayout(context) {
    init {
        orientation = VERTICAL
    }

    private val items = mutableListOf<RadioButton>()
    private var onChange: ((Int) -> Unit)? = null
    private var suppress = false
    private var lastWidth = -1

    var onRelayout: (() -> Unit)? = null

    fun addButtons(vararg buttons: RadioButton) {
        for (b in buttons) {
            items.add(b)
            b.setOnCheckedChangeListener { _, checked ->
                if (suppress) return@setOnCheckedChangeListener
                if (checked) {
                    suppress = true
                    items.forEach { if (it !== b) it.isChecked = false }
                    suppress = false
                }
                onChange?.invoke(items.indexOf(b))
            }
        }
        relayout(lastWidth)
    }

    fun setOnCheckedChangeListener(listener: (Int) -> Unit) {
        onChange = listener
    }

    fun check(button: RadioButton?) {
        suppress = true
        items.forEach { it.isChecked = (it === button) }
        suppress = false
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        if (w > 0 && w != lastWidth) relayout(w)
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    private fun relayout(w: Int) {
        lastWidth = w
        if (w <= 0 || items.isEmpty()) return

        for (i in 0 until childCount) (getChildAt(i) as? ViewGroup)?.removeAllViews()
        removeAllViews()

        val gap = (10 * resources.displayMetrics.density).toInt()
        var row = LinearLayout(context).apply { orientation = HORIZONTAL }
        var used = 0
        for (b in items) {
            b.measure(
                MeasureSpec.makeMeasureSpec(w, MeasureSpec.AT_MOST),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
            )
            val bw = b.measuredWidth
            if (used > 0 && used + gap + bw > w) {
                addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
                row = LinearLayout(context).apply { orientation = HORIZONTAL }
                used = 0
            }
            row.addView(b)
            used += bw + gap
        }
        addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        onRelayout?.invoke()
    }
}

object Ui {

    val BG = 0xFF0C111B.toInt()
    val CARD = 0xFF151E2C.toInt()
    val BORDER = 0xFF2A384B.toInt()
    val ACCENT = 0xFFA6C8FF.toInt()
    val PRIMARY = ACCENT
    val PRIMARY_ON = BG
    val OUTLINE = ACCENT
    val GRAYBTN = 0xFF2E3B52.toInt()
    val TEXT = 0xFFF1F5FC.toInt()
    val SUB = 0xFFA8B6CA.toInt()
    val MUTED = SUB
    val WARNING = 0xFFFFC480.toInt()
    val LINE = 0xFF22304A.toInt()
    val INPUT_FILL = 0xFF1E2C4A.toInt()
    val TRACK_OFF = 0xFF39435A.toInt()
    val GREEN = 0xFF34C759.toInt()

    fun dip(context: Context, dp: Int): Int =
        (dp * context.resources.displayMetrics.density + 0.5f).toInt()

    val FONT_REGULAR: Typeface = Typeface.create("sans-serif", Typeface.NORMAL)

    val FONT_MEDIUM: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)

    fun font(bold: Boolean = false): Typeface = if (bold) FONT_MEDIUM else FONT_REGULAR

    fun card(context: Context, radiusDp: Int = 20): GradientDrawable = GradientDrawable().apply {
        setColor(CARD)
        setStroke(dip(context, 1), BORDER)
        cornerRadius = dip(context, radiusDp).toFloat()
    }

    fun pillSolid(context: Context, color: Int): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dip(context, 22).toFloat()
    }

    fun pillOutline(context: Context, color: Int): GradientDrawable = GradientDrawable().apply {
        setColor(Color.TRANSPARENT)
        setStroke(dip(context, 1), color)
        cornerRadius = dip(context, 22).toFloat()
    }

    fun fillInput(context: Context): GradientDrawable = GradientDrawable().apply {
        setColor(INPUT_FILL)
        cornerRadius = dip(context, 8).toFloat()
    }

    fun radio(context: Context, checked: Boolean): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(if (checked) PRIMARY else Color.TRANSPARENT)
        setStroke(dip(context, 3), if (checked) PRIMARY else SUB)
        setSize(dip(context, 23), dip(context, 23))
    }

    fun checkbox(context: Context, checked: Boolean): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dip(context, 3).toFloat()
        setColor(if (checked) PRIMARY else Color.TRANSPARENT)
        setStroke(dip(context, 2), if (checked) PRIMARY else SUB)
        setSize(dip(context, 16), dip(context, 16))
    }

    fun lineInput(context: Context, hint: String, numeric: Boolean = false): LinearLayout {
        val input = EditText(context).apply {
            background = null
            setSingleLine()
            if (numeric) setRawInputType(android.text.InputType.TYPE_CLASS_NUMBER)
            setHintTextColor(SUB)
            setTextColor(TEXT)
            textSize = 14f
            this.hint = hint
            setPadding(0, dip(context, 6), 0, dip(context, 6))
        }
        val line = View(context).apply { setBackgroundColor(LINE) }
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(input, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(line, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dip(context, 1)))
            tag = input
        }
    }
}

class ToggleView(context: Context) : View(context) {

    init {

        isClickable = true
    }

    var checked: Boolean = false
        private set

    var onCheckedChange: ((Boolean) -> Unit)? = null

    private val track = Paint(Paint.ANTI_ALIAS_FLAG)
    private val thumb = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val rect = RectF()
    private val inset = Ui.dip(context, 3).toFloat()

    fun setCheckedSilent(value: Boolean) {
        checked = value
        invalidate()
    }

    fun setChecked(value: Boolean) {
        if (checked == value) return
        checked = value
        invalidate()
        onCheckedChange?.invoke(value)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(Ui.dip(context, 44), Ui.dip(context, 26))
    }

    override fun onDraw(canvas: Canvas) {
        val w = measuredWidth.toFloat()
        val h = measuredHeight.toFloat()
        val r = h / 2f
        track.color = if (checked) Ui.PRIMARY else Ui.TRACK_OFF
        rect.set(0f, 0f, w, h)
        canvas.drawRoundRect(rect, r, r, track)
        val cx = if (checked) w - r else r
        canvas.drawCircle(cx, r, r - inset, thumb)
    }

    override fun performClick(): Boolean {
        setChecked(!checked)
        return super.performClick()
    }
}
