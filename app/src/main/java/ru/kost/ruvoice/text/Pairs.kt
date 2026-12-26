package ru.kost.ruvoice.text

/**
 * Числа через двоеточие: отношение ("масштаб 1:10" - "один к десяти"), деление ("20:5 = 4"), счет ("до 19:16 в пользу") и ряд
 * ("12:3:7"). Работает перед временем (Normalizer.times), иначе оно забирает двоеточие по предлогу. Что похоже на время и не
 * подошло ни под одно слово рядом, остается ему же: "в 10:10", "Иоанна 3:16". Правила pair_time, pair_score и pair_ratio решают за
 * слова: так читается всякая пара, о которой рядом не сказано другого. arith_always - знаки между числами всегда словами.
 */
internal object Pairs {
    private enum class Kind { RATIO, SCORE, DIVIDE, TIME, VERSE }

    // не хвост дроби и не порт ("192.168.1.10:8080"); доли секунды и "чч:мм:сс" разбирает время
    private val rowRe = Regex("""(?<![\d:])(?<!\d[.,])\d{1,9}(?:,\d+)?(?: ?: ?\d{1,9}(?:,\d+)?)+(?![\d:]|\.\d)""")
    private val colonRe = Regex(" ?: ?")
    private val clockRe = Regex("""(?:[01]?\d|2[0-3]):[0-5]\d(?::[0-5]\d(?:,\d+)?)?|24:00(?::00)?""")

    private const val RATIO = """соотношени\p{L}{1,2}\s+сторон|(?:масштаб|пропорци|соотношени|отношени|шанс|вероятност|коэффициент|концентраци)\p{L}{0,3}|из\s+расч[её]та|курс(?:а|у|ом|е)?|(?:со)?относ\p{L}+[^.!?;]{0,60}\sкак|котир\p{L}+[^.!?;]{0,40}\sкак"""
    private const val SCORE = """сч[её]т(?:а|у|ом|е)?|ничь\p{L}{1,2}|вничью|(?:про|вы|об)игр\p{L}+|сыгр\p{L}+|побе[дж]\p{L}+|разгром\p{L}*|уступ\p{L}+|(?:по|за)?в[её]л[аи]?|вед[её]т|вед[её]м|ведя|сет\p{L}{0,2}|тайм\p{L}{0,2}|матч\p{L}{0,2}"""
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
    /** Счет без предлога: время и так прочло бы два числа, а настройка "Время" или "Отношение" - нет. */
    private val scoreWordRe = Regex("""(?<!\p{L})(?:сч[её]т(?:а|у|ом|е)?|вничью|ничья)\s*[,:]?\s+(?:(?:стал|был)\s+)?["«“„]?$""", RegexOption.IGNORE_CASE)
    /** "проиграли 0: 3", "счет был 1: 0": слово счета прямо перед парой. */
    private val closeRe = Regex(scoreWordRe.pattern + "|(?<!\\p{L})(?:$SCORE)\\s+$|(?<!\\p{L})(?:матч|игра|встреча)\\s[^.!?;\\d]{0,40}(?:законч|заверш)ил\\p{L}*\\s+$|(?<!\\p{L})сыгр\\p{L}+\\s(?:дома|в гостях)\\s+$", RegexOption.IGNORE_CASE)
    /** "Матч 3: 2 гола", "Сет 2: 6 геймов": номер в начале фразы, а не счет. */
    private val labelRe = Regex("""^[^\p{L}\d]*(?:(?:в|во|на)\s+)?(?:сет|тайм|матч)\p{L}{0,2}\s+$""", RegexOption.IGNORE_CASE)
    private val nounAheadRe = Regex("""^\s+\p{L}{3}""")
    /** "Курс 2: 15 лекций". */
    private val courseRe = Regex("""(?<!\p{L})курс(?:а|у|ом|е)?\s+$""", RegexOption.IGNORE_CASE)
    private val favourRe = Regex("""^["»”]?\s+(?:не\s+)?в\s+(?:\p{L}+\s+)?пользу(?!\p{L})""", RegexOption.IGNORE_CASE)
    private val setAheadRe = Regex("""^\s+в\s+(?:\p{L}+\s+)?(?:сете|тайме|гейме|матче|тай-брейке)(?!\p{L})""", RegexOption.IGNORE_CASE)
    private val dayPartRe = Regex("""^\s*(?:утра|утром|дня|вечера|ночи|час|мин)""", RegexOption.IGNORE_CASE)
    private val linkRe = Regex("""[\s,]*(?:(?:или|и|либо|до|по|ну|на|а)[\s,]+){0,3}""", RegexOption.IGNORE_CASE)
    private val signAheadRe = Regex("""^\s?[=+*×÷]\s*[-−–(]?\s?[\d(]""")
    private val signBehindRe = Regex("""[\d\p{L})]\s?[=+*×÷]\s*[-−–(]?\s?$""")
    /** Глава и стих: книга Библии прямо перед парой ("Иоанна 3:16", "Мф. 5:3") или стихи промежутком ("3:16-18"). */
    private val verseBehindRe = Regex("""(?<!\p{L})(?:(?:Иоанн|Матфе|Марк|Лук|Быти|Исход|Левит|Числ|Второзакони|Навин|Суде[йи]|Руф|Царств|Паралипоменон|Ездр|Нееми|Есфир|Иов|Псал|Притч|Екклесиаст|Екклезиаст|""" +
        """Песн|Премудрост|Сирах|Исаи|Иереми|Иезекиил|Даниил|Оси|Иоил|Амос|Авди|Ион|Михе|Наум|Аввакум|Софони|Агге|Захари|Малахи|Деяни|Иаков|Петр|Иуд|Римлян|Коринф|Галат|Ефес|Филип|Колос|Фессал|""" +
        """Тимофе|Тит|Филимон|Евре|Откровени|Апокалипсис|[Гг]лав|[Сс]тих)\p{L}{0,5}|Мф|Мк|Лк|Ин|Быт|Исх|Лев|Чис|Втор|Нав|Суд|Цар|Пар|Пс|Притч?|Еккл?|Прем|Ис|Иер|Иез|Дан|Ос|Деян|Рим|Кор|Гал|Еф|Флп|Фил|""" +
        """Кол|Фес|Тим|Флм|Евр|Иак|Пет|Откр)[.,:]?\s*$""")
    private val verseAheadRe = Regex("""^\s?[-–—]\s?\d{1,3}(?![\d:.])""")

