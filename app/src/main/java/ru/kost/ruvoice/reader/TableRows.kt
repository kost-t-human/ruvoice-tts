package ru.kost.ruvoice.reader

import android.graphics.Canvas
import android.graphics.Paint
import android.text.Layout
import android.text.Spannable
import android.text.Spanned
import android.text.TextPaint
import android.text.style.LeadingMarginSpan
import android.text.style.RelativeSizeSpan
import android.text.style.ReplacementSpan
import ru.kost.ruvoice.book.Para
import ru.kost.ruvoice.book.ParaKind
import kotlin.math.ceil

/** Таблицы на странице. Ряд таблицы - абзац с табуляциями между ячейками (ParaBuilder.cell): вместо запятой с табуляцией рисуется пустое
 *  место до своего столбца. Ряд, который в столбцы не влез (длинная шапка на узком экране), идет строкой с чертой между ячейками. */
object TableRows {
    fun isRow(p: Para) = p.kind == ParaKind.TEXT && '\t' in p.text

    /** Ячейка в столбце [col] шириной [w]. */
    class Cell(val col: Int, val w: Float)
    private val sepRe = Regex(",?\t+")

    /** Левые края столбцов; [fits] - какие ряды по ним встали. Последняя ячейка ряда может переноситься, если ей осталось [least]. */
    class Columns(val x: FloatArray, val fits: BooleanArray)
    fun columns(rows: List<List<Cell>>, avail: Float, gap: Float, most: Float, least: Float): Columns {
        val fits = BooleanArray(rows.size) { true }; val n = rows.maxOf { r -> r.maxOf { it.col } } + 1
        fun edges(g: Float): FloatArray {
            val x = FloatArray(n)
            // пары "ячейка - следующая в ряду" по столбцу следующей: левые края к этому времени известны
            for (c in 1 until n) { x[c] = x[c - 1]; for ((i, r) in rows.withIndex()) if (fits[i]) for (k in 1 until r.size) if (r[k].col == c) x[c] = maxOf(x[c], x[r[k - 1].col] + r[k - 1].w + g) }
            return x
        }
        /** Правый край таблицы; [short] - длинная последняя ячейка в счет только началом. */
        fun end(x: FloatArray, short: Boolean): Float = rows.indices.maxOf { i -> if (!fits[i]) 0f else rows[i].last().let { x[it.col] + if (short) minOf(it.w, least) else it.w } }
        while (fits.count { it } > if (rows.size > 1) 1 else 0) {   // один ряд столбцами среди строк с чертой - каша
            val x = edges(gap)
            if (end(x, true) <= avail) return Columns(edges((gap + (avail - end(x, false)) / n).coerceIn(gap, most)), fits)
            // мешает самая широкая ячейка какого-то столбца: убрать тот ряд, без которого таблица станет уже всего
            val on = rows.indices.filter { fits[it] }
            val out = (0 until n).mapNotNull { c -> on.maxByOrNull { i -> rows[i].firstOrNull { it.col == c }?.w ?: 0f } }.distinct()
            fits[out.minWith(compareBy({ i -> fits[i] = false; end(edges(gap), true).also { fits[i] = true } }, { i -> -rows[i].sumOf { it.w.toDouble() } }))] = false
        }
        return Columns(FloatArray(n), BooleanArray(rows.size))
    }

    /** Расставить столбцы в рядах [paras], тексты которых - [texts]. */
    fun align(paras: List<Para>, texts: List<CharSequence>, paint: TextPaint, avail: Int) {
        var i = 0
        while (i < paras.size) {
            if (!isRow(paras[i])) { i++; continue }
            // ponytail: длинная таблица равняется кусками по BLOCK рядов, лишние ряды ищутся по одному
            var j = i; while (j < paras.size && j - i < BLOCK && isRow(paras[j])) j++
            table((i until j).map { texts[it] as Spannable }, paint, avail.toFloat()); i = j
        }
    }

    private fun table(rows: List<Spannable>, paint: TextPaint, avail: Float) {
        for (t in rows) t.getSpans(0, t.length, LeadingMarginSpan::class.java).forEach(t::removeSpan)   // красной строки у ряда нет, и в ширину ячейки она бы вошла
        val seps = rows.map { sepRe.findAll(it).toList() }
        fun measure() = rows.mapIndexed { i, t ->
            var col = 0; var from = 0; val out = ArrayList<Cell>()
            for (m in seps[i]) { if (m.range.first > from) out += Cell(col, ceil(Layout.getDesiredWidth(t, from, m.range.first, paint))); col += m.value.count { it == '\t' }; from = m.range.last + 1 }
            if (from < t.length) out += Cell(col, ceil(Layout.getDesiredWidth(t, from, t.length, paint)))
            out.ifEmpty { listOf(Cell(0, 0f)) }
        }
        fun fit(cells: List<List<Cell>>, em: Float) = columns(cells, avail, 0.5f * em, 3 * em, 0.3f * avail)
        // чуть не влезла - таблица мельче, но не больше чем на пятую часть и только если столбцами встанет больше рядов
        val full = measure()
        val small = SIZES.maxBy { k -> fit(full.map { r -> r.map { Cell(it.col, it.w * k) } }, paint.textSize * k).fits.count { it } }   // поровну - крупнее
        val em = paint.textSize * small; var cells = full
        if (small < 1) { for (t in rows) t.setSpan(RelativeSizeSpan(small), 0, t.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE); cells = measure() }
        val c = fit(cells, em)
        for ((i, t) in rows.withIndex()) {
            val row = cells[i]; var k = 0
            for (m in seps[i]) {
                val lead = m.range.first == 0; val next = if (lead) 0 else ++k
                val gap = if (!c.fits[i]) -1f else if (next >= row.size) 0f else c.x[row[next].col] - if (lead) 0f else c.x[row[next - 1].col] + row[next - 1].w
                t.setSpan(if (gap < 0 && lead) Gap(0f) else if (gap < 0) Gap(em, bar = true) else Gap(gap), m.range.first, m.range.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            t.setSpan(LeadingMarginSpan.Standard(0, if (c.fits[i]) c.x[row.last().col].toInt() else em.toInt()), 0, t.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }
    private const val BLOCK = 200; private val SIZES = listOf(1f, 0.9f, 0.8f)

    /** Пустое место шириной [w]; [bar] - с чертой посередине. */
    private class Gap(private val w: Float, private val bar: Boolean = false) : ReplacementSpan() {
        override fun getSize(paint: Paint, text: CharSequence?, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int { fm?.let(paint::getFontMetricsInt); return w.toInt() }
        override fun draw(canvas: Canvas, text: CharSequence?, start: Int, end: Int, x: Float, top: Int, y: Int, bottom: Int, paint: Paint) {
            if (!bar) return
            val was = paint.color; val wide = paint.strokeWidth
            paint.color = (was and 0xFFFFFF) or 0x60000000; paint.strokeWidth = paint.textSize / 16
            canvas.drawLine(x + w / 2, y + paint.ascent() * 0.8f, x + w / 2, y + paint.descent() * 0.6f, paint)
            paint.color = was; paint.strokeWidth = wide
        }
    }
}
