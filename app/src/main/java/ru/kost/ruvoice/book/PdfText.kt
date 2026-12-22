package ru.kost.ruvoice.book

/**
 * Страницы PDF ([PdfService]) -> текст для [TxtBook], страницы через \f. В PDF нет ни абзацев, ни колонтитулов, одни строки. Здесь то,
 * что видно, только пока страницы раздельны, остальное чистит TxtBook. Пороги подобраны на 16 файлах.
 */
internal object PdfText {
    private const val EDGE = 2

    /** [pages] - по порядку, null - страница не прочлась. [BookError] PICTURES - одни картинки, FONTS - буквы без кодировки.
     *  [isWord] - как у [TxtBook.parse]. */
    fun text(pages: List<String?>, isWord: (String) -> Boolean = { false }): String {
        // дефис в конце строки система отдает и знаком \u0002
        val ls = pages.map { (it ?: "").replace(hyphen, "-\n").split(eol).toMutableList() }
        var signs = 0; var letters = 0; var odd = 0
        for (p in ls) for (l in p) for (c in l) if (c > ' ') { signs++; if (c.isLetter()) { letters++; if (c in 'À'..'ÿ') odd++ } }
        val read = pages.count { it != null }; if (read == 0) throw BookError(BookError.Reason.DAMAGED, "pdf")
        if (signs < read * 20) throw BookError(BookError.Reason.PICTURES, "pdf")
        // кириллица в шрифте без таблицы Unicode. Во французском и немецком таких букв единицы процентов
        if (odd * 3 > letters) throw BookError(BookError.Reason.FONTS, "pdf")
        dropEdges(ls)
        return join(ls.joinToString("\u000C") { glue(it) }, isWord)
    }

    /** Дефис в конце строки -> мягкий перенос, и TxtBook склеит слово без вопросов. В словаре аппки только имена, глагол и наречие он оставил бы
     *  с дефисом ("посмот-реть"), а в PDF это каждый четвертый перенос. Дефис остается у похожего на составное слово и у того, что есть в словаре: его
     *  рассудит сам TxtBook. */
    private fun join(s: String, isWord: (String) -> Boolean): String {
        val whole by lazy { compound.findAll(s.lowercase()).mapTo(HashSet()) { it.value } }
        return broken.replace(s) { m ->
            val x = m.groupValues[1].lowercase(); val y = m.groupValues[3]
            val stays = x.length < 2 || y.length < 2 || x == y || y in tails || x in heads || x == "по" && poRe.containsMatchIn(y) || x == "из" && (y == "за" || y == "под") || "$x-$y" in pairs ||
                "$x-$y" in whole || isWord(x + y) || isWord(y) && (isWord(x) || x.length > 3 && x.last() in "ое")
            if (stays) m.value else m.groupValues[1] + "\u00AD" + m.groupValues[2]
        }
    }
    private val broken = Regex("([А-Яа-яЁё]+)-([ \\n\u000C]*[\\n\u000C] *)(?=([а-яё]+))")
    private val compound = Regex("[а-яё]+-[а-яё]+")
    private val tails = setOf("то", "либо", "нибудь", "таки", "ка")
    private val heads = setOf("кое", "кой", "во", "в")
    private val poRe = Regex("(ски|цки|[ое]му)$")
    private val pairs = setOf("мало-помалу", "давным-давно", "туда-сюда", "видимо-невидимо", "крест-накрест", "худо-бедно", "всего-навсего", "более-менее", "как-никак", "подобру-поздорову")
    private val hyphen = Regex("[\u0002\uFFFE](\r\n?|\n)?")
    private val eol = Regex("\r\n?|\n")

    /** Колонтитулы и номера: две верхние и две нижние строки, которые повторяются на трети страниц. Число в строке считается повтором, если растет вместе со
     *  страницами: "Степь 57" - колонтитул, а "Глава 5" над каждой главой нет.
     *  ponytail: на листе с двумя страницами книги номер растет на два, "Степь 57" там останется, номер без слов снимется. */
    private fun dropEdges(ls: List<MutableList<String>>) {
        val count = HashMap<String, Int>(); val edges = ls.map { p -> val i = p.indices.filter { p[it].isNotBlank() }; (i.take(EDGE) + i.takeLast(EDGE)).distinct() }
        for ((n, p) in ls.withIndex()) for (k in edges[n].flatMapTo(HashSet()) { keys(p[it].trim(), n) }) count[k] = (count[k] ?: 0) + 1
        val need = maxOf(3, (ls.size * 3 + 9) / 10)
        val numbered = count.any { (k, c) -> c >= need && NUM in k }
        for ((n, p) in ls.withIndex()) for (i in edges[n].asReversed()) {
            val s = p[i].trim(); val k = keys(s, n)
            // номер, который не в ряду остальных, - номер главы; ряда нет - любое число с краю страницы
            val lone = (i == edges[n].first() || i == edges[n].last()) && s.length <= 4 && s.all { it in '0'..'9' } && (!numbered || k.any { NUM in it && count[it]!! > 1 })
            if (lone || k.any { count[it]!! >= need }) p.removeAt(i)
        }
    }

    private const val NUM = '\u0000'
    private val number = Regex("(?<!\\d)\\d{1,4}(?!\\d)")
    /** Сама строка и она же, где вместо одного из чисел его отрыв от номера страницы. */
    private fun keys(s: String, page: Int): List<String> = if (s.length > 100 || s.none { it.isLetterOrDigit() }) emptyList()
        else listOf(s) + number.findAll(s).map { s.replaceRange(it.range, "$NUM${it.value.toInt() - page}") }

    /** Верхний индекс и знак за ним система отдает отдельной строкой: "[4]", ". Потом". Список литературы и многоточие в начале строки не трогаем. */
    private fun glue(p: List<String>): String {
        val sb = StringBuilder()
        for ((i, l) in p.withIndex()) {
            val s = l.trimStart(); val had = sb.lastOrNull { !it.isWhitespace() }
            val mark = ref.find(s)
            val joint = when {
                i == 0 || had == null -> null
                mark != null -> if (had in ".!?" && s.substring(mark.value.length).trimStart().firstOrNull()?.isUpperCase() == true) null else " "
                tail.containsMatchIn(s) -> ""
                else -> null
            }
            if (joint == null) { if (i > 0) sb.append('\n'); sb.append(l) } else { while (sb.last().isWhitespace()) sb.setLength(sb.length - 1); sb.append(joint).append(s) }
        }
        return sb.toString()
    }
    private val ref = Regex("^\\[\\d{1,3}(?:[,–-] ?\\d{1,3})*]")
    private val tail = Regex("^(?:[,;:!?)»]|\\.(?!\\.))")
}
