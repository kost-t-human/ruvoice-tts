package ru.kost.ruvoice.text

object Splitter {
    // Не разбивать после одной буквы с точкой — инициалы («Л. Н. Толстой»), сокращения («т. е.», «г.»).
    // «і», «ў» — белорусские инициалы («Акадэмік І. Шамякін»), «є», «ї», «ґ» — украинские («Є. Ґудзь»); в русском тексте их нет.
    private val sentenceEnd = Regex("(?<=[.!?…])(?<!\\s[а-яёіўєїґa-z]\\.)(?<!^[а-яёіўєїґa-z]\\.)\\s+(?![=×/+÷]\\s)", RegexOption.IGNORE_CASE)   // "5! / (2! × 3!)" - факториал

    // Многобуквенные сокращения, после которых тоже не разрываем предложение (13).
    // «ок» намеренно не в списке — совпадает с разговорным «Ок.» в диалогах (review t17 п.6).
    private val abbrevStopWords = setOf("оз", "гр", "гг", "вв", "стр", "св", "см", "др", "пр", "рис", "табл", "ср",
        "им", "ул", "корп", "кв", "проф", "акад", "чл", "мл", "ст", "изд", "тыс", "руб", "коп", "напр", "англ",
        "нем", "фр", "лат", "греч", "букв", "прим", "примеч", "перев", "мин", "макс", "обл", "дж", "mr", "mrs",
        // белорусское «на вул. Леніна»: русского слова «вул» нет; «гл. 3», «Гл. рыс. 4»
        "вул", "гл", "рыс")
    // белорусские «г. зн. у панядзелак», «і інш. выданні», «т. зв. рэжым» — только строчными: русские «0,25 Зв.» (зиверт),
    // «вселенной ЗВ.» — конец предложения
    // и сокращения перед номером или назвай ([BelNormalizer]: «п. 2 арт. 15», «на воз. Нарач», «кн. II», «мм рт. ст.»):
    // кусок, разрезанный после них, нормализатор уже не разворачивал — «воз» читалось словом, «ст.» станцыей
    private val abbrevStopWordsLower = setOf("зн", "інш", "зв", "пп", "подп", "лит", "арт", "мал", "дад", "заўв", "кн", "разд", "пав", "пад",
        "тэл", "гв", "пл", "пас", "доб", "воз", "мкр", "зав", "бул", "праф", "дац", "вобл", "рт", "хв", "гадз", "шт", "кап", "чал", "экз")
    // Перед сокращением может стоять скобка или кавычка («[прим. ред.]», «(см. ниже)»). «і», «ў» — белорусские («інш»),
    // «є», «ї», «ґ» — украинские.
    private val abbrevWordAtEndRe = Regex("""(?:^|[\s(\[«"])([а-яёіўєїґa-z]+)\.$""", RegexOption.IGNORE_CASE)

