package ru.kost.ruvoice.text

/** Часы на экране для экранного чтеца (правило sr_time): "20:15", "20 : 15" и "20∶15" - "двадцать часов пятнадцать минут". В книге без слова рядом
 * это может быть и счет, и стих, и отношение, а на экране почти всегда время. */
object Clock {
    private val re = Regex("""(?<![\p{L}\d:∶.,/+-])([01]?\d|2[0-3])(?: ?[:∶] ?)([0-5]\d)(?![\d:∶]|[.,]\d| \d{3}(?!\d))""")
    /** После предлога падеж выберет обычное правило времени. */
    private val prep = Regex("""(?<!\p{L})(?:в|к|до|с|около|после|на|от|раньше|ранее|позже|позднее)\s$""", RegexOption.IGNORE_CASE)

    fun apply(text: String): String = if (':' !in text && '∶' !in text) text else re.replace(text) { m ->
        val (h, min) = m.destructured
        val before = text.substring(0, m.range.first).trimEnd().lastOrNull(); val after = text.substring(m.range.last + 1).trimStart()
        // "0:42 / 3:15" - сколько играет ролик, "20:15-21:00" читают правила книг
        if (h == "0" || Pairs.known(text, m.range.first) || before != null && before in RANGE || after.firstOrNull()?.let { it in RANGE } == true && after.drop(1).trimStart().firstOrNull()?.isDigit() == true) m.value
        else if (prep.containsMatchIn(text.substring(0, m.range.first))) "$h:$min"
        else SpanSay.time(h.toInt(), min.toInt())
    }
    private const val RANGE = "/-–—"
}
