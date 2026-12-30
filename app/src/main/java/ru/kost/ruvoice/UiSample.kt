package ru.kost.ruvoice

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

/** Экран настроек, окно, меню, быстрое меню и плашка в миниатюре: какими их сделают цвета [UiColors]. Чтецу не показывается, о плохих цветах говорят словами. */
internal class UiSample(ctx: Context) : LinearLayout(ctx) {
    private val d = resources.displayMetrics.density
    init { orientation = VERTICAL; importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS }

    private fun dp(v: Int) = (v * d).roundToInt()
    private fun box(bg: Int, line: Int = 0) = GradientDrawable().apply { cornerRadius = 10 * d; setColor(bg); if (line != 0) setStroke(dp(1), line) }
    private fun word(text: Int, color: Int, on: Int? = null) = TextView(context).apply {
        setText(text); setTextColor(color); textSize = 13f; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(dp(8), dp(4), dp(8), dp(4)); if (on != null) background = box(on)
    }
    private fun line(vararg v: View) = LinearLayout(context).apply {
        v.forEachIndexed { i, x -> addView(x, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { if (i > 0) marginStart = dp(6) }) }
    }

    fun show(c: UiColors) {
        removeAllViews(); background = box(c[UiPart.BG], c[UiPart.LINE]); dp(8).let { setPadding(it, it, it, it) }
        fun add(v: View) = addView(v, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { if (childCount > 0) topMargin = dp(4) })
        add(line(word(R.string.uc_s_head, c[UiPart.ACCENT]), word(R.string.uc_s_text, c[UiPart.TEXT]), word(R.string.uc_s_soft, c[UiPart.SOFT])))
        add(line(word(R.string.uc_s_button, c[UiPart.ON_ACCENT], c[UiPart.ACCENT]), word(R.string.uc_s_here, c[UiPart.HERE_TEXT], c[UiPart.HERE]), word(R.string.uc_s_error, c[UiPart.ERROR])))
        add(line(word(R.string.uc_s_window, c[UiPart.WINDOW_TEXT], c[UiPart.WINDOW]), word(R.string.uc_s_menu, c[UiPart.MENU_TEXT], c[UiPart.MENU]), word(R.string.uc_s_sheet, c[UiPart.SHEET_TEXT], c[UiPart.SHEET])))
        add(word(R.string.uc_s_snack, c[UiPart.SNACK_TEXT], c[UiPart.SNACK]))
    }
}