    /** Свои сокращения языка — [TextLayer.keepsSentence]: украинские «ім.», «тел.» не трогают русский и белорусский текст. */
    // Поиск только в хвосте куска: сокращение у конца короче ABBR_TAIL, а `^` при startIndex всё равно значит начало всего
    // куска. Иначе на длинной цепочке «род. род. …» без конца фразы каждый find шёл с начала — квадрат (повторное ревью M-c)
    private const val ABBR_TAIL = 64
    private fun endsWithAbbrev(piece: String, next: String, layer: TextLayer, noCaps: Boolean): Boolean {
        if (goesOn(piece, next, noCaps) || partOfTime.containsMatchIn(piece.takeLast(20)) && Normalizer.partOfTimeAhead.containsMatchIn(next)) return true
        val from = maxOf(0, piece.length - ABBR_TAIL)
        return abbrevWordAtEndRe.find(piece, from)?.groups?.get(1)
        ?.let { g -> val w = g.value
            w.lowercase() in abbrevStopWords && wordIsAbbrev(w, piece.substring(maxOf(0, g.range.first - HOST_TAIL), g.range.first), next) || w in abbrevStopWordsLower || layer.keepsSentence(w, next, piece.substring(0, g.range.first)) } == true ||
        numberAbbrevAtEndRe.find(piece, from)?.groups?.get(1)?.let { g -> layer.keepsSentence(g.value, next, piece.substring(0, g.range.first)) } == true
    }
    // «в кон. XIX в.», «во 2-й пол. XVII в.», «в нач. 1990-х» — см. Normalizer.partsOfTime
    private val partOfTime = Regex("(?<!\\p{L})(?:кон|нач|сер|(?:[1-4]-?(?:я|й|ю|ая|ую|ой)|(?:перв|втор)\\.)\\s+(?:пол|четв))\\.$", RegexOption.IGNORE_CASE)
    /** Хозяин перед «им.» («завод», «парк культуры и отдыха», «МГУ», «школа № 5») — общий с [Normalizer], там он в lookbehind:
     * длина ограничена; обоим нужен IGNORE_CASE. Короткие основы — только с начала слова: «ведомое», «залюбовалась». */
    internal const val NAME_HOST = """(?:(?<!\p{L})(?:роддом|дом|сквер|парк|центр|фонд|клуб|зал|порт|цирк|канал|полк|лице)\p{L}{0,3}|""" +
        """(?:школ|завод|институт|ин-т|университет|ун-т|театр|библиотек|музе|улиц|площад|фабрик|академи|больниц|клиник|стадион|преми(?!н)|""" +
        """училищ|гимнази|бригад|госпитал|студи|колледж|дворц|дворец|проспект|станци|общеж|аэропорт|бульвар|набережн|колхоз|совхоз|орден|медал|галере|""" +
        """консерватори|обсерватори|комбинат|шахт|депо|стипенди|санатори|типографи|издательств|изд-во|дивизи|""" +
        """культуры|отдыха|этнографии|балета|хозяйства|художеств|музыки|драмы|войск)\p{L}{0,12}|(?<!\p{L})(?:ул|пл|пер|просп|наб)\.|(?-i:[А-ЯЁ]{2,8}[а-яё]?))(?:\s?№\s?\d{1,5})?"""
    private val nameHostAtEnd = Regex("$NAME_HOST\\s*$", RegexOption.IGNORE_CASE)
    // Хозяин не вплотную: «институт физики», «завод «Динамо»» — без знаков между ними, и слово перед «им.» — в родительном
    // (или кавычка), а не глагол и не краткое причастие: «дом понравился», «жильцы дома довольны». По окончаниям, без Morph:
    // таблица грузится позже плеера, и границы предложений у него и у сервиса разошлись бы.
    private const val HOST_TAIL = 80
    private val nameHostFar = Regex("""$NAME_HOST(?!\p{L})[^,.;:!?…—–()\[\]]*?(?:[»"“”]|\s(\p{L}{3,}))\s*$""", RegexOption.IGNORE_CASE)
    private val genitiveRe = Regex("""\p{L}+(?:[аыи]|[^аоуеяюс]я|[оеё]в|[оеи]й|[ыи]х|[ое]го|ств|наук|машин)""", RegexOption.IGNORE_CASE)
    private val verbLike = Regex("""\p{L}*(?:[аеёиоыуюягсзбрх]л[аи]|[аеё]н[аы]|(?:ль|[жвдрт])н[аы]|гда|йти)""", RegexOption.IGNORE_CASE)
    private val verbLikeNouns = setOf("стали", "страны", "охраны", "сцены", "смены", "школы", "силы")
    // «Лебедева», «Склифосовского», «Бурденко»; не «Когда», «Такая»
    private val surnameAhead = Regex("""^[«"]?[А-ЯЁ]\p{L}*(?:а|(?<![аоя])я|[ое]го|[ое]й|[ыи]х|нко)(?!\p{L})""")
    internal val notSurnames = setOf("Когда", "Тогда", "Иногда", "Никогда", "Всегда", "Хотя", "Сначала", "Сегодня", "Меня", "Тебя", "Наша",
        "Ваша", "Эта", "Для", "Вся", "Спустя", "Какой", "Такой", "Другой", "Никого", "Кого", "Чего", "Каждой", "Их", "Всего", "Правда")
    private fun hostFar(before: String, next: String, first: String): Boolean {
        if (first in notSurnames || !surnameAhead.containsMatchIn(next)) return false
        val word = (nameHostFar.find(before) ?: return false).groupValues[1].lowercase()
        return word.isEmpty() || genitiveRe.matches(word) && (word in verbLikeNouns || !verbLike.matches(word))
    }
    private val initialsAhead = Regex("""^[А-ЯЁ]\.\s*[А-ЯЁ]""")
    private val latinAhead = Regex("""^[«"„“]?[A-Za-z]""")
    private val fromLang = setOf("от", "с", "від", "з")   // «від лат.», «з лат.» — украинские
    private val aboutHim = setOf("о", "об", "обо", "в", "во", "на", "при", "по")