    fun read(text: String, rules: Rules): String {
        if (':' !in text) return text
        val times = rules.on("times"); val arith = rules.on("arith")
        val rows = rowRe.findAll(text).map { Row(text, it) }.toList()
        // выбор "10:10" старше выключенного "Времени"
        val own = when { rules.on("pair_time") -> Kind.TIME; rules.on("pair_score") -> Kind.SCORE; rules.on("pair_ratio") -> Kind.RATIO; else -> null }
        if (rows.isEmpty() || !times && !arith && own == null) return text
        kinds(text, rows)
        for (r in rows) if (r.kind == null) r.kind = if (arith && r.sum()) Kind.DIVIDE else if (own == Kind.TIME && r.minutes && r.prep == null) Kind.VERSE else if (r.day || r.loose) null
            else if (own == null) Kind.DIVIDE.takeIf { arith && rules.on("arith_always") && r.parts.size == 2 && !r.clock && r.prep == null && !r.zero && "0" !in r.parts && !r.verse() }
            else if (r.verse()) Kind.VERSE else if (r.parts.size > 2 || own == Kind.TIME && !r.clock || own == Kind.RATIO && r.zero) null else own   // "7:05" - не отношение
        val sb = StringBuilder(); var from = 0
        for (r in rows) {
            sb.append(text, from, r.from)
            sb.append(one(r, times || own != null, own != null))
            from = r.to
        }
        return sb.append(text, from, text.length).toString()
    }

