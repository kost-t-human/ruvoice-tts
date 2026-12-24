package ru.kost.ruvoice.text

/**
 * Правило caps_note: после слова или нескольких слов подряд, набранных заглавными, - пояснение («это был ОН, написано
 * заглавными буквами, а не я»). Автор так выделяет, а на слух слово обычное (просьба с 4pda, 24.12.2026).
 *
 * Молчит там, где заглавные - не выделение: сокращения («США», «НАТО»), римские числа, абзац целиком (заголовок; но реплика и
 * крик со «!» - выделение), имя перед репликой в пьесе («ГАМЛЕТ. Быть или не быть»). Латиница не в счет: выделенное
 * английское слово от сокращения не отличить. Заглавные внутри слова - [parts].
 */
object CapsNote {
    private const val U = "А-ЯЁІЎЄЇҐ"
    private const val WORD = """(?<![\p{L}\d_+@#/.]|[\p{L}\d]-)[$U](?:[$U]|[-'’ʼ+\u0301](?=[$U]))*(?!\u0301?[\p{L}\d_@/]|-[\p{L}\d]|\.[\p{L}\d])"""
    private val wordRe = Regex(WORD)
    /** Слова подряд: через пробел, запятую, тире. */
    private val runRe = Regex("""$WORD(?:(?:[ \t]*,|[ \t]+[–—-])?[ \t]+$WORD)*""")
    private const val CLOSERS = "*»”\"“)"
    /** Конец фразы на «!» или «?»: дальше ничего или новая фраза. */
    private val shoutRe = Regex("""[!?…]*[!?][.!?…]*[$CLOSERS]*(?=\s*$|\s+(?:[–—-]\s+)?[«„"(]?\p{Lu})""")
    private val speakerRe = Regex("""\s*[.:(]""")
    private val headRe = Regex("""^\P{L}*(?:Глава|Часть|Книга|Том|Раздел|Приложение|Действие|Акт|Сцена)(?!\p{L})""", RegexOption.IGNORE_CASE)
    private val lowerWordRe = Regex("""(?<!\p{L})\p{Ll}""")
    /** Сокращения, которые читают словом, а строчными такое слово в словарях есть. */
    // ponytail: список, а не словарь сокращений; пополнять по жалобам
    private val ACRONYMS = ("СПИД ЗАГС ВУЗ КАМАЗ ГУЛАГ ОПЕК НЭП ГАИ УАЗ ВАЗ ЛАЗ КРАЗ МИГ ИЛ ТУ АН ЯК ГУМ РАН ВОЗ ОБСЕ ПАСЕ ФИФА ФИАТ " +
        "СМЕРШ ОМОН ЖЭК МИД ГОСТ МХАТ СИЗО ДОТ ДЗОТ САМБО КАСКО ОСАГО БАМ НАТО ООН ОСОАВИАХИМ ГЛОНАСС РОСНАНО").split(' ').toSet()

    /** [known] - слово (строчными) есть в словарях языка. */
    fun apply(text: String, note: String, known: (String) -> Boolean): String {
        if (note.isBlank()) return text
        val runs = runRe.findAll(text).toList()
        if (runs.isEmpty()) return text
        val start = text.indexOfFirst { it.isLetterOrDigit() }
        val reply = text.take(start).any { it in "–—-" }
        val whole = text.none { it.isLowerCase() }
        if (!reply && if (whole) '!' !in text.takeLast(4) else heading(text)) return text
        // между ними нет строчных - выделено одно: пояснение после последнего
        val groups = ArrayList<MutableList<MatchResult>>()
        for (r in runs) {
            if (!whole && r.range.first == start && speakerRe.matchesAt(text, r.range.last + 1)) continue   // «ГАМЛЕТ. Быть…», «ВРАЧ: …»
            val last = groups.lastOrNull()?.last()
            if (last != null && text.substring(last.range.last + 1, r.range.first).none { it.isLowerCase() }) groups.last() += r else groups += mutableListOf(r)
        }
        val out = StringBuilder(); var at = 0
        for (g in groups) {
            if (g.none { r -> wordRe.findAll(r.value).any { word(it.value, known) } }) continue
            at = put(out, text, at, g.last().range.last + 1, note)
        }
        return out.append(text, at, text.length).toString()
    }