    /** «им.», «нем.», «лат.» — сокращения, а не слова в конце фразы («овладело им. Потом», «о нем. Какое», «без лат. Он»).
     * «им.» — перед инициалами или за хозяином [NAME_HOST], вплотную или через слова ([hostFar]), «нем.» и «лат.» — после «от», «с», другого сокращения и перед
     * латиницей; за скобкой — все («(нем. Haus)»). */
    private fun wordIsAbbrev(w: String, before: String, next: String): Boolean {
        val lw = w.lowercase()
        // «сказал Дж. — И», «поединок с Дж. В те времена»: персонаж, а не инициал; «Дж. Смит», «Дж. Р. Р.» идут дальше
        if (lw == "дж") return next.first() !in "—–-" && !startsPhrase(next)
        if (lw != "им" && lw != "нем" && lw != "лат" || before.endsWith('(') || before.endsWith('[')) return true
        if (lw == "им" && initialsAhead.containsMatchIn(next)) return true
        val first = next.takeWhile(Char::isLetter)
        // «передаче войск им. К вечеру», «подарил дом им. Они»: предлогом и местоимением начинают фразу
        if (first in RuLayer.sentenceStarts || first.length == 1 && next.getOrNull(1) != '.') return false
        if (lw == "им") return nameHostAtEnd.containsMatchIn(before) || hostFar(before, next, first)
        val b = before.trimEnd()
        // «указ. лат. слово», «fert — лат. «поднимается»»
        if (b.endsWith('.') || next.take(1) in "«\"„“" && b.isNotEmpty() && b.last() in "—–,;:") return true
        val prev = b.takeLastWhile(Char::isLetter).lowercase()
        return prev in fromLang || latinAhead.containsMatchIn(next) && prev !in aboutHim
    }

    /** Точка не кончает фразу, и список сокращений для этого не нужен: дальше строчная («указ. соч.», «21 млн. человек»; «д'Артаньян» - имя) или перед
     * точкой одна буква, пусть и слитно с прошлой или за скобкой: «т.е. 360», «И.И. Иванов», «Ж.-Ж. Руссо», «(т. е.». «До н.э. Потом», «P.S. Привет»,
     * «в Л.-А. Однако» и «кабина 5-Б. Если» - конец. [noCaps]: заглавных в абзаце нет («привет. как дела. я дома»), строчная ни о чем не говорит. */
    private fun goesOn(piece: String, next: String, noCaps: Boolean): Boolean {
        val n = piece.length
        if (n < 2 || piece[n - 1] != '.' || !piece[n - 2].isLetter()) return false
        val c = next.firstOrNull() ?: return false
        val b = piece.getOrNull(n - 3)
        if (c.isLowerCase() && next.getOrNull(1).let { it == null || it !in "'’ʼ`" }) return !noCaps || b?.isLetter() != true
        if (c in "$€£₽" && next.getOrNull(1)?.isDigit() != true) return true   // «5 млн. $»: знак при числе, фразу с него не начинают
        if (b == null || phraseEnd.containsMatchIn(piece.takeLast(9))) return false
        if (alwaysOn.containsMatchIn(piece.takeLast(5)) || b == '.' && c.isDigit()) return true
        val initial = b in "([«„“\"" || (b == '.' || b == '-' && piece.getOrNull(n - 4) == '.') && piece[n - 2].isUpperCase() && c.isUpperCase()
        return initial && !startsPhrase(next)
    }
    // S в «Р.S.» и K в «О.K.» - латинские, «Р» и «О» бывают русскими: «Р.С. Иванов», «О.К. Петров» - инициалы
    private val phraseEnd = Regex("(?<!\\p{L})(?:(?:[PР]\\.)+S|O\\.[KК]|О\\.K|N\\.B|Q\\.E\\.D|S\\.W\\.A\\.T)\\.$")
    // Слова, с которых фраза начинается, а фамилия нет; по books/lib после «Дж.» и инициалов
    private val phraseStarts = RuLayer.sentenceStarts + notSurnames + ("В Во К Ко С Со У О Об На По За Из Изо От До Для Под При Про Над Без Через После Перед Не Ни Как Так Что Чтобы Чем Кто Где " +
        "Куда Почему Зачем Если Когда Пока Хоть Только Лишь Еще Ещё Уже Все Всё Весь Сам Сама Сами Его Ее Её Ему Ей Им Мне Нам Вам Нас Вас Мой Моя Мое Моё Мои Твой Твоя Ваш Ваше Ваши Наш Наше Наши " +
        "Этот Эти Этого Этому Этой Тот Та То Те Того Тому Такая Такое Такого Такие Один Одна Однако Впрочем Итак Или Либо Был Была Было Были Будет Есть Может Можно Можешь Нужно Надо Разве Неужели " +
        "Несомненно Вероятно Возможно Видимо Конечно Поэтому Очень Слишком Скорее Почти Затем Наконец Вдруг Сейчас Вскоре Тоже Также Поскольку Кроме Вместо Среди Между Спасибо").split(' ')
    /** Фраза началась со слова из [phraseStarts]; одна буква - предлог или местоимение, а не инициал («А. Крылов», «О'Нил»). */
    private fun startsPhrase(next: String): Boolean {
        val w = next.takeWhile(Char::isLetter)
        return w in phraseStarts && (w.length > 1 || next.getOrNull(1) == ' ')
    }
    private val alwaysOn = Regex("(?<!\\p{L})[Тт]\\.[екн]\\.$")   // «т.е. Иван»: эти фразу не кончают и перед заглавной
    /** Сокращение за числом через дефис («в 16-пов. будинку») — только сокращения слоя. */
    private val numberAbbrevAtEndRe = Regex("""\d-([а-яёіўєїґ]+)\.$""", RegexOption.IGNORE_CASE)

