package ru.kost.ruvoice.reader

import ru.kost.ruvoice.book.Spaces
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Path
import android.os.Build
import android.text.Layout
import android.text.SpannableString
import android.text.Spanned
import android.text.Spannable
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.book.BookImageSource
import ru.kost.ruvoice.book.ImageRef
import ru.kost.ruvoice.book.NoteRef
import ru.kost.ruvoice.book.Para
import ru.kost.ruvoice.book.ParaKind
import kotlin.math.ceil
import kotlin.math.min
import kotlin.math.roundToInt

/** Страница: сквозные смещения [startOffset, endOffset), без дыр между соседними страницами. */
data class Page(val chapter: Int, val span: PageSpan, val startOffset: Int, val endOffset: Int)

/** Картинка IMAGE-абзаца на странице: размер в px (ключ кэша Bitmap в BookPages). */
data class ImageBox(val ref: ImageRef, val w: Int, val h: Int)

/** Сноска внизу страницы: [layout] - видимые строки, [text] - вся и без номера, [at] - место ее первой метки на странице,
 *  [top] - верх от нижнего поля (отрицательный). */
class Foot(val ref: NoteRef, val at: Int, val text: String, val layout: StaticLayout, val top: Int)

/** Системная верстка главы: по StaticLayout на абзац. Пустой абзац - одна пустая строка (блоков без строк нет).
 *  IMAGE с известными размерами ([images].size, на потоке верстки) - блок из одной "строки" высотой картинки плюс
 *  2 [imagePad] (место под рамку подсветки): по ширине текста, не больше натуральной с поправкой на плотность экрана, не выше [pageHeight] минус
 *  строка. Без размеров - заглушка "Иллюстрация" в одну строку. */
