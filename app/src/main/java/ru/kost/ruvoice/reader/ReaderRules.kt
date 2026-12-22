package ru.kost.ruvoice.reader

import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.book.Chapter
import ru.kost.ruvoice.book.Para
import ru.kost.ruvoice.book.ParaKind
import ru.kost.ruvoice.player.LiveState
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale

/** Экран книги: решения без Android. */
object ReaderRules {
    /** Чтение остановил таймер, и места с тех пор никто не менял. */
    fun asleep(s: LiveState): Boolean = !s.playing && s.slept != null && s.offset == s.slept.last

    /** Место, за которым следит экран: читаемое слово, а после остановки таймером - начало проспанного. */
    fun place(s: LiveState): Int = if (asleep(s)) s.slept!!.first else s.offset

    /** Страница [p] показывает читаемое. На паузе место отходит к началу предложения, и если оно началось на прошлой
     * странице, назад листать незачем: хватает любого куска этого предложения. */
    fun onPage(p: Page, s: LiveState): Boolean {
        if (place(s) in p.startOffset until p.endOffset) return true
        val r = s.sentence
        return !s.playing && !asleep(s) && r != null && r.first < p.endOffset && r.last >= p.startOffset
    }

    /** Главы для оглавления, номера глав и "Где я" - только отсюда. */
    fun toc(doc: BookDoc): List<Chapter> = doc.chapters.filter { it.paras.isNotEmpty() }
    /** Номер главы из [toc] с местом [offset]. */
    fun tocIndex(toc: List<Chapter>, offset: Int): Int = toc.indexOfLast { it.start <= offset }.coerceAtLeast(0)

    /** Название главы [i]; без названия - [numbered] от ее номера. */
    fun chapterName(toc: List<Chapter>, i: Int, numbered: (Int) -> String): String = toc[i].title.replace(Regex("\\s+"), " ").trim().ifEmpty { numbered(i + 1) }

    /** Остаток таймера в минутах, последняя неполная минута - 1. */
    fun minutes(leftMs: Long): Int = ((leftMs + 59_999) / 60_000).toInt()

    /** 1.25 -> "1,25", 1.0 -> "1". */
    fun tempo(v: Float, locale: Locale): String = DecimalFormat("0.##", DecimalFormatSymbols(locale)).format(v.toDouble())

    /** Темп на сетке 0.05, как у ползунка. */
    fun snapTempo(v: Float): Float = (Math.round(v * 20) / 20f).coerceIn(0.5f, 3f)

    fun para(doc: BookDoc, offset: Int): Para = doc.paraAt(offset).let { (c, p) -> doc.chapters[c].paras[p] }

    /** Текст куска книги внутри одного абзаца; у иллюстрации - ее описание. */
    fun text(doc: BookDoc, r: IntRange): String {
        val p = para(doc, r.first)
        if (p.kind == ParaKind.IMAGE) return doc.images[p.start]?.spokenAlt().orEmpty()
        val a = (r.first - p.start).coerceIn(0, p.text.length)
        return p.text.substring(a, (r.last + 1 - p.start).coerceIn(a, p.text.length)).trim()
    }

    /** Первые [n] слов с места [offset], чтобы узнать его на слух и на глаз. */
    fun firstWords(doc: BookDoc, offset: Int, n: Int = 6): String {
        val p = para(doc, offset)
        val words = text(doc, offset..(p.start + p.text.length)).split(Regex("\\s+")).filter { it.isNotEmpty() }
        return if (words.size <= n) words.joinToString(" ") else words.take(n).joinToString(" ").trimEnd(',', ';', ':', '-', '—', '–', ' ') + "…"
    }
}
