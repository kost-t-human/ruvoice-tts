package ru.kost.ruvoice.reader

import ru.kost.ruvoice.book.Spaces
import android.content.Context
import kotlin.math.ceil
import ru.kost.ruvoice.text.Kaomoji
import android.text.style.ReplacementSpan
import android.graphics.Paint
import android.graphics.Canvas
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
import ru.kost.ruvoice.book.TxtBook

/** Цвет метки сноски берется из linkColor краски layout: PageView ставит туда акцент перед отрисовкой, день и ночь без перевестки. */
class NoteColorSpan : CharacterStyle(), UpdateAppearance {
    override fun updateDrawState(tp: TextPaint) { tp.color = tp.linkColor }
}

/** Кусок строки, который не переносится. */
private class Whole : ReplacementSpan() {
    override fun getSize(paint: Paint, text: CharSequence, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int { fm?.let(paint::getFontMetricsInt); return ceil(paint.measureText(text, start, end)).toInt() }
    override fun draw(canvas: Canvas, text: CharSequence, start: Int, end: Int, x: Float, top: Int, y: Int, bottom: Int, paint: Paint) = canvas.drawText(text, start, end, x, y.toFloat(), paint)
}

object ParaStyles {
    fun emPx(ctx: Context, prefs: ReadingPrefs) =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, prefs.effFontSizeSp, ctx.resources.displayMetrics)

    /** Текст абзаца в layout: у IMAGE это строка "Иллюстрация" или "Иллюстрация: [alt]", у SCENE "* * *" (в модели текст пустой). */
    fun layoutText(ctx: Context, p: Para, alt: String = ""): String = when (p.kind) {
        ParaKind.IMAGE -> if (alt.isEmpty()) ctx.getString(R.string.book_illustration) else ctx.getString(R.string.reader_image_alt, alt)
        ParaKind.SCENE -> "* * *"
        else -> p.text
    }

    /** Размер шрифта абзаца относительно основного. */
    fun sizeScale(kind: ParaKind, h: Headings) = when (kind) { ParaKind.TITLE -> h.title; ParaKind.SUBTITLE -> h.subtitle; else -> 1f }

    private val ONE_LETTER = Regex("(?<![\\p{L}\\p{M}\\p{N}])[авикосуяАВИКОСУЯ](?= )")
    private val BEFORE_DASH = Regex("(?<=\\S) (?=[—–])|(?<=\\d) (?=%)")

    /** Неразрывный пробел перед тире в середине предложения и, если [oneLetter], после однобуквенных предлогов и
     *  союзов. Замена символа на символ: длина и смещения те же, текст модели (голос, подсветка) не меняется.
     *  При выравнивании по ширине nbsp не растягивается (A32: 15 px, пробелы той же строки до 236 px), поэтому
     *  однобуквенные склеиваются только без выравнивания. */
    fun nbsp(s: String, oneLetter: Boolean = true): String {
        val c = s.toCharArray()
        if (oneLetter) for (m in ONE_LETTER.findAll(s)) c[m.range.last + 1] = '\u00A0'
        for (m in BEFORE_DASH.findAll(s)) c[m.range.first] = '\u00A0'
        return String(c)
    }

    /** [width] нужен только эпиграфу (отступ 30 % ширины); 0 - ширина экрана. [justify] - абзацы идут по ширине. */
    fun spanned(ctx: Context, p: Para, prefs: ReadingPrefs, width: Int = 0, alt: String = "", justify: Boolean = prefs.justify, headings: Headings = prefs.headings): CharSequence {
        val justified = justify && (p.kind == ParaKind.TEXT || p.kind == ParaKind.CITE)  // как в ChapterLayout
        val s = SpannableStringBuilder(if (p.kind.stub) layoutText(ctx, p, alt) else nbsp(if (prefs.tidySpaces) Spaces.hide(p.text) else p.text, oneLetter = !justified))
        val n = s.length
        if (n == 0) return s
        if (prefs.headBreak && (p.kind == ParaKind.TITLE || p.kind == ParaKind.SUBTITLE)) TxtBook.headSplit(p.text)?.let { s.replace(it, it + 1, "\n") }   // знаков столько же: места в книге не сдвигаются
        val em = emPx(ctx, prefs)
        val w = if (width > 0) width else ctx.resources.displayMetrics.widthPixels
        val f = Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        if (!p.kind.stub) for (st in p.styles) {
            val a = st.start.coerceIn(0, n); val b = st.end.coerceIn(a, n)
            if (b > a) s.setSpan(StyleSpan(if (st.style == Style.BOLD) Typeface.BOLD else Typeface.ITALIC), a, b, f)
        }
        if (!p.kind.stub) for (nr in p.notes) {
            val b = nr.at.coerceIn(0, n); val a = (nr.at - nr.label.length).coerceIn(0, b)
            if (b > a) { s.setSpan(SuperscriptSpan(), a, b, f); s.setSpan(RelativeSizeSpan(0.75f), a, b, f); s.setSpan(NoteColorSpan(), a, b, f) }
        }
        // шире строки - пусть рвется; запас на то, что шрифт книги шире системного
        if (!p.kind.stub) for (r in Kaomoji.find(p.text)) if (TextPaint().apply { textSize = em }.measureText(s, r.first, r.last + 1) * 1.3f < w) s.setSpan(Whole(), r.first, r.last + 1, f)
        fun whole(o: Any) = s.setSpan(o, 0, n, f)
        fun indent(px: Float, first: Float = px) = whole(LeadingMarginSpan.Standard(first.toInt(), px.toInt()))
        when (p.kind) {
            ParaKind.TEXT -> indent(0f, prefs.redLineEm * em)
            ParaKind.TITLE, ParaKind.SUBTITLE -> {
                whole(RelativeSizeSpan(sizeScale(p.kind, headings))); whole(StyleSpan(Typeface.BOLD)); whole(AlignmentSpan.Standard(Layout.Alignment.ALIGN_CENTER))
            }
            ParaKind.EPIGRAPH -> { whole(StyleSpan(Typeface.ITALIC)); indent(0.3f * w) }
            ParaKind.AUTHOR -> { whole(StyleSpan(Typeface.ITALIC)); whole(AlignmentSpan.Standard(Layout.Alignment.ALIGN_OPPOSITE)) }
            ParaKind.POEM -> minOf(em, w / 12f).let { indent(3 * it, 2 * it) }  // висячий: продолжение длинной строки стиха на 1 em правее; самым крупным шрифтом отступ занял бы всю страницу
            ParaKind.CITE -> indent(1.5f * em)
            ParaKind.IMAGE -> { whole(StyleSpan(Typeface.ITALIC)); whole(AlignmentSpan.Standard(Layout.Alignment.ALIGN_CENTER)) }
            ParaKind.SCENE -> whole(AlignmentSpan.Standard(Layout.Alignment.ALIGN_CENTER))
        }
        return s
    }
}
