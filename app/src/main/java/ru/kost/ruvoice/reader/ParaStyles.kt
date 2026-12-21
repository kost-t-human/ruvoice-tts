package ru.kost.ruvoice.reader

import android.content.Context
import android.graphics.Typeface
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.TextPaint
import android.text.Spanned
import android.text.style.AlignmentSpan
import android.text.style.CharacterStyle
import android.text.style.LeadingMarginSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.text.style.SuperscriptSpan
import android.text.style.UpdateAppearance
import android.util.TypedValue
import ru.kost.ruvoice.R
import ru.kost.ruvoice.book.Para
import ru.kost.ruvoice.book.ParaKind
import ru.kost.ruvoice.book.Style

/** Цвет метки сноски берется из linkColor краски layout: PageView ставит туда акцент перед отрисовкой, день и ночь без перевестки. */
class NoteColorSpan : CharacterStyle(), UpdateAppearance {
    override fun updateDrawState(tp: TextPaint) { tp.color = tp.linkColor }
}

object ParaStyles {
    fun emPx(ctx: Context, prefs: ReadingPrefs) =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, prefs.fontSizeSp, ctx.resources.displayMetrics)

    /** Текст абзаца в layout: у IMAGE это строка "Иллюстрация" (в модели текст пустой). */
    fun layoutText(ctx: Context, p: Para): String =
        if (p.kind == ParaKind.IMAGE) ctx.getString(R.string.book_illustration) else p.text

    /** [width] нужен только эпиграфу (отступ 30 % ширины); 0 - ширина экрана. */
    fun spanned(ctx: Context, p: Para, prefs: ReadingPrefs, width: Int = 0): CharSequence {
        val s = SpannableStringBuilder(layoutText(ctx, p))
        val n = s.length
        if (n == 0) return s
        val em = emPx(ctx, prefs)
        val w = if (width > 0) width else ctx.resources.displayMetrics.widthPixels
        val f = Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        if (p.kind != ParaKind.IMAGE) for (st in p.styles) {
            val a = st.start.coerceIn(0, n); val b = st.end.coerceIn(a, n)
            if (b > a) s.setSpan(StyleSpan(if (st.style == Style.BOLD) Typeface.BOLD else Typeface.ITALIC), a, b, f)
        }
        if (p.kind != ParaKind.IMAGE) for (nr in p.notes) {
            val b = nr.at.coerceIn(0, n); val a = (nr.at - nr.label.length).coerceIn(0, b)
            if (b > a) { s.setSpan(SuperscriptSpan(), a, b, f); s.setSpan(RelativeSizeSpan(0.75f), a, b, f); s.setSpan(NoteColorSpan(), a, b, f) }
        }
        fun whole(o: Any) = s.setSpan(o, 0, n, f)
        fun indent(px: Float, first: Float = px) = whole(LeadingMarginSpan.Standard(first.toInt(), px.toInt()))
        when (p.kind) {
            ParaKind.TEXT -> indent(0f, prefs.redLineEm * em)
            ParaKind.TITLE -> { whole(RelativeSizeSpan(1.3f)); whole(StyleSpan(Typeface.BOLD)); whole(AlignmentSpan.Standard(Layout.Alignment.ALIGN_CENTER)) }
            ParaKind.SUBTITLE -> { whole(RelativeSizeSpan(1.1f)); whole(StyleSpan(Typeface.BOLD)); whole(AlignmentSpan.Standard(Layout.Alignment.ALIGN_CENTER)) }
            ParaKind.EPIGRAPH -> { whole(StyleSpan(Typeface.ITALIC)); indent(0.3f * w) }
            ParaKind.AUTHOR -> { whole(StyleSpan(Typeface.ITALIC)); whole(AlignmentSpan.Standard(Layout.Alignment.ALIGN_OPPOSITE)) }
            ParaKind.POEM -> indent(2 * em)
            ParaKind.CITE -> indent(1.5f * em)
            ParaKind.IMAGE -> { whole(StyleSpan(Typeface.ITALIC)); whole(AlignmentSpan.Standard(Layout.Alignment.ALIGN_CENTER)) }
        }
        return s
    }
}
