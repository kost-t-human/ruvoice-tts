package ru.kost.ruvoice.text

/**
 * Числа через двоеточие: отношение ("масштаб 1:10" - "один к десяти"), деление ("20:5 = 4"), счет ("до 19:16 в пользу") и ряд
 * ("12:3:7"). Работает перед временем (Normalizer.times), иначе оно забирает двоеточие по предлогу. Что похоже на время и не
 * подошло ни под одно слово рядом, остается ему же: "в 10:10", "Иоанна 3:16".
 */
internal object Pairs {
    private enum class Kind { RATIO, SCORE }

    // не хвост дроби и не порт ("192.168.1.10:8080"); доли секунды и "чч:мм:сс" разбирает время
    private val rowRe = Regex("""(?<![\d:])(?<!\d[.,])\d{1,9}(?:,\d+)?(?: ?: ?\d{1,9}(?:,\d+)?)+(?![\d:])""")
    private val colonRe = Regex(" ?: ?")
    private val clockRe = Regex("""(?:[01]?\d|2[0-3]):[0-5]\d(?::[0-5]\d(?:,\d+)?)?|24:00(?::00)?""")

    private const val RATIO = """(?:масштаб|пропорци|соотношени|отношени|шанс|вероятност|коэффициент|концентраци)\p{L}{0,3}|из\s+расч[её]та|курс(?:а|у|ом|е)?|(?:со)?относ\p{L}+[^.!?;]{0,60}\sкак|котир\p{L}+[^.!?;]{0,40}\sкак"""
    private const val SCORE = """сч[её]т(?:а|у|ом|е)?|ничь\p{L}{1,2}|вничью|(?:про|вы|об|сы)игр\p{L}+|побе[дж]\p{L}+|разгром\p{L}*|уступ\p{L}+|(?:по|за)?в[её]л[аи]?|вед[её]т|вед[её]м|ведя|сет\p{L}{0,2}|тайм\p{L}{0,2}|матч\p{L}{0,2}"""
    private val ratioBehindRe = Regex("""(?<!\p{L})(?:$RATIO)(?!\p{L})""", RegexOption.IGNORE_CASE)
    private val scoreBehindRe = Regex("""(?<!\p{L})(?:$SCORE)(?!\p{L})""", RegexOption.IGNORE_CASE)
    /** Слово отношения вплотную к паре: "в масштабе 1:10", "соотношение примерно 10:15", "масштаб: 1:20". */
    private val ratioNearRe = Regex(
        """(?<!\p{L})(?:$RATIO):?\s+((?:(?:примерно|приблизительно|как|был[аои]?|равн\p{L}{1,2}|составля\p{L}+|составил[аои]?|более|менее)\s+)?)((?:(?:до|от|с|в|к|на|около)\s+)?)$""",
        RegexOption.IGNORE_CASE)
    /** Предлог времени прямо перед парой: без слова рядом сильнее его ничего нет. */
    private val timePrepRe = Regex("""(?<!\p{L})(в|к|до|с|около|после|на)\s+$""", RegexOption.IGNORE_CASE)
    private val scoreNearRe = Regex(
        """(?<!\p{L})(?<!(?<!\p{L})(?:за|на|в)\s)сч[её]т(?:а|у|ом)?\s+(?:(?:стал|был|вырос|дош[её]л|дов[её]л[аи]?|изменил\p{L}{1,3}|увеличил\p{L}{0,3}|сравнял\p{L}{0,3})\s+)?(?:до|с|к|на|после|около)\s+$|""" +
            """(?<!\p{L})(?:сете|тайме|гейме|матче)\s[^.!?;\d]{0,30}(?:дов[её]л|дош[её]?л|сравня|увелич)\p{L}*\s[^.!?;\d]{0,15}до\s+$""", RegexOption.IGNORE_CASE)
    private val favourRe = Regex("""^["»”]?\s+(?:не\s+)?в\s+(?:\p{L}+\s+)?пользу(?!\p{L})""", RegexOption.IGNORE_CASE)
    private val setAheadRe = Regex("""^\s+в\s+(?:\p{L}+\s+)?(?:сете|тайме|гейме|матче|тай-брейке)(?!\p{L})""", RegexOption.IGNORE_CASE)
    private val dayPartRe = Regex("""^\s*(?:утра|утром|дня|вечера|ночи|час|мин)""", RegexOption.IGNORE_CASE)
    private val linkRe = Regex("""[\s,]*(?:(?:или|и|либо|до|по|ну|на|а)[\s,]+){0,3}""", RegexOption.IGNORE_CASE)
    private val signAheadRe = Regex("""^\s?[=+*×÷]\s*[-−–(]?\s?[\d(]""")
    private val signBehindRe = Regex("""[\d\p{L})]\s?[=+*×÷]\s*[-−–(]?\s?$""")

    fun read(text: String, rules: Rules): String {
        if (':' !in text) return text
        val times = rules.on("times"); val arith = rules.on("arith")
        val rows = rowRe.findAll(text).toList()
        if (rows.isEmpty() || !times && !arith) return text
        val kinds = kinds(text, rows)
        val sb = StringBuilder(); var from = 0
        rows.forEachIndexed { i, m ->
            sb.append(text, from, m.range.first)
            sb.append(one(text, m, kinds[i], times, arith))
            from = m.range.last + 1
        }
        return sb.append(text, from, text.length).toString()
    }