class ChapterLayout(
    val chapter: Int, private val doc: BookDoc, width: Int, paint: TextPaint, private val prefs: ReadingPrefs,
    images: BookImageSource? = null, pageHeight: Int = Int.MAX_VALUE,
    breakStrategy: Int = Layout.BREAK_STRATEGY_HIGH_QUALITY,
) {
    private val ch = doc.chapters[chapter]
    val paras get() = ch.paras
    val layouts: List<StaticLayout>
    /** Отступ перед каждым абзацем (первому на странице не нужен), px. */
    val gaps: IntArray
    /** Глава сплошь, без страниц: верх каждого абзаца от ее верха, высота и просвет до следующей. */
    val tops: IntArray
    val height: Int
    val chapterGap: Int
    val imagePad: Int = (4 * prefs.ctx.resources.displayMetrics.density).roundToInt()
    private val boxes: Array<ImageBox?>
    private val blocks: List<ParaBlock>
    private val descent: Float
    private val justify: Boolean
    private val headings = prefs.headings   // одни на верстку и отрисовку: настройку могут сменить между ними
    private val avail = width.coerceAtLeast(1)
    private val notePaint: TextPaint
    /** [shown] - [body] с номером впереди. */
    private class Note(val ref: NoteRef, val body: String, val shown: CharSequence, val layout: StaticLayout)
    /** Сноски, метки которых есть в главе; пусто, если внизу страницы их не показывают. */
    private val notes = ArrayList<Note>()
    /** (абзац, строка) -> сноски и места их меток. */
    private val marks = HashMap<Pair<Int, Int>, MutableList<Pair<Int, Int>>>()
    private val foot: FootNotes?

    init {
        val ctx = prefs.ctx
        val p = TextPaint(paint).dress(prefs, doc.lang)
        val gap = (prefs.paraSpacingEm * p.textSize).toInt(); val more = (prefs.headGapEm * p.textSize).toInt()
        gaps = afterHead(ch.paras).let { a -> IntArray(a.size) { if (it == 0) 0 else if (a[it]) gap + more else gap } }
        justify = prefs.justify && !(prefs.letterSpacingEm > 0 && SystemType.justifies && losesSpacing) && Build.VERSION.SDK_INT >= 26 && (prefs.justifyShort || !short(avail, p))
        val texts = ch.paras.map { ParaStyles.spanned(ctx, it, prefs, avail, doc.images[it.start]?.spokenAlt().orEmpty(), justify, headings) }
        TableRows.align(ch.paras, texts, p, avail)
        layouts = ch.paras.mapIndexed { i, para ->
            val text = texts[i]; val row = TableRows.isRow(para)
            val b = StaticLayout.Builder.obtain(text, 0, text.length, p, avail)
                .setLineSpacing(0f, prefs.effLineSpacing).setIncludePad(false).setBreakStrategy(if (row) Layout.BREAK_STRATEGY_SIMPLE else breakStrategy)   // разбивка покрасивее рвала бы ряд посреди столбцов
            val flowing = flowing(para)
            if (para.kind == ParaKind.IMAGE) b.setMaxLines(1).setEllipsize(TextUtils.TruncateAt.END)
            b.setHyphenationFrequency(if (flowing || para.kind == ParaKind.EPIGRAPH) prefs.hyphenation.frequency else Layout.HYPHENATION_FREQUENCY_NONE)
            if (Build.VERSION.SDK_INT >= 26) b.setJustificationMode(
                if (justify && flowing && SystemType.justifies) Layout.JUSTIFICATION_MODE_INTER_WORD else Layout.JUSTIFICATION_MODE_NONE)
            b.build()
        }
        // последняя строка абзаца не растягивается ([stretch])
        if (justify && !SystemType.justifies) for ((i, l) in layouts.withIndex()) (texts[i] as? Spannable)?.let { t ->
            for (n in 0 until l.lineCount) stretch(i, n).let { if (it > 0) SystemType.stretch(t, l.getLineStart(n), l.getLineVisibleEnd(n), it) }
        }
        descent = p.fontMetrics.descent
        boxes = Array(layouts.size) { i ->
            val ref = ref(i)?.takeIf { it.key.isNotEmpty() } ?: return@Array null
            val (nw, nh) = images?.size(ref) ?: return@Array null
            // точка картинки - 1/160 дюйма, как в браузере: точка в точку графики и формулы на плотном экране не разглядеть
            var w = minOf((nw * ctx.resources.displayMetrics.density).toInt(), avail - 2 * imagePad).coerceAtLeast(1)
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
            ParaBlock(IntArray(l.lineCount) { lineTop(i, it) }, IntArray(l.lineCount) { lineBottom(i, it) }, gaps[i], keep)
        }
        var y = 0
        tops = IntArray(layouts.size) { i -> y += gaps[i]; y.also { y += lineBottom(i, layouts[i].lineCount - 1) } }
        height = y; chapterGap = (3 * p.textSize).toInt()
        notePaint = TextPaint(p).apply { textSize *= prefs.noteSize / 100f }
        if (prefs.notesBelow) findNotes()
        foot = if (notes.isEmpty()) null else FootNotes(notes.map { IntArray(it.layout.lineCount, it.layout::getLineBottom) }, (p.textSize / 2).toInt(), pageHeight / 3) { i, line -> marks[i to line].orEmpty().map { it.first } }
    }

    private fun findNotes() {
        val known = HashMap<Pair<String, String>, Int>()   // на одну сноску ссылаются и под разными номерами
        for ((i, para) in paras.withIndex()) if (!para.kind.stub) for (n in para.notes) {
            val body = doc.notes[n.id]?.joinToString("\n") { it.text }?.trim().orEmpty()
            if (body.isEmpty()) continue
            val k = known.getOrPut(n.id to n.label) {
                val label = n.label.trim().takeIf { !ReaderRules.numbered(body, it) }.orEmpty()
                val shown = if (prefs.tidySpaces) Spaces.hide(body) else body
                val text = SpannableString(if (label.isEmpty()) shown else "$label $shown")
                if (label.isNotEmpty()) text.setSpan(NoteColorSpan(), 0, label.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                notes += Note(n, body, text, noteLayout(text)); notes.size - 1
            }
            val at = (n.at - n.label.length).coerceIn(0, para.text.length)
            marks.getOrPut(i to layouts[i].getLineForOffset(at)) { ArrayList() } += k to para.start + at
        }
    }

    /** [lines] больше 0 - только первые строки, последняя с многоточием. Строки без выключки, и простой разбивки им хватает:
     *  с качественной глава с 200 сносками верстается заметно дольше. */
    private fun noteLayout(text: CharSequence, lines: Int = 0): StaticLayout =
        StaticLayout.Builder.obtain(text, 0, text.length, notePaint, avail).setLineSpacing(0f, prefs.effLineSpacing).setIncludePad(false)
            .setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE).setHyphenationFrequency(prefs.hyphenation.frequency)
            .apply { if (lines > 0) setMaxLines(lines).setEllipsize(TextUtils.TruncateAt.END) }.build()

    /** Сноски страницы сверху вниз, каждая один раз. [room] - место от низа текста до низа страницы: больше него они не займут,
     *  даже если у единственной строки меток не по высоте окна. */
    fun feet(span: PageSpan, room: Int): List<Foot> {
        val f = foot ?: return emptyList()
        val on = LinkedHashMap<Int, Int>()
        for (i in span.firstPara..span.lastPara)
            for (l in (if (i == span.firstPara) span.firstLine else 0) until if (i == span.lastPara) span.endLine else layouts[i].lineCount)
                for ((k, at) in marks[i to l].orEmpty()) on.getOrPut(k) { at }
        while (on.isNotEmpty() && f.least(on.keys) > room) on.remove(on.keys.last())
        val space = min(f.limit, room)
        var y = f.rule - f.height(on.keys, space)
        return on.entries.zip(f.lines(on.keys, space)).map { (e, n) ->
            val note = notes[e.key]; val l = note.layout
            Foot(note.ref, e.value, note.body, if (n == l.lineCount) l else noteLayout(note.shown, n), y).also { y += l.getLineBottom(n - 1) }
        }
    }

    /** Где над первой сноской провести черту: от ее верха вверх. */
    val ruleUp: Int get() = (foot?.rule ?: 0) / 2

    /** Картинка абзаца из книги (у IMAGE), без учета того, есть ли ее размеры. */
    fun ref(para: Int): ImageRef? = ch.paras[para].takeIf { it.kind == ParaKind.IMAGE }?.let { doc.images[it.start] }

    /** Картинка абзаца с размером на странице; null - не картинка или заглушка строкой. */
    fun image(para: Int): ImageBox? = boxes[para]

    /** Верх и низ строки абзаца от верха его layout: у картинки одна строка высотой блока. */
    fun lineTop(para: Int, line: Int): Int = if (boxes[para] != null) 0 else layouts[para].getLineTop(line)
    fun lineBottom(para: Int, line: Int): Int = boxes[para]?.let { it.h + 2 * imagePad } ?: layouts[para].getLineBottom(line)

    /** Строка абзаца на высоте [y] от его верха; выше и ниже абзаца - крайняя. */
    fun lineAt(para: Int, y: Int): Int = if (boxes[para] != null) 0 else layouts[para].getLineForVertical(y)
    /** Место [offset] книги на высоте от верха главы: верх его строки. */
    fun topOf(offset: Int): Int {
        val i = paras.indexOfLast { it.start <= offset }.coerceAtLeast(0)
        return tops[i] + lineTop(i, layouts[i].getLineForOffset(layoutOffset(i, offset)))
    }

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
        layouts[para].getLineBaseline(line) + ceil(descent * ParaStyles.sizeScale(paras[para].kind, headings)).toInt()

    companion object {
        /** Абзацы, перед которыми кончилось название главы. Подзаголовок посреди главы - не название, между строками названия просвета нет. */
        internal fun afterHead(paras: List<Para>): BooleanArray {
            var name = false
            return BooleanArray(paras.size) { i ->
                val head = paras[i].kind == ParaKind.TITLE || paras[i].kind == ParaKind.SUBTITLE && (i == 0 || name)
                (name && !head).also { name = head }
            }
        }
        /** Android 15: выравнивая строку, система рисует ее без расстояния между буквами, а место под него уже отвела. Строка не
         * достает до края, и подсветка мимо слов. Проверяется рисунком: в какой версии исправят, неизвестно. */
        val losesSpacing: Boolean by lazy {
            if (Build.VERSION.SDK_INT < 35) return@lazy false
            val p = TextPaint().apply { textSize = 40f; letterSpacing = 0.5f; color = -1 }; val w = 700
            val l = StaticLayout.Builder.obtain("нннн нннн ".repeat(6), 0, 60, p, w).setJustificationMode(Layout.JUSTIFICATION_MODE_INTER_WORD).build()
            val b = Bitmap.createBitmap(w, l.getLineBottom(0), Bitmap.Config.ARGB_8888).also { l.draw(Canvas(it)) }
            // 20 px - буква: ее место в конце строки может занять половина расстояния
            (w - 40 until w).none { x -> (0 until b.height).any { b.getPixel(x, it) != 0 } }
        }
        /** Сколько букв должно входить в строку, чтобы выравнивать ее по ширине. */
        private const val MIN_JUSTIFIED = 28
        private const val SAMPLE = "средняя ширина буквы в обычном тексте книги"
        private fun TextPaint.dress(prefs: ReadingPrefs, lang: String) = apply {
            textSize = ParaStyles.emPx(prefs.ctx, prefs); typeface = prefs.resolveTypeface()
            textLocale = Hyphens.locale(lang); isFakeBoldText = prefs.effBold; letterSpacing = prefs.letterSpacingEm
        }
        private fun short(width: Int, p: TextPaint) = width < MIN_JUSTIFIED * p.measureText(SAMPLE) / SAMPLE.length
        /** На странице с текстом шириной [width] px строки короткие (крупный шрифт, узкое окно), в них два-три пробела: растянутые, они стали
         *  бы дырами. Выравниваются, только если попросили ([ReadingPrefs.justifyShort]). */
        fun shortLines(prefs: ReadingPrefs, width: Int): Boolean = short(width, TextPaint().dress(prefs, "ru"))
    }

    private fun flowing(p: Para) = (p.kind == ParaKind.TEXT || p.kind == ParaKind.CITE) && !TableRows.isRow(p)
    private fun justified(para: Int) = justify && flowing(paras[para])

    /** На сколько px выключка по ширине раздвинула каждый пробел строки. Layout.getPrimaryHorizontal отвечает так, будто ее
     *  нет (где система это уже исправила, остаток до края 0, и добавлять нечего). */
    private fun stretch(para: Int, line: Int): Float {
        val l = layouts[para]
        if (!justified(para) || line == l.lineCount - 1) return 0f
        val a = l.getLineStart(line); val b = l.getLineVisibleEnd(line)
        val spaces = (a until b).count { l.text[it] == ' ' }
        if (spaces == 0) return 0f
        // слово разорвано переносом: дефис рисуется, но в тексте его нет
        val hyphen = if (b == l.getLineEnd(line) && l.text[b - 1].isLetter() && l.text[b].isLetter()) l.paint.measureText("-") else 0f
        return ((l.width - hyphen - natural(l, line, b)) / spaces).coerceAtLeast(0f)
    }

    /** Место знака без выключки; конец строки - на этой строке, а не в начале следующей. */
    private fun natural(l: Layout, line: Int, offset: Int): Float =
        if (offset < l.getLineEnd(line)) l.getPrimaryHorizontal(offset)
        else l.getPrimaryHorizontal(offset - 1).let { it + l.paint.measureText(l.text, offset - 1, offset) }

    /** Место знака [offset] в строке [line], каким оно нарисовано (px от левого края текста). */
    fun x(para: Int, line: Int, offset: Int): Float {
        val l = layouts[para]
        val end = l.getLineVisibleEnd(line)
        if (offset >= end && line < l.lineCount - 1 && stretch(para, line) > 0) return l.width.toFloat()
        return natural(l, line, offset) + stretch(para, line) * (l.getLineStart(line) until min(offset, end)).count { l.text[it] == ' ' }
    }

    /** Знак под точкой [x] строки [line]. */
    fun offsetAt(para: Int, line: Int, x: Float): Int {
        val l = layouts[para]
        val add = stretch(para, line)
        var back = 0f
        if (add > 0) for (i in l.getLineStart(line) until l.getLineVisibleEnd(line)) if (l.text[i] == ' ') {
            val at = l.getPrimaryHorizontal(i); if (x < at + back) break
            if (x < at + back + add) { back = x - at; break }   // в самом раздвинутом пробеле: это он, а не буквы слева
            back += add
        }
        return l.getOffsetForHorizontal(line, x - back)
    }

    /** Выделение [a, b) абзаца: как Layout.getSelectionPath, но на раздвинутых строках - по нарисованным местам, и без просвета на
     *  дефисе переноса. */
    fun selection(para: Int, a: Int, b: Int, out: Path) {
        val l = layouts[para]
        if (!justified(para) && (a until b).any(l::isRtlCharAt)) { l.getSelectionPath(a, b, out); return }
        out.reset()
        val l0 = l.getLineForOffset(a); val l1 = l.getLineForOffset(b - 1)
        fun add(x0: Float, x1: Float, from: Int, to: Int) = out.addRect(x0, l.getLineTop(from).toFloat(), x1, l.getLineBottom(to).toFloat(), Path.Direction.CW)
        if (l0 == l1) { add(x(para, l0, a), x(para, l0, b), l0, l0); return }
        add(x(para, l0, a), l.width.toFloat(), l0, l0)
        if (l1 > l0 + 1) add(0f, l.width.toFloat(), l0 + 1, l1 - 1)
        add(0f, x(para, l1, b), l1, l1)
    }

    fun pages(pageHeight: Int): List<Page> {
        if (blocks.isEmpty()) return emptyList()
        // запас под выносные последней строки страницы (не 0 только при межстрочном < 1)
        val over = layouts.indices.maxOf { i -> if (boxes[i] != null) 0 else (0 until layouts[i].lineCount).maxOfOrNull { inkBottom(i, it) - layouts[i].getLineBottom(it) } ?: 0 }
        val spans = Paginator.paginate(blocks, pageHeight - over.coerceAtLeast(0), prefs.widows, foot)
        val chapterEnd = ch.start + ch.paras.sumOf { it.text.length + 1 }
        val starts = spans.map { modelOffset(it.firstPara, layouts[it.firstPara].getLineStart(it.firstLine)) }
        return spans.mapIndexed { i, s -> Page(chapter, s, starts[i], if (i + 1 < spans.size) starts[i + 1] else chapterEnd) }
    }
}
