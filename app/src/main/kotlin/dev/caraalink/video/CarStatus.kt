package dev.caraalink.video

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView

/** 没有来源画面时显示在车机上的一页说明。 */
class CarStatus(
    val title: String,
    val body: String? = null,
    val busy: Boolean = false,
    val button: String? = null,
    val onButton: () -> Unit = {},
) {
    @SuppressLint("SetTextI18n")
    fun view(context: Context): View {
        fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), context.resources.displayMetrics).toInt()
        fun spaced(w: Int = LinearLayout.LayoutParams.WRAP_CONTENT, h: Int = LinearLayout.LayoutParams.WRAP_CONTENT) =
            LinearLayout.LayoutParams(w, h).apply { topMargin = dp(18) }
        fun text(s: String, size: Float, color: Int, bold: Boolean = false) = TextView(context).apply {
            text = s
            textSize = size
            setTextColor(color)
            gravity = Gravity.CENTER
            if (bold) typeface = Typeface.DEFAULT_BOLD
            layoutParams = spaced()
        }
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(BACKGROUND)
            setPadding(dp(48), dp(24), dp(48), dp(24))
            addView(text(title, 28f, Color.WHITE, bold = true))
            body?.let { addView(text(it, 17f, MUTED)) }
            if (busy) addView(ProgressBar(context).apply { indeterminateTintList = ColorStateList.valueOf(ACCENT) }, spaced(dp(44), dp(44)))
            button?.let { label ->
                addView(text(label, 20f, Color.WHITE, bold = true).apply {
                    setPadding(dp(36), dp(16), dp(36), dp(16))
                    background = GradientDrawable().apply { setColor(ACCENT); cornerRadius = dp(28).toFloat() }
                    setOnClickListener { onButton() }
                }, spaced())
            }
        }
    }

    private companion object {
        val BACKGROUND = Color.rgb(0x0B, 0x12, 0x20)
        val ACCENT = Color.rgb(0x1F, 0x6F, 0xFF)
        val MUTED = Color.rgb(0xA9, 0xB6, 0xC8)
    }
}
