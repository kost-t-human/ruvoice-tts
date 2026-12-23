package ru.kost.ruvoice.book

/** Лишние пробелы самой книги перед знаком ("Корсаков .", "лаяла , а") и после открывающего ("« Круто"). Разбор их не трогает:
 * от настройки ReadingPrefs.tidySpaces места, закладки и правки книги не сдвигаются. */
object Spaces {
    /** Невидимый знак нулевой ширины, строку на нем не рвут. */
    const val HIDDEN = '\u2060'

    /** [s] той же длины, лишние пробелы стали [HIDDEN]. Только у русского текста: у французов пробел перед знаком нужен,
     *  у немцев кавычки наоборот. Смайлики, ". . ." и ".NET" не трогаются. */
    fun hide(s: String): String {
        val c = s.toCharArray()
        for (i in 1 until s.length - 1) if (s[i] == ' ' && loose(s, i)) c[i] = HIDDEN
        return String(c)
    }

    /** [s] без лишних пробелов: там, где места в книге не нужны. */
    fun drop(s: String) = hide(s).replace(HIDDEN.toString(), "")

    private fun loose(s: String, i: Int): Boolean {
        val a = s[i - 1]; val c = s[i + 1]; val next = s.getOrNull(i + 2)
        fun cyr(x: Char) = x in '\u0400'..'\u04FF'
        fun open(l: Char, r: Char) = s.lastIndexOf(l, i) > s.lastIndexOf(r, i)
        if (a == '«' || a == '(') return cyr(c) && (i < 2 || s[i - 2].let { it.isWhitespace() || it in "(—–-" })
        if (!cyr(a) && a !in '0'..'9' && a !in "»)") return false
        return when (c) {
            ',', '.' -> (next == null || !next.isLetterOrDigit() && next != '.') && !s.startsWith(". .", i + 1)
            ':', ';' -> next == null || next.isWhitespace()
            '!', '?' -> true
            ')' -> open('(', ')')
            '»' -> open('«', '»')
            else -> false
        }
    }
}