    private class Row(text: String, m: MatchResult) {
        val value = m.value; val from = m.range.first; val to = m.range.last + 1
        val parts = value.split(colonRe)
        val before = text.substring(maxOf(0, from - 120), from); val after = text.substring(to)
        /** Та же фраза до пары. */
        val behind = before.substring(before.indexOfLast { it in ".!?;" } + 1)
        /** Похоже на время. */
        val clock = clockRe.matches(value)
        val prep = timePrepRe.find(before)?.groupValues?.get(1)?.lowercase()
        val day = dayPartRe.find(after) != null
        /** "Комната на 7:30 минут" - слово уже есть. */
        val minutes = minutesRe.find(after) != null
        /** "Глава 3: 10 способов" - пробел только после двоеточия: пара, лишь когда рядом слово. */
        val loose = looseRe.containsMatchIn(value)
        val zero = parts.any { it.length > 1 && it[0] == '0' && ',' !in it }
        var kind: Kind? = null
        /** Рядом знак действия. */
        fun sum() = !zero && !(clock && (parts.size > 2 || prep != null)) && (signAheadRe.find(after) != null || signBehindRe.find(before) != null)
        fun verse() = verseBehindRe.find(before) != null || verseAheadRe.find(after) != null
    }
    private val minutesRe = Regex("""^\s*(?:час|мин)""", RegexOption.IGNORE_CASE)
    private val looseRe = Regex("""\d: """)

    /** Отношение и счет - по слову во фразе; соседняя пара ("4:3 или 5:4", "с 15:15 до 21:15 в пользу") - тем же. */
    private fun kinds(text: String, rows: List<Row>) {
        for (r in rows) r.kind = kind(r)
        fun link(a: Row, b: Row, to: Row, of: Row) {   // у похожего на время с предлогом слово соседа берется, только если и тот похож
            if (to.kind == null && of.kind != null && !(to.clock && to.prep != null && (to.prep == "в" || !of.clock)) && linkRe.matches(text.substring(a.to, b.from))) to.kind = of.kind
        }
        for (i in 1 until rows.size) link(rows[i - 1], rows[i], rows[i], rows[i - 1])
        for (i in rows.size - 1 downTo 1) link(rows[i - 1], rows[i], rows[i - 1], rows[i])
        // "в масштабе 1:100, а на 1:10 не вышло": дальше во фразе один к чему-то - то же отношение
        for ((i, r) in rows.withIndex()) if (r.kind == null && !r.day && r.value.startsWith("1:") &&
            rows.take(i).any { it.kind == Kind.RATIO && text.substring(it.to, r.from).none { c -> c in ".!?;" } }) r.kind = Kind.RATIO
    }

    /** Рядом слово счёта, отношения или книга Библии: «Масштаб 1:10», «Иоанна 3:16» — не часы ([Clock]). */
    fun known(text: String, from: Int): Boolean = rowRe.find(text, from)?.takeIf { it.range.first == from }?.let { m -> Row(text, m).let { kind(it) != null || it.verse() } } == true

    private fun kind(r: Row): Kind? {
        if (r.day) return null
        if (favourRe.find(r.after) != null && !(r.clock && r.prep == "в")) return Kind.SCORE
        if (r.clock) {
            ratioNearRe.find(r.behind)?.let { if (it.groupValues[2].isEmpty() || r.value.startsWith("1:")) return Kind.RATIO }
            return Kind.SCORE.takeIf { if (r.prep == null) scoreWordRe.find(r.behind) != null else r.prep != "в" && (scoreNearRe.find(r.behind) != null || setAheadRe.find(r.after) != null) }
        }
        // "Победили в 2018: 3 золота": с пробелом это пара, только когда слово стоит вплотную, иначе двоеточие
        if (r.loose) return ratioNearRe.find(r.behind)?.let { Kind.RATIO.takeIf { _ -> !courseRe.containsMatchIn(r.behind) || r.value.startsWith("1:") } } ?: Kind.SCORE.takeIf {
            closeRe.containsMatchIn(r.behind) && r.parts.none { it.length > 3 } && !(labelRe.containsMatchIn(r.behind) && nounAheadRe.containsMatchIn(r.after)) }
        // не время: ближнее слово решает, счет или отношение
        val near = r.behind.takeLast(70)
        val ratio = ratioBehindRe.findAll(near).lastOrNull()?.range?.last ?: -1
        val score = scoreBehindRe.findAll(near).lastOrNull()?.range?.last ?: -1
        return when {
            ratio > score -> Kind.RATIO
            score >= 0 -> Kind.SCORE
            hugeRe.matches(r.value) -> Kind.RATIO
            else -> null
        }
    }
    /** "1:128", "1:50000" - и без слова отношение. */
    private val hugeRe = Regex("""1:\d{3,}""")