    /** Дописать [text] с [at] до слова, что кончается на [wordEnd], и пояснение; откуда продолжать. */
    private fun put(out: StringBuilder, text: String, at: Int, wordEnd: Int, note: String): Int {
        var end = wordEnd
        while (end < text.length && text[end] in CLOSERS) end++
        val shout = shoutRe.matchAt(text, end)
        if (shout != null) { end = shout.range.last + 1; out.append(text, at, end).append(' ').append(note.replaceFirstChar { it.uppercaseChar() }).append('.') }
        else {
            out.append(text, at, end).append(", ").append(note)
            val next = text.substring(end).trimStart()
            if (next.isNotEmpty() && next[0].let { it.isLetterOrDigit() || it in "«„\"“(*" }) out.append(',')
        }
        return end
    }

    /** Правило caps_part: заглавными набрана часть слова («приРОДа» - «природа, написано род заглавными буквами»; просьба с
     * 4pda, 24.12.2026). [note] - фраза, где `*` - место для этих букв. Молчит о названиях не из словаря («МакКой», «ВКонтакте»), о
     * сокращении с окончанием («СПИДа», «КамАЗы») и об одной гласной: так пишут ударение («бОльшую»). */
    fun parts(text: String, note: String, known: (String) -> Boolean): String {
        if (note.isBlank()) return text
        val out = StringBuilder(); var at = 0
        for (m in mixedRe.findAll(text)) {
            val w = m.value.filter { it != '+' && it != '\u0301' }
            // первая заглавная перед строчной - обычное начало фразы или имя
            val runs = upperRe.findAll(w).filter { it.range.first > 0 || it.value.length > 1 }.map { it.value }.toList()
            // без гласных - единицы: «кВт», «МГц»
            if (runs.isEmpty() || w.none { it.uppercaseChar() in VOWELS } || runs.size == 1 && runs[0].let { it.length == 1 && it[0] in VOWELS }) continue
            if (acronymRe.matches(w) || w.uppercase().let { u -> ACRONYMS.any { u.startsWith(it) && (u.length == it.length || u.substring(it.length).lowercase() in ENDINGS || w.startsWith(it)) } }) continue
            val low = w.lowercase()
            // в словарях ударений нет части глаголов: «поНИмать» строчной начинается и так, у названий первая заглавная
            val plain = w.length > 5 && w[0].isLowerCase() && '-' !in w && runs.any { it.length > 1 }
            if (!plain && !known(low) && low !in CAPS_WORDS && low.replace(particleRe, "").let { it == low || !known(it) && it !in CAPS_WORDS }) continue
            val letters = runs.joinToString(", ") { r ->
                if (r.length > 1 && r.any { it in VOWELS }) r.lowercase() else r.mapNotNull { Abbrev.letterName(it) }.joinToString(" ")
            }
            val said = (if (runs.sumOf { it.length } == 1) note.replace("заглавными буквами", "заглавной буквой") else note)
                .let { if ('*' in it) it.replace("*", letters) else "$it $letters" }
            at = put(out, text, at, m.range.last + 1, said)
        }
        return if (at == 0) text else out.append(text, at, text.length).toString()
    }
    private val mixedRe = Regex("""(?<![\p{L}\d_+@#/.-])(?=[^\s]*[$U])(?=[^\s]*[а-яёіўєїґ])[А-Яа-яЁё](?:[А-Яа-яЁё+\u0301]|-(?=[А-Яа-яЁё]))*(?![\p{L}\d_@/-]|\.[\p{L}\d])""")
    private val upperRe = Regex("[$U]+")
    private const val VOWELS = "АЕЁИОУЫЭЮЯ"
    private val ENDINGS = "а у е ы и я ю о ом ем ой ою ей ах ам ами ов ев ям ях ями".split(' ').toSet()
    /** «ЖЭКов», «МИДе»: сокращение на согласную с падежным окончанием. */
    private val acronymRe = Regex("[$U]+(?<![$VOWELS])(?:${ENDINGS.joinToString("|")})")
    private val particleRe = Regex("^(?:кое|кой)-|-(?:то|либо|нибудь|ка|таки)$")

    /** «Глава седьмая. ПЕВЦЫ», «Майкл КРАЙТОН»: заглавными набран заголовок. */
    private fun heading(t: String) = headRe.containsMatchIn(t) && t.trimEnd('.', ' ').last().isUpperCase() ||
        !lowerWordRe.containsMatchIn(t) && t.trimEnd().last() !in ".!?…:;»\"”)"

    /** Слово, а не сокращение: от семи букв - любое, короче - из словаря. */
    private fun word(raw: String, known: (String) -> Boolean): Boolean = raw.filter { it != '+' && it != '\u0301' }.split('-').any { p ->
        p.length > 1 && p !in ACRONYMS && !p.all { it in ROMAN } && Abbrev.apply(p) == p && (p.length > 6 || p.lowercase().let { it in CAPS_WORDS || known(it) })
    }
    private const val ROMAN = "ХІVМС"
}