    // Де-гифенация переносов (task 18 п.1): строчная буква после переноса — слово разбито
    // переносом, дефис и \n убираем («со-\nбака» → «собака»). Заглавная — вероятно составное
    // слово («Санкт-\nПетербург»), убираем только перенос, дефис оставляем.
    // Дефис также оставляем (review round 1 п.3), если это на самом деле не разрыв слова
    // переносом, а обычное дефисное написание, случайно совпавшее со строкой: списки у языка
    // ([TextLayer.keepHyphen]). «і», «ў» — белорусские буквы («Ві-\nцебск»), «є», «ї», «ґ» — украинские («Ґа-\nнок»); в русском
    // тексте их нет. Апостроф внутри слова — только после переноса («по-\nп'яте»): до переноса он менял бы русский путь
    // («Д’О-\nрси» — «о» русский keepHyphen держит приставкой).
    private val hyphenBreakRe = Regex("""([а-яёіўєїґА-ЯЁІЎЄЇҐ]+)-\n[ \t]*([а-яёіўєїґА-ЯЁІЎЄЇҐ]+(?:[’'`´ʼ‘][а-яёіўєїґА-ЯЁІЎЄЇҐ]+)*)""")
    private fun dehyphenate(text: String, layer: TextLayer) = hyphenBreakRe.replace(text) { m ->
        val (before, after) = m.destructured
        val keepHyphen = after[0].isUpperCase() || layer.keepHyphen(before.lowercase(), after.lowercase())
        if (keepHyphen) "$before-$after" else before + after
    }

    // Одиночный \n перед строчной буквой (task 18 п.2) — мягкий перенос строки внутри
    // предложения (частый случай в PDF/книгах), не новый абзац — меняем на пробел.
    // Два и более \n подряд, а также \n перед заглавной — настоящий абзац, не трогаем.
    // «і», «ў» — белорусские строчные («…\nі пайшоў»), «є», «ї», «ґ» — украинские («…\nїжак»); в русском тексте их нет.
    internal val softLineBreakRe = Regex("""(?<!\n)\n(?=[ \t]*[а-яёіўєїґ])""")

