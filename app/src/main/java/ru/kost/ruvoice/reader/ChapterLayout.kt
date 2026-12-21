package ru.kost.ruvoice.reader

import android.os.Build
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.book.ParaKind
import java.util.Locale

/** Страница: сквозные смещения [startOffset, endOffset), без дыр между соседними страницами. */
data class Page(val chapter: Int, val span: PageSpan, val startOffset: Int, val endOffset: Int)

/** Системная верстка главы: по StaticLayout на абзац. Пустой абзац - одна пустая строка (блоков без строк нет). */
class ChapterLayout(val chapter: Int, private val doc: BookDoc, width: Int, paint: TextPaint, private val prefs: ReadingPrefs) {
    private val ch = doc.chapters[chapter]
    val paras get() = ch.paras
    val layouts: List<StaticLayout>
    /** Отступ перед абзацем (кроме первого на странице), px. */
    val gap: Int
    private val blocks: List<ParaBlock>

    init {
        val ctx = prefs.ctx
        val p = TextPaint(paint).apply {
            textSize = ParaStyles.emPx(ctx, prefs); typeface = prefs.resolveTypeface()
            textLocale = Locale(doc.lang)
        }
        gap = (prefs.paraSpacingEm * p.textSize).toInt()
        val avail = width.coerceAtLeast(1)
        layouts = ch.paras.map { para ->
            val text = ParaStyles.spanned(ctx, para, prefs, avail)
            val b = StaticLayout.Builder.obtain(text, 0, text.length, p, avail)
                .setLineSpacing(0f, prefs.lineSpacing).setIncludePad(false)
            val flowing = para.kind == ParaKind.TEXT || para.kind == ParaKind.CITE
            if (para.kind == ParaKind.IMAGE) b.setMaxLines(1).setEllipsize(android.text.TextUtils.TruncateAt.END)
            b.setHyphenationFrequency(if (prefs.hyphenate && (flowing || para.kind == ParaKind.EPIGRAPH))
                Layout.HYPHENATION_FREQUENCY_NORMAL else Layout.HYPHENATION_FREQUENCY_NONE)
            if (Build.VERSION.SDK_INT >= 26) b.setJustificationMode(
                if (prefs.justify && flowing) Layout.JUSTIFICATION_MODE_INTER_WORD else Layout.JUSTIFICATION_MODE_NONE)
            b.build()
        }
        blocks = layouts.mapIndexed { i, l ->
            ParaBlock(IntArray(l.lineCount) { l.getLineTop(it) }, IntArray(l.lineCount) { l.getLineBottom(it) }, if (i == 0) 0 else gap)
        }
    }

    /** Смещение в layout абзаца -> сквозное смещение. У IMAGE весь абзац отображается на para.start. */
    fun modelOffset(para: Int, layoutOffset: Int): Int {
        val p = ch.paras[para]
        return if (p.kind == ParaKind.IMAGE) p.start else p.start + layoutOffset
    }

    /** Обратное отображение для IMAGE: любое смещение внутри абзаца -> 0 в layout. */
    fun layoutOffset(para: Int, offset: Int): Int {
        val p = ch.paras[para]
        return if (p.kind == ParaKind.IMAGE) 0 else (offset - p.start).coerceIn(0, p.text.length)
    }

    fun pages(pageHeight: Int): List<Page> {
        if (blocks.isEmpty()) return emptyList()
        val spans = Paginator.paginate(blocks, pageHeight)
        val chapterEnd = ch.start + ch.paras.sumOf { it.text.length + 1 }
        val starts = spans.map { modelOffset(it.firstPara, layouts[it.firstPara].getLineStart(it.firstLine)) }
        return spans.mapIndexed { i, s -> Page(chapter, s, starts[i], if (i + 1 < spans.size) starts[i + 1] else chapterEnd) }
    }
}
