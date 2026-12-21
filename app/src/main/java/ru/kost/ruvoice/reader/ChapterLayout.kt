package ru.kost.ruvoice.reader

import android.os.Build
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.book.BookImageSource
import ru.kost.ruvoice.book.ImageRef
import ru.kost.ruvoice.book.ParaKind
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.roundToInt

/** Страница: сквозные смещения [startOffset, endOffset), без дыр между соседними страницами. */
data class Page(val chapter: Int, val span: PageSpan, val startOffset: Int, val endOffset: Int)

/** Картинка IMAGE-абзаца на странице: размер в px (ключ кэша Bitmap в BookPages). */
data class ImageBox(val ref: ImageRef, val w: Int, val h: Int)

/** Системная верстка главы: по StaticLayout на абзац. Пустой абзац - одна пустая строка (блоков без строк нет).
 *  IMAGE с известными размерами ([images].size, на потоке верстки) - блок из одной "строки" высотой картинки плюс
 *  2 [imagePad] (место под рамку подсветки): по ширине текста, не больше натуральной, не выше [pageHeight] минус
 *  строка. Без размеров - заглушка "Иллюстрация" в одну строку. */
class ChapterLayout(
    val chapter: Int, private val doc: BookDoc, width: Int, paint: TextPaint, private val prefs: ReadingPrefs,
    images: BookImageSource? = null, pageHeight: Int = Int.MAX_VALUE,
    breakStrategy: Int = Layout.BREAK_STRATEGY_HIGH_QUALITY,
) {
    private val ch = doc.chapters[chapter]
    val paras get() = ch.paras
    val layouts: List<StaticLayout>
    /** Отступ перед абзацем (кроме первого на странице), px. */
    val gap: Int
    val imagePad: Int = (4 * prefs.ctx.resources.displayMetrics.density).roundToInt()
    private val boxes: Array<ImageBox?>
    private val blocks: List<ParaBlock>
    private val descent: Float

    init {
        val ctx = prefs.ctx
        val p = TextPaint(paint).apply {
            textSize = ParaStyles.emPx(ctx, prefs); typeface = prefs.resolveTypeface()
            textLocale = Locale(doc.lang); isFakeBoldText = prefs.effBold
        }
        gap = (prefs.paraSpacingEm * p.textSize).toInt()
        val avail = width.coerceAtLeast(1)
        layouts = ch.paras.map { para ->
            val text = ParaStyles.spanned(ctx, para, prefs, avail, doc.images[para.start]?.spokenAlt().orEmpty())
            val b = StaticLayout.Builder.obtain(text, 0, text.length, p, avail)
                .setLineSpacing(0f, prefs.effLineSpacing).setIncludePad(false).setBreakStrategy(breakStrategy)
            val flowing = para.kind == ParaKind.TEXT || para.kind == ParaKind.CITE
            if (para.kind == ParaKind.IMAGE) b.setMaxLines(1).setEllipsize(android.text.TextUtils.TruncateAt.END)
            b.setHyphenationFrequency(if (flowing || para.kind == ParaKind.EPIGRAPH) prefs.hyphenation.frequency else Layout.HYPHENATION_FREQUENCY_NONE)
            if (Build.VERSION.SDK_INT >= 26) b.setJustificationMode(
                if (prefs.justify && flowing) Layout.JUSTIFICATION_MODE_INTER_WORD else Layout.JUSTIFICATION_MODE_NONE)
            b.build()
        }
        descent = p.fontMetrics.descent
        boxes = Array(layouts.size) { i ->
            val ref = ref(i)?.takeIf { it.key.isNotEmpty() } ?: return@Array null
            val (nw, nh) = images?.size(ref) ?: return@Array null
            var w = minOf(nw, avail - 2 * imagePad).coerceAtLeast(1)
            var h = (nh.toLong() * w / nw).toInt().coerceAtLeast(1)
            val maxH = pageHeight.toLong() - layouts[i].getLineBottom(0) - 2 * imagePad
            if (h > maxH) { h = maxH.toInt().coerceAtLeast(1); w = (nw.toLong() * h / nh).toInt().coerceAtLeast(1) }
            ImageBox(ref, w, h)
        }
        var keep = false
        blocks = layouts.mapIndexed { i, l ->
            val para = ch.paras[i]
            // пустая строка сразу после заголовка держится с ним, иначе внизу остался бы заголовок с пустой строкой
            keep = para.kind == ParaKind.TITLE || para.kind == ParaKind.SUBTITLE ||
                (keep && para.text.isEmpty() && !para.kind.stub)
            ParaBlock(IntArray(l.lineCount) { lineTop(i, it) }, IntArray(l.lineCount) { lineBottom(i, it) }, if (i == 0) 0 else gap, keep)
        }
    }

    /** Картинка абзаца из книги (у IMAGE), без учета того, есть ли ее размеры. */
    fun ref(para: Int): ImageRef? = ch.paras[para].takeIf { it.kind == ParaKind.IMAGE }?.let { doc.images[it.start] }

    /** Картинка абзаца с размером на странице; null - не картинка или заглушка строкой. */
    fun image(para: Int): ImageBox? = boxes[para]

    /** Верх и низ строки абзаца от верха его layout: у картинки одна строка высотой блока. */
    fun lineTop(para: Int, line: Int): Int = if (boxes[para] != null) 0 else layouts[para].getLineTop(line)
    fun lineBottom(para: Int, line: Int): Int = boxes[para]?.let { it.h + 2 * imagePad } ?: layouts[para].getLineBottom(line)

    /** Смещение в layout абзаца -> сквозное смещение. У IMAGE и SCENE весь абзац отображается на para.start. */
    fun modelOffset(para: Int, layoutOffset: Int): Int {
        val p = ch.paras[para]
        return if (p.kind.stub) p.start else p.start + layoutOffset
    }

    /** Обратное отображение для IMAGE и SCENE: любое смещение внутри абзаца -> 0 в layout. */
    fun layoutOffset(para: Int, offset: Int): Int {
        val p = ch.paras[para]
        return if (p.kind.stub) 0 else (offset - p.start).coerceIn(0, p.text.length)
    }

    /** Низ глифов строки (px от верха layout абзаца). При межстрочном меньше 1 нижние выносные (у, р, д) уходят ниже
     *  getLineBottom: у последней строки страницы их нельзя обрезать. */
    fun inkBottom(para: Int, line: Int): Int =
        layouts[para].getLineBaseline(line) + ceil(descent * ParaStyles.sizeScale(paras[para].kind)).toInt()

    fun pages(pageHeight: Int): List<Page> {
        if (blocks.isEmpty()) return emptyList()
        // запас под выносные последней строки страницы (не 0 только при межстрочном < 1)
        val over = layouts.indices.maxOf { i -> if (boxes[i] != null) 0 else (0 until layouts[i].lineCount).maxOfOrNull { inkBottom(i, it) - layouts[i].getLineBottom(it) } ?: 0 }
        val spans = Paginator.paginate(blocks, pageHeight - over.coerceAtLeast(0), prefs.widows)
        val chapterEnd = ch.start + ch.paras.sumOf { it.text.length + 1 }
        val starts = spans.map { modelOffset(it.firstPara, layouts[it.firstPara].getLineStart(it.firstLine)) }
        return spans.mapIndexed { i, s -> Page(chapter, s, starts[i], if (i + 1 < spans.size) starts[i + 1] else chapterEnd) }
    }
}