    /** [layer] — язык текста: его дефисные написания правило dehyphen не склеивает. */
    fun paragraphs(text: String, rules: Rules = Rules(), layer: TextLayer = Layers.RU): List<String> {
        // CRLF → LF первым делом (review final-fix п.9): иначе hyphenBreakRe требует «-\n» вплотную
        // и не видит перенос через «-\r\n» — дефис после разрыва строки не убирается.
        var s = text.replace("\r\n", "\n")
        if (rules.on("dehyphen")) s = dehyphenate(s, layer)
        if (rules.on("soft_break")) s = softLineBreakRe.replace(s, " ")
        return s.split(Regex("\\n+")).map { it.trim() }.filter { it.isNotEmpty() }
    }

    /** [measure] — длина текста для модели (после нормализации); задан — предел куска меряется ею, а не исходником
     * (у экранного чтеца: ссылка, эмодзи, число раздуваются в 2–3 раза, а длинный кусок держит перебившую фразу).
     * [layer] — язык голоса, который прочтёт текст: его сокращения ([TextLayer.keepsSentence]) не конец предложения. */
    fun sentences(text: String, rules: Rules = Rules(), measure: ((String) -> Int)? = null, layer: TextLayer = Layers.RU): List<String> {
        // Реальный пайплайн режет на предложения ДО Normalizer.prepare() (review round 1 п.1):
        // без этого «Всё. . . Дальше.» резалось бы по каждой точке многоточия. punctuation()
        // идемпотентна, повторный вызов внутри prepare() ничего не портит.
        // шахматные ходы - до знаков: "!!" слилось бы в "!", а точка номера рвала бы ход
        val cleaned = Normalizer.punctuation(if (rules.on("chess") && "chess" !in layer.unsupported) Chess.shield(text) else text, rules, layer.mathMinus)
        val maxLen = rules.maxLen
        val pieces = sentenceEnd.split(cleaned.trim())
        fun merge(noCaps: Boolean) = mutableListOf<String>().also { out ->
            for (p in pieces) if (out.isNotEmpty() && endsWithAbbrev(out.last(), p, layer, noCaps)) out[out.size - 1] += " $p" else out += p
        }
        // Сообщение без заглавных («привет. как дела. я дома»): фразы кончает точка. В книге одно такое место - опечатка или сокращение
        var merged = merge(false)
        if (text.none(Char::isUpperCase)) merge(true).let { if (it.size > merged.size + (if (rules.on(Rules.SCREEN_READER)) 0 else 1)) merged = it }
        return merged.filter { it.isNotBlank() }.flatMap { limit(it.trim(), maxLen, measure) }
    }

    private const val inflating = "@#%&/_=+~$€₽"
    /** Может ли [t] стать при нормализации длиннее [maxLen]. Мерить — готовить весь кусок, а длинный запрос чтеца делится до первого
     * звука. Оценка с запасом: цифра — слово, число — еще и единица («5 км²»), латинская буква — ее имя; значок, эмодзи — всегда мерить,
     * знак вплотную к букве получит пробел. */
    fun mayInflate(t: String, maxLen: Int): Boolean {
        var n = t.length; var digit = false
        for ((i, c) in t.withIndex()) {
            val d = c.isDigit()
            if (d) n += if (digit) 12 else 36
            else if (c in 'a'..'z' || c in 'A'..'Z') n += 10
            else if (c in inflating || c.code >= 0x2000 && c !in "–—…‘’“”„\u202f\u2009") return true
            else if (c in ",.!?…" && i + 1 < t.length && t[i + 1].isLetter()) n++
            if (n > maxLen) return true
            digit = d
        }
        return false
    }

    /** Разрез как [cut], но голова не длиннее [maxLen] по [measure]: раздулась — режем раньше, пропорционально
     * раздуванию, пока левее есть запятая или пробел. Без раздувания разрез тот же, что у [cut]. */
    fun cutMeasured(t: String, maxLen: Int, measure: (String) -> Int): Int {
        var c = cut(t, maxLen)
        while (c + 1 < t.length) {
            val len = measure(head(t, c))
            if (len <= maxLen) break
            val limit = minOf(c - 1, c * maxLen / len)
            val next = cut(t, limit)
            // разрез по пределу (cut не нашёл запятой и пробела) мог встать между разрядами числа — тогда не сужаем
            if (limit <= 0 || next >= c || (t[next] != ',' && t[next] != ' ') || inNumber(t, next)) break
            c = next
        }
        return c
    }
    fun head(t: String, c: Int) = t.substring(0, c + 1).trim().trimEnd(',')

