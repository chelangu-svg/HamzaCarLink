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
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR, BACKGROUND)
            setPadding(dp(48), dp(24), dp(48), dp(24))
            addView(text(title, 28f, Color.WHITE, bold = true))
            body?.let { addView(text(it, 17f, MUTED)) }
            if (busy) addView(ProgressBar(context).apply { indeterminateTintList = ColorStateList.valueOf(ACCENT) }, spaced(dp(44), dp(44)))
            button?.let { label ->
                addView(text(label, 20f, Color.WHITE, bold = true).apply {
                    setPadding(dp(36), dp(16), dp(36), dp(16))
                    background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(ACCENT_LIGHT, ACCENT)).apply {
                        cornerRadius = dp(40).toFloat()
                        setStroke(dp(1), Color.argb(0x90, 0xFF, 0xFF, 0xFF))
                    }
                    setOnClickListener { onButton() }
                }, spaced())
            }
        }
    }

    private companion object {
        val BACKGROUND = intArrayOf(Color.rgb(0x1A, 0x3E, 0x8C), Color.rgb(0x0C, 0x1C, 0x44), Color.rgb(0x1E, 0x18, 0x4A))
        val ACCENT_LIGHT = Color.rgb(0x5A, 0x9B, 0xFF)
        val ACCENT = Color.rgb(0x1F, 0x6F, 0xFF)
        val MUTED = Color.rgb(0xA9, 0xB6, 0xC8)
    }
}