    /** Отношение и счет - по слову во фразе; соседняя пара ("4:3 или 5:4", "с 15:15 до 21:15 в пользу") - тем же. */
    private fun kinds(text: String, rows: List<MatchResult>): Array<Kind?> {
        val kinds = Array(rows.size) { kind(text, rows[it]) }
        fun linked(i: Int) = linkRe.matches(text.substring(rows[i].range.last + 1, rows[i + 1].range.first))
        for (i in 1 until rows.size) if (kinds[i] == null && kinds[i - 1] != null && linked(i - 1)) kinds[i] = kinds[i - 1]
        for (i in rows.size - 2 downTo 0) if (kinds[i] == null && kinds[i + 1] != null && linked(i)) kinds[i] = kinds[i + 1]
        // "в масштабе 1:100, а на 1:10 не вышло": дальше во фразе один к чему-то - то же отношение
        for (i in 1 until rows.size) if (kinds[i] == null && rows[i].value.startsWith("1:") && dayPartRe.find(text.substring(rows[i].range.last + 1)) == null &&
            (0 until i).any { kinds[it] == Kind.RATIO && text.substring(rows[it].range.last, rows[i].range.first).none { c -> c in ".!?;" } }) kinds[i] = Kind.RATIO
        return kinds
    }

    private fun kind(text: String, m: MatchResult): Kind? {
        val behind = text.substring(maxOf(0, m.range.first - 120), m.range.first).let { it.substring(it.indexOfLast { c -> c in ".!?;" } + 1) }
        val ahead = text.substring(m.range.last + 1)
        if (dayPartRe.find(ahead) != null) return null
        val clock = clockRe.matches(m.value)
        val prep = timePrepRe.find(behind)?.groupValues?.get(1)?.lowercase()
        if (favourRe.find(ahead) != null && !(clock && prep == "в")) return Kind.SCORE
        if (clock) {
            ratioNearRe.find(behind)?.let { if (it.groupValues[2].isEmpty() || m.value.startsWith("1:")) return Kind.RATIO }
            return Kind.SCORE.takeIf { prep != null && prep != "в" && (scoreNearRe.find(behind) != null || setAheadRe.find(ahead) != null) }
        }
        // не время: ближнее слово решает, счет или отношение
        val near = behind.takeLast(70)
        val ratio = ratioBehindRe.findAll(near).lastOrNull()?.range?.last ?: -1
        val score = scoreBehindRe.findAll(near).lastOrNull()?.range?.last ?: -1
        return when {
            ratio > score -> Kind.RATIO
            score >= 0 -> Kind.SCORE
            hugeRe.matches(m.value) -> Kind.RATIO
            else -> null
        }
    }
    /** "1:128", "1:50000" - и без слова отношение. */
    private val hugeRe = Regex("""1:\d{3,}""")

    private fun one(text: String, m: MatchResult, kind: Kind?, times: Boolean, arith: Boolean): String {
        val parts = m.value.split(colonRe)
        val clock = clockRe.matches(m.value)
        val before = text.substring(0, m.range.first); val after = text.substring(m.range.last + 1)
        if (kind == Kind.RATIO && parts.size == 2 && arith) return ratio(parts[0], parts[1])
        if (kind == null && arith && parts.none { it.length > 1 && it.startsWith("0") && ',' !in it } && !(clock && (parts.size > 2 || timePrepRe.find(before) != null)) &&
            (signAheadRe.find(after) != null || signBehindRe.find(before) != null)) return parts.joinToString(" ÷ ")
        if (!times) return m.value
        // счет без предлога время и так читает двумя числами
        if (clock && (kind != Kind.SCORE || timePrepRe.find(before) == null)) return m.value
        // "Глава 3: 10 способов" - пробел только после двоеточия: пара, лишь когда рядом слово
        if (kind == null && m.value.contains(looseRe)) return m.value
        return row(parts, after)
    }
    private val looseRe = Regex("""\d: """)

    private fun ratio(a: String, b: String): String {
        val x = a.toLongOrNull(); val y = b.toLongOrNull()
        return if (x == null || y == null) "$a к $b" else Normalizer.cardinal(x) + " к " + Declension.cardinal(y, Case.DAT)
    }

    /** Числа подряд словами: цифры следующие правила просклоняли бы по предлогу. Последнее - цифрами, если за ним его слово. */
    private fun row(parts: List<String>, after: String): String = parts.mapIndexed { i, p ->
        val n = p.toLongOrNull()
        when {
            n == null || i == parts.size - 1 && tailRe.find(after) != null -> p
            p.length > 1 && p[0] == '0' -> if (n == 0L) "ноль ноль" else "ноль " + Normalizer.cardinal(n)
            else -> Normalizer.cardinal(n)
        }
    }.joinToString(" ")
    private val tailRe = Regex("""^(?:[-–—\p{L}%]|\s?(?:%|кг|г|км|м|см|мм|л|руб|тыс|млн)(?!\p{L}))""")
}
