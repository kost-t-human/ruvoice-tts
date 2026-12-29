package ru.kost.ruvoice

import android.content.Context
import android.text.TextPaint
import android.util.AttributeSet
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.textfield.TextInputLayout

/** Поле, чья подпись видна целиком: в рамке она всегда в одну строку, и с крупным шрифтом от нее оставалось "Поиск: все...". Не
 * помещается - стоит строкой над полем. */
class FieldBox @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null, style: Int = com.google.android.material.R.attr.textInputStyle) : TextInputLayout(ctx, attrs, style) {
    private var whole: CharSequence? = super.getHint()
    private var above: TextView? = null
    /** Ширина, при которой подпись вынесли. */
    private var at = 0
    private val ready = true

    override fun setHint(hint: CharSequence?) {
        if (ready) whole = hint
        val up = above
        if (!ready || up == null) super.setHint(hint) else { up.text = hint; at = 0; requestLayout() }
    }
    /** Чтецу поле называет сама рамка, где бы подпись ни стояла. */
    override fun getHint(): CharSequence? = if (ready && above != null) whole else super.getHint()

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) { super.onLayout(changed, l, t, r, b); fit() }
    override fun drawableStateChanged() { super.drawableStateChanged(); if (ready) fit() }

    private fun fit() {
        val e = editText ?: return; val text = whole ?: return
        if (e.width == 0) return
        val room = e.width - e.totalPaddingLeft - e.totalPaddingRight
        val need = TextPaint(e.paint).measureText(text.toString())
        if (above == null) {
            // в пустом поле подпись стоит вместо текста, в полном - мелко на рамке
            if (need * (if (e.text.isEmpty() && !e.isFocused) 1f else 0.75f) <= room) return
            at = e.width
            above = TextView(context, null, 0, R.style.SectionHint).apply { this.text = text; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
                .also { addView(it, 0, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)) }
            isHintEnabled = false; e.hint = null   // рамка отдала подпись самому полю
        } else if (at != e.width) {
            at = e.width
            if (need <= room) { removeView(above); above = null; isHintEnabled = true; super.setHint(text) }
        } else return
        if (isAttachedToWindow) post { requestLayout() }
    }
}