    /** Индекс разреза строки длиннее maxLen: последняя запятая, иначе пробел, иначе ровно maxLen. Внутри адреса
     * ([Normalizer.urlRe]) не режем: запятая в «?ids=1,2» или адрес длиннее maxLen иначе рвали ссылку, и хвост
     * читался по частям; нет разреза левее — режем сразу после адреса. Запятая между цифрами — дробь («и 49,2 тысячи»
     * у чтеца было «сорок девять | две тысячи»), пробел между разрядами («1 026 | 000») — тоже число, по ним не режем.
     * Пробел вплотную к числу тоже плох: перед числом отрывает от него предлог или сокращение («до | 11:45» читалось
     * «до | одиннадцать сорок пять», «больше | 2 млрд» — именительным), за числом — слово («27,2 | тысячи»); пробел после
     * точки сокращения оставляет его неразвёрнутым («ст. | 346»). Поэтому сначала пробел без всего этого, потом не за
     * числом, потом не между числом и словом, потом любой вне числа; сперва с головой не короче [MIN_HEAD]
     * («а | 1 000 1 000 …»). */
    fun cut(s: String, maxLen: Int): Int {
        val urls = if (Normalizer.hasUrl(s)) Normalizer.urlRe.findAll(s).map { it.range }.toList() else emptyList()
        fun last(c: Char, ok: (Int) -> Boolean = { true }): Int? {
            var i = s.lastIndexOf(c, maxLen)
            while (i > 0 && (urls.any { i in it } || inNumber(s, i) || !ok(i))) i = s.lastIndexOf(c, i - 1)
            return i.takeIf { it > 0 }
        }
        fun digit(i: Int) = i in s.indices && s[i].isDigit()
        // «№», «§» — часть номера («под | № 7» читалось «под | номер семь»)
        fun numLike(i: Int) = digit(i) || i in s.indices && s[i] in "№§"
        // короткое слово (предлог) перед коротким сокращением с точкой: «на | вул. Леніна» — «вуліца» без «на»
        fun prepAbbr(i: Int): Boolean {
            var a = i - 1; while (a >= 0 && s[a].isLetter()) a--
            var b = i + 1; while (b < s.length && s[b].isLetter()) b++
            // точка последним знаком — конец фразы («за хлеб.»), не сокращение
            return i - 1 - a in 1..3 && b - i - 1 in 1..5 && b + 1 < s.length && s[b] == '.'
        }
        val spaces = listOf<(Int) -> Boolean>({ !numLike(it - 1) && !numLike(it + 1) && s[it - 1] != '.' && !prepAbbr(it) }, { !digit(it - 1) },
            { !digit(it - 1) || !(it + 1 < s.length && s[it + 1].isLetter()) }, { true })
        // голову не короче MIN_HEAD ищем без последнего прохода: «21 | книгу» хуже короткой головы
        return last(',') ?: spaces.dropLast(1).firstNotNullOfOrNull { p -> last(' ') { it >= MIN_HEAD && p(it) } }
            ?: spaces.firstNotNullOfOrNull { p -> last(' ', p) } ?: urls.firstOrNull { maxLen in it }?.last ?: maxLen
    }
    private const val MIN_HEAD = 20

    /** Знак [i] внутри числа: запятая дроби («49,2») или пробел перед группой разряда из трёх цифр («1 026 000»). */
    private fun inNumber(s: String, i: Int): Boolean {
        fun d(k: Int) = k in s.indices && s[k].isDigit()
        return d(i - 1) && (s[i] == ',' && d(i + 1) || s[i] == ' ' && d(i + 1) && d(i + 2) && d(i + 3) && !d(i + 4))
    }

    private fun limit(s: String, maxLen: Int, measure: ((String) -> Int)?): List<String> {
        if (s.length <= maxLen && (measure == null || !mayInflate(s, maxLen) || measure(s) <= maxLen)) return listOf(s)
        val cut = if (measure == null) cut(s, maxLen) else cutMeasured(s, maxLen, measure)
        if (cut + 1 >= s.length) return listOf(s)  // адрес до самого конца или короткий кусок без запятой и пробела — резать негде
        return listOf(head(s, cut)) + limit(s.substring(cut + 1).trim(), maxLen, measure)
    }
}
