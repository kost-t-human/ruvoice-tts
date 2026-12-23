package ru.kost.ruvoice.text

/** "Прочитать по знакам": слово книги так, как оно в ней написано, до всякой нормализации. Имена букв и знаков - те же, что для
 * экранного чтеца ([TextLayer.letterName], [TextLayer.symbolName]). */
object SignBySign {
    private val CHUNK = Regex("[^\\s\\p{Z}]+")
    private const val QUOTES = "\"'«»“”„‘’"
    private const val STOPS = ",.;:!?…"
    /** Латинские буквы, которые на глаз не отличить от русских. */
    private const val ALIKE = "aceopxykABCEHKMOPTXY"
    /** Мягкий перенос, ударение над буквой, невидимые знаки. */
    private val SILENT = setOf(CharCategory.FORMAT, CharCategory.NON_SPACING_MARK, CharCategory.CONTROL)
    /** Тот же знак другого начертания: имени у него нет. */
    private val SAME = mapOf('’' to '\'', '‘' to '\'', '“' to '"', '”' to '"', '„' to '"', '‑' to '-', '‐' to '-', '―' to '—')

    private class Words(val cyrillic: String, val latin: String, val upper: String, val unknown: String)
    private fun words(layer: TextLayer) = when (layer.code) {
        "be" -> Words("беларуская", "лацінская", "вялікая", "невядомы знак")
        "uk" -> Words("українська", "латинська", "велика", "невідомий знак")
        else -> Words("русская", "латинская", "заглавная", "неизвестный знак")
    }
    private fun digit(c: Char, layer: TextLayer) = when (layer.code) { "be" -> BelNormalizer.digits("$c"); "uk" -> UkNumbers.digits("$c"); else -> SpanSay.digitWords[c - '0'] }

    /** Слова текста между пробелами, без кавычек, скобок и знаков предложения по краям: "(А0-01)," - "А0-01". */
    fun all(text: String): List<IntRange> = CHUNK.findAll(text).map { trim(text, it.range) }.toList()
    /** Слово, на которое показали; конец слова тоже считается. */
    fun at(text: String, at: Int): IntRange? = CHUNK.findAll(text).firstOrNull { at in it.range.first..it.range.last + 1 }?.let { trim(text, it.range) }

    private fun trim(text: String, r: IntRange): IntRange {
        var a = r.first; var b = r.last
        fun even(open: Char, close: Char) = (a..b).count { text[it] == open } == (a..b).count { text[it] == close }
        while (a <= b) {
            val x = text[a]; val y = text[b]
            if (y in STOPS || y in QUOTES || y == ')' && !even('(', ')') || y == ']' && !even('[', ']')) b--
            else if (x in QUOTES || x == '(' && (y == ')' || !even('(', ')')) || x == '[' && (y == ']' || !even('[', ']'))) a++
            else return a..b
        }
        return r   // одни знаки: их и назвать
    }

    /** Имя [n] целиком: в перечне модель глотает его гласную ("энн": на "э" 25 мс у aidar, слышно одно "н"; замер 23.12.2026).
     * Удвоенная звучит 100-200 мс. Перед "заглавная" ([more]) последняя и так полная. */
    private fun full(n: String, more: Boolean): String {
        if (' ' in n) return n
        val a = if (n.length > 2 && n.startsWith("+э") && n[2] != 'э') "+э" + n.drop(1) else n
        return if (!more && a.last() in "аеёиоуыэюя" && a[a.length - 2] != a.last()) a + a.last() else a
    }

    /** Каждый знак слова [word] по имени: "А0-01" - "а заглавная, ноль, дефис, ноль, один". Русские и похожие на них латинские
     * буквы вместе - у каждой назван алфавит. Невидимое (мягкий перенос, ударение над буквой) молчит, о знаке без имени сказано. */
    fun say(word: String, layer: TextLayer): String {
        val w = words(layer)
        // знаки вне основной плоскости (эмодзи) - один, а не два
        val signs = word.filter { !it.isLowSurrogate() && it.category !in SILENT }
        fun alphabet(c: Char) = if (c in 'a'..'z' || c in 'A'..'Z') w.latin else if (c in '\u0400'..'\u052F') w.cyrillic else null
        val mixed = signs.any { alphabet(it) == w.cyrillic } && signs.any { it in ALIKE || layer.code != "ru" && it in "iI" }
        return signs.mapIndexed { i, c ->
            // последнее имя модель комкает, если его не растянуть; тире перед "ы" нужно только запросу из одной буквы
            val last = i == signs.lastIndex && !c.isUpperCase()
            val letter = layer.letterName(c, lone = last, end = last)?.removePrefix("— ")?.let { if (layer.code == "ru") full(it, c.isUpperCase()) else it }
            if (c in '0'..'9') digit(c, layer)
            else if (letter != null) listOfNotNull(if (mixed) alphabet(c) else null, letter, if (c.isUpperCase()) w.upper else null).joinToString(" ")
            else layer.symbolName(SAME[c] ?: c, punct = true) ?: w.unknown
        }.joinToString(", ")
    }
}