    /** [own] - выбрано, как читать "10:10": тогда время читает и пару без предлога, и свои два числа ему не оставить. */
    private fun one(r: Row, times: Boolean, own: Boolean): String = when {
        r.kind == Kind.DIVIDE -> r.parts.joinToString(" ÷ ")
        r.kind == Kind.RATIO && r.parts.size == 2 -> ratio(r.parts[0], r.parts[1])
        !times || r.kind == Kind.TIME || r.kind == null && (r.clock || r.loose) -> r.value
        // счет без предлога время и так читает двумя числами
        r.clock && !own && (r.kind != Kind.SCORE || r.prep == null) -> r.value
        else -> row(if (r.clock) listOf(r.parts[0].toInt().toString()) + r.parts.drop(1) else r.parts, r.after)   // "09:31" - "девять", как у времени
    }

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

    // --- правило arith_always ---
    /** "7-5", "7 - 5" - минус, если это не годы и за числом нет слова ("10-15 минут"), номера и страницы перед ним тоже нет. */
    private val minusRe = Regex("""(?<![\d.,:/\p{L}-])(?<!\d: )(\d+(?:,\d+)?)\s?[-–—]\s?(?=(\d+(?:,\d+)?)(?![\d:/]|[.,]\d|-|\s?[%\p{L}]))""")
    private val pagesRe = Regex("""(?:№|§|(?<!\p{L})(?:с|стр|гл|рис|табл|п|пп|тт?|главы|страницы|пункты|задачи|упражнения))\.?\s*$""", RegexOption.IGNORE_CASE)
    /** Знаки у латинских букв: "x + y = z", "a - 5". С цифрами с обеих сторон их читает arithmetic(). */
    private val letterRe = Regex("""(?<=(?<![\p{L}\d])[A-Za-z]|[\d)]) ?([+×*÷=]|(?<= )[-–—](?= )) ?(?=\(?(?:[A-Za-z](?!\p{L})|\d))""")
    /** Буква рядом со знаком: "икс", "игрек", а не "кс" и "й", как у буквы в обычном тексте. */
    private val nameRe = Regex("""(?<![\p{L}'])[A-Za-z](?=\)? (?:плюс|минус|равно|умножить на|разделить на) )|(?<= (?:плюс|минус|равно|умножить на|разделить на) \(?\d{0,9})[A-Za-z](?![\p{L}'])""")
    private val names = "а бэ цэ дэ е эф же аш и йот ка эль эм эн о пэ ку эр эс тэ у вэ дубль-вэ икс игрек зет".split(' ')
    /** Имя латинской буквы в формуле. */
    fun letter(c: Char) = names[c.lowercaseChar() - 'a']
    /** До [read]: потом "3:16-18" не узнать. */
    fun minus(text: String): String = minusRe.replace(text) { m ->
        val a = m.groupValues[1]; val b = m.groupValues[2]
        if (a.length == 4 && b.length == 4 || pagesRe.containsMatchIn(text.substring(0, m.range.first))) m.value else "$a минус "
    }
    fun letters(text: String): String {
        val signed = letterRe.replace(text) { m -> when (m.groupValues[1]) { "+" -> " плюс "; "×", "*" -> " умножить на "; "÷" -> " разделить на "; "=" -> " равно "; else -> " минус " } }
        return nameRe.replace(signed) { m -> (if (signed.getOrNull(m.range.first - 1)?.isDigit() == true) " " else "") + letter(m.value[0]) }
    }
}
