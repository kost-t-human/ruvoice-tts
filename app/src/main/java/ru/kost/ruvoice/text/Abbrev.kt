package ru.kost.ruvoice.text

/**
 * Чтение аббревиатур по буквам: «ФСБ» → «эф эс б+э», «USB» → «ю эс б+и».
 * Токен — 2-6 заглавных кириллических или 2-5 заглавных латинских букв подряд, без цифр
 * и букв другого регистра рядом (границы через lookaround, без \b). Аббревиатура читается
 * по буквам, если в ней нет гласных, либо она явно в списке «по буквам»; иначе токен не
 * трогаем — это либо слово-акроним (НАТО, iPhone), либо не аббревиатура (ГЛАВА).
 * Токены рядом с дефисом и цифрой («Р-9», «8К74») не матчатся — их читает Normalizer.cyrCodes через [codePart].
 */
object Abbrev {
    private const val CYR_VOWELS = "АЕЁИОУЫЭЮЯ"

    // для латиницы I и Y гласными не считаются: FBI, HDMI и подобные всё равно читаются по
    // буквам как «нет гласных», а не остаются словом
    private const val LAT_VOWELS_FOR_AUTO_SPELL = "AEOU"

    // ударная гласная в имени буквы (последняя буква токена получает "+" перед ней)
    private const val VOWELS_IN_NAMES = "аеёиоуыэюя"

    // кириллица с гласными, которая всё равно читается по буквам
    private val cyrSpellSet = setOf(
        "МГУ", "НЛО", "ЭВМ", "ПТУ", "ОАО", "ООО", "ИНН", "ЦРУ", "УВД", "ПВО",
        "ЕС", "АО", "ИО", "ИТ", "ОРТ", "ЛДПР", "КПРФ", "СНГ", "ФРГ", "ГДР", "ЦСКА",
        "ЖКХ", "МВФ", "ЕГЭ", "АЭС", "ОАЭ", "ИП", "УК", "СФРЮ"
    )

    // латиница с гласными, которая всё равно читается по буквам
    private val latSpellSet = setOf(
        "USB", "URL", "API", "CPU", "GPU", "IBM", "IP", "ISBN", "OS", "SOS", "UFO",
        "UK", "UN", "USA", "UTF", "VGA", "WTO", "CIA", "EU", "TV", "PC", "AI", "IT",
        "ID", "OK", "DNA", "CEO", "VIP", "USSR",
        // одна гласная, словом читалось «афк», «нб+а» (жалоба 28.10.2026)
        "UFC", "NBA", "HBO", "MMA", "WWE", "ATP", "AMD", "UPS", "ABC", "MBA", "ATM", "UAE", "USD", "AOL"
    )

    // готовое чтение для аббревиатур, где механическая расшифровка по буквам не совпадает
    // с реальным произношением («гэ и бэ дэ дэ» никто так не говорит — только «ги-бэ-дэ-дэ»)
    // США по традиции «сэ-шэ-а», не по именам букв; СМИ — словом («см+и»), а не «эс эм и» (жалоба 30.09.2026)
    private val cyrExceptions = mapOf("ГИБДД" to "ги бэ дэ д+э", "США" to "сэ шэ +а", "СМИ" to "см+и")
    // Латиница без A/E/O/U, которую говорят словом, а не по буквам: SIM — «сим», не «эс ай эм» (жалоба 30.09.2026).
    // «SIM-карта», «PIN-код» тоже: дефис со словом токену не мешает
    private val latExceptions = mapOf("SIM" to "с+им", "PIN" to "п+ин", "GIF" to "г+иф", "MIDI" to "м+иди", "WIFI" to "вайф+ай")

    // Три буквы с единственной гласной с краю («ЛКИ», «ТМА», «ШПУ», «АКС») слогом не произносятся —
    // по буквам. Обычные слова того же вида и заголовки капсом не трогаем.
    // ponytail: стоп-лист частых слов, а не словарь; пополнять по жалобам
    private val edgeVowelWords = setOf(
        "что", "кто", "где", "два", "две", "три", "сто", "все", "всё", "вся", "мне", "вне", "для", "дни", "дно",
        "дна", "дня", "зло", "зла", "сны", "сна", "шла", "шло", "шли", "зря", "рта", "рту", "рты", "пса", "псы",
        "мха", "шва", "швы", "вши", "акт", "иск", "ест", "арт", "ёрш", "ост", "спа", "бра", "тла"
    )
    private val capsWordBefore = Regex("""(?<![\p{L}\d])[А-ЯЁ]{4,}[\s,:;—–-]*$""")
    private val capsWordAfter = Regex("""^[\s,:;—–-]*[А-ЯЁ]{4,}(?![\p{L}\d])""")

    private fun edgeVowel(t: String) = t.length == 3 && t.count { it in CYR_VOWELS } == 1 &&
        (t[0] in CYR_VOWELS || t[2] in CYR_VOWELS) && t.none { it in "ЙЬЪ" } && t.lowercase() !in edgeVowelWords

    // «эр», «эн», «эм» модель читает как «р», «н», «м», «че» как «чо» (на слух 24.09.2026, TalkBack);
    // латиница: «зед» звучит «зет», M и N — те же «эм», «эн» (25.09.2026). Эти имена и в аббревиатурах
    private val cyrLetterNames = mapOf(
        'А' to "а", 'Б' to "бэ", 'В' to "вэ", 'Г' to "гэ", 'Д' to "дэ", 'Е' to "е",
        'Ё' to "ё", 'Ж' to "жэ", 'З' to "зэ", 'И' to "и", 'Й' to "и краткое",
        'К' to "ка", 'Л' to "эл", 'М' to "эмм", 'Н' to "энн", 'О' to "о", 'П' to "пэ",
        'Р' to "ээр", 'С' to "эс", 'Т' to "тэ", 'У' to "у", 'Ф' to "эф", 'Х' to "ха",
        'Ц' to "цэ", 'Ч' to "чэ", 'Ш' to "ша", 'Щ' to "ща", 'Ъ' to "твёрдый знак",
        'Ы' to "ы", 'Ь' to "мягкий знак", 'Э' to "э", 'Ю' to "ю", 'Я' to "я"
    )

    val latLetterNames = mapOf(
        'A' to "эй", 'B' to "би", 'C' to "си", 'D' to "ди", 'E' to "и", 'F' to "эф",
        'G' to "джи", 'H' to "эйч", 'I' to "ай", 'J' to "джей", 'K' to "кей", 'L' to "эл",
        'M' to "эмм", 'N' to "энн", 'O' to "оу", 'P' to "пи", 'Q' to "кью", 'R' to "ар",
        'S' to "эс", 'T' to "ти", 'U' to "ю", 'V' to "ви", 'W' to "дабл ю", 'X' to "экс",
        'Y' to "уай", 'Z' to "зэдд"
    )

    // (?<!\d-)...(?!-\d) — не матчить токен, если он приклеен к цифре через дефис
    private val cyrToken = Regex("""(?<!\d-)(?<![\p{L}\d])[А-ЯЁ]{2,6}(?![\p{L}\d])(?!-\d)""")
    private val latToken = Regex("""(?<!\d-)(?<![\p{L}\d])[A-Z]{2,5}(?![\p{L}\d])(?!-\d)""")

    // Строчными: расшифровки YouTube, чаты пишут «ввп», «жкх», «ндс» (30.09.2026) — модель читает голые согласные.
    // Русских слов без гласных нет, кроме предлогов из одной буквы, сокращений с точкой/после числа и междометий.
    // «+» и знак ударения рядом — часть слова («Фр+идрих», «сл́ова»), дефис — составное слово или код
    private val cyrLowerToken = Regex("""(?<![\p{L}\d+\u0301-])[А-ЯЁа-яё][а-яё]{1,4}(?![\p{L}\d+\u0301-])""")
    // ponytail: стоп-лист, пополнять по жалобам
    private val lowerNotAbbr = setOf(
        // единицы и сокращения, которые раскрывает Normalizer или читают словом
        "мм", "см", "км", "дм", "кг", "мг", "гр", "мл", "кв", "шт", "ст", "гг", "вв", "тт", "пп", "пр", "св", "гл", "стр",
        "мн", "мкм", "мкг", "мс", "нм", "млн", "млрд", "трлн", "тг", "кб", "мб", "гб", "тб", "вт", "квт", "мвт", "гц", "кгц", "мгц", "кл", "дж", "тл", "вб", "гн", "сб", "вс", "пн", "чт", "пт",
        "др", "тд", "тп", "вкл", "откл", "пж", "пжл", "плз", "спс", "нзч", "здр", "прв", "крч", "вщ", "лл",
        // междометия
        "хм", "гм", "гмм", "кхм", "хмм", "тс", "тсс", "тссс", "пст", "псс", "псст", "брр", "шш", "пф", "пфф", "фф", "чш", "цц", "мгм", "бр", "тпр"
    )

    // Строчные с гласными, которые всё равно по буквам: «эвм» читалось словом (жалоба 06.10.2026). Только те, что не
    // совпадают с живым словом (сверено с AOT и Викисловарем: «ии» — род. от Ия, нет; «мгу», «инн» — редкие формы, да;
    // «ооо» нет — это и междометие «ооо, как красиво»)
    private val lowerSpellSet = setOf(
        "эвм", "мгу", "нло", "пту", "оао", "инн", "цру", "увд", "пво", "лдпр", "кпрф", "фрг", "цска", "егэ",
        "аэс", "оаэ", "оон", "оэср"
    )

    // с заглавной — только от трёх букв: «Кл», «Вт», «Дж» — единицы, а «Ндс» в начале фразы — аббревиатура
    private fun lowerAbbr(t: String) = t.length > 2 && t.lowercase() in lowerSpellSet ||
        (t.length > 2 || t[0].isLowerCase()) && t.none { it.uppercaseChar() in CYR_VOWELS || it in "йьъЙЬЪ" } &&
        t.lowercase().toSet().size > 1 && t.lowercase() !in lowerNotAbbr

    // Инициал перед фамилией или вторым инициалом: «Джона Ф. Кеннеди» читалось «джонаф», пауза, «кеннеди»
    // (жалоба 08.10.2026) — именем буквы и без точки. «Т. е.», «Н. Э.» к этому шагу уже раскрыты
    // Второй инициал после первого — и перед строчным словом: «Артемьев Т. Е. пришёл», «А.С. Пушкин»
    private val initialRe = Regex("""(?<![\p{L}\d])[А-ЯЁ]\.(?=\s*[А-ЯЁ](?:[а-яё]|\.))|(?<=(?<![\p{L}\d])[А-ЯЁ]\.\s?)[А-ЯЁ]\.""")

    // Буква-класс: «класс Б», «класса С», «классов С и Б», «категории В» — именем буквы (без правила «в»/«с» читались
    // предлогом, «б» голой согласной; свой словарь пользователя 16.11.2026). Буква перед словом — только не совпадающая
    // с предлогом/союзом: «Б класса» — «бэ класса», а «В классе было тихо», «С класса начинали» — предлоги.
    // Точка после буквы — конец предложения («класса Б.»), но не инициалы («класса В.С. Петров»)
    private const val classWord = """(?:[Кк]ласс(?:а|у|ом|е|ы|ов|ам|ами|ах)?|[Кк]атегори(?:я|и|ю|ей|ям|ями|ях))"""
    private const val classLetter = """[А-ЯЁ](?![\p{L}\d])(?!-[А-ЯЁ])(?!\.[\p{L}\d])"""
    private val classAfterRe = Regex("""(?<![\p{L}])$classWord(?:\s+$classLetter(?:\s*(?:,|и|или|/)\s*$classLetter)*)""")
    private val classBeforeRe = Regex("""(?<![\p{L}\d])[БГДЕЖЗЛМНПРТФХЦЧШЩЭЮ](?=\s+$classWord(?![\p{L}]))""")
    private val classLetterRe = Regex("""(?<![\p{L}])$classLetter""")
    private fun classLetters(text: String): String = classBeforeRe.replace(classAfterRe.replace(text) { m ->
        val head = m.value.takeWhile { it.isLetter() }
        head + classLetterRe.replace(m.value.substring(head.length)) { stressedName(it.value[0]) }
    }) { stressedName(it.value[0]) }
    /** «а» без ударения модель глотает, как союз. */
    private fun stressedName(c: Char) = cyrLetterNames.getValue(c).let { if (it.length == 1) "+$it" else it }

    // Буква после слова, которое так называют: «группа а», «отдел Р», «план-Б», «гепатит "с"» (жалоба 25.12.2026).
    // ponytail: список слов, пополнять по жалобам
    private const val LETTER_NOUNS = "класс(?!и|н)|категори|групп|подгрупп|отдел(?!к|ь)|подотдел|подраздел|подразделени|раздел(?!к|ь)|команд(?!и|о)|бригад(?!и)|отряд|рот(?=[аыуе]|ой)|взвод|дивизион|цех|участ(?:ок|к)|" +
        "план(?!к|е[рт])|вариант|пункт|подпункт|част(?=[ьи]|ей|ям|ях)|приложени|форм(?!и|ул|ат)|схем|рисун(?:ок|к)|таблиц|график|корпус|строени|подъезд|секци|блок|сектор|зон(?!д|т)|" +
        "терминал|платформ|вход(?!и|я)|выход(?!и|я)|трибун|палат|лини|маршрут|станци|объект|субъект|проект|агент|литер(?!а[тл])|букв(?!а[лр]|о)|кнопк|клавиш|точк|вершин|" +
        "витамин|гепатит|грипп|штамм|серии|серия|серию|тип(?!о|и|ч)|модел(?=[ьи]|ей|ям|ях)|уров(?:ень|н)|лиг"
    private val nounLetterRe = Regex("""(?<![\p{L}\d-])($LETTER_NOUNS)(?:а|у|ы|и|е|я|ю|ь|й|ом|ем|ём|ой|ей|ов|ам|ям|ами|ями|ах|ях)?(\s+|-)(["«„“]?)([А-ЯЁX])(?![\p{L}\d+\u0301'’`´‘])""", RegexOption.IGNORE_CASE)
    private val listLetterRe = Regex("""(\s*,\s*|\s*/\s*|\s+(?:и|или)\s+|\s*[-–—]\s*(?=["«„“][А-Яа-яЁё]["»“”]))(["«„“]?)([А-ЯЁXа-яё])(?![\p{L}\d+\u0301])""")
    private val letterEndRe = Regex("""^["»“”]?\s*(?:[.!?]+\s*$|[,;:!?)\]])""")   // «собирать команду к…» — оборванный предлог
    private val letterDotRe = Regex("""^["»“”]?\s*\.(?!\.*\s*$)""")
    private val letterCodeRe = Regex("""^["»“”]?(?:-?[\d\p{L}]|/(?:\d|\p{L}{2}|\p{Ll}))""")
    private val letterListRe = Regex("""^["»“”]?\s+(?:и|или)\s+["«„“]?[а-яё](?![\p{L}\d])(?=["»“”]?\s*(?:$|[.,;:!?…)]|\s(?:и|или)\s))""")
    private val titleWordRe = Regex("""^\s+(?:[А-ЯЁ][а-яё]+|контакте(?!\p{L}))""")
    private val wouldRe = Regex("""^(?:\s+[а-яё]+){0,3}\s+[а-яё]+(?:л|ла|ло|ли|лся|лась|лось|лись|ть|ться|ти|тись)(?!\p{L})""")
    // Одиночная заглавная согласная, которая не предлог, и без такого слова рядом — буква: «из А в Б», «господин Н». После числа —
    // единица, с точкой — инициал или сокращение; Х — ещё и римская десятка
    // Косая черта — сокращение («Ж/д», «Б/у», «60 КМ/Ч»), тире со строчной — заикание и «М–да»; «_Н_Е_», «Ф у т» — разрядка
    private val loneCapRe = Regex("""(?<![\p{L}\d_+.№'’`´‘/*-])(?<!\d[\s\u00A0\u202F])(?<!(?:[Кк]ласс\p{L}{0,3}|[Кк]атегори\p{L}{1,3})\s)(?![МНШ]\s*[?!])[БГДЖЗЛМНПРТФЦЧШЩ]""" +
        """(?![\p{L}\d_+\u0301'’`´‘.…×/*-]|:\S|[–—]\p{Ll}|(?:\s[аивксоуябж])*\s[^\P{Ll}аивксоуябж](?![\p{L}.]))(?!\s*\d)""")   // «М?», «Н!», «Ш!» — междометия, «Л:d5» — ладья

    private val nounStemRe = Regex("""(?<![\p{L}\d-])(?:$LETTER_NOUNS)$""", RegexOption.IGNORE_CASE)
    fun isLetterNoun(text: String, end: Int) = nounStemRe.containsMatchIn(text.substring(maxOf(0, end - 20), end))

    // «Часть X», «в разделе X», «в первой части X века» — римская десятка
    private val romanNounRe = Regex("""^(?:част|приложени|раздел|подраздел|пункт|подпункт|таблиц|рисун|график|форм|схем|уров|класс|категори)""", RegexOption.IGNORE_CASE)
    private val classWordRe = Regex("""^(?:класс|категори)""", RegexOption.IGNORE_CASE)
    private val articleAheadRe = Regex("""^\s+(?:стат(?:ьи|ей)|ст\.|пункта|приложения|договора|закона|кодекса)(?!\p{L})""", RegexOption.IGNORE_CASE)
    // «п. «в» ч. 2 ст. 105»: у сокращения — только в кавычках, «и т. п. В лесу»
    private val quotedPointRe = Regex("""((?<!\p{L})(?:п|пп|подп|лит)\.\s*)((?:["«„][а-яё]["»“](?:\s*,\s*|\s+и\s+|\s*[-–—]\s*)?)+)""", RegexOption.IGNORE_CASE)
    private val quotedClassRe = Regex("""(?<![\p{L}\d.,/-])([1-9]|1[0-2]) ?["«]([А-ЯЁ])["»](?=(?:(?:,| и| или) \d{1,2} ?["«]?[А-ЯЁ]["»]?){0,9}\s+класс)""")   // «10 «А» и 11 «Б» классы»
    private val quotedLetterRe = Regex("""(?<=["«„])[а-яё](?=["»“])""", RegexOption.IGNORE_CASE)
    private val ampBehindRe = Regex("""\d\s?А\s+$""")
    private val latListRe = Regex("""^["»“”]?\s*(?:,|/|и|или)\s*["«„“]?[A-Z](?!\p{L})""", RegexOption.IGNORE_CASE)
    private val centuryRe = Regex("""^\s+(?:век|столет|тысячелет|съезд|в\.)""", RegexOption.IGNORE_CASE)

    /** Имя ли буквы [c] то, что стоит перед [rest]: заглавная — почти всегда, строчная «а», «в», «с» бывает и словом
     * («группа с гитарой»). [sure] — в кавычках или через дефис,
     * [short] — вся фраза из двух-трёх слов: у подписи на кнопке точки нет, а у куска текста после предлога стоит продолжение. */
    private fun isName(c: Char, sure: Boolean, short: Boolean, rest: String): Boolean = when {
        letterCodeRe.containsMatchIn(rest) -> false   // «группа А-95»
        sure -> true
        letterDotRe.containsMatchIn(rest) -> false   // «отдел К. Петрова», «группа г. Москвы»
        c.isUpperCase() -> c !in "АВИКОСУЯ" || !titleWordRe.containsMatchIn(rest)   // «Группа С Севера» — заголовок
        c == 'б' -> !wouldRe.containsMatchIn(rest)   // «команда б тогда победила», «команде б отдохнуть»
        c !in "авикосуяж" -> true   // «команда ж не виновата»
        c == 'я' -> false
        else -> ((short || c == 'а') && rest.isBlank() || letterEndRe.containsMatchIn(rest)) && !(c == 'и' && rest.trimStart().startsWith(",")) || letterListRe.containsMatchIn(rest)
    }
    private fun nameOf(c: Char, noun: String): String = when (val u = c.uppercaseChar()) {
        'X' -> "икс"
        'Х' -> if (noun.startsWith("букв", true) || noun.startsWith("литер", true)) "ха" else "икс"
        else -> stressedName(u)
    }

    /** Буквы-названия — именами. До разбора знаков: он снимает кавычки и склеивает «группа-а». */
    fun nounLetters(source: String): String {
        val text = quotedPointRe.replace(quotedClassRe.replace(source, "$1 $2")) { m -> m.groupValues[1] + quotedLetterRe.replace(m.groupValues[2]) { nameOf(it.value[0], "") } }
        val out = StringBuilder(); var from = 0; val short = text.count { it == ' ' } < 3
        while (true) {
            val m = nounLetterRe.find(text, from) ?: break
            val noun = m.groupValues[1]; val caps = m.value.first().isUpperCase() && noun.none { it.isLowerCase() }
            fun low(ch: Char) = if (caps) ch.lowercaseChar() else ch   // «ГРУППА С УТРА» — размер букв ни о чём не говорит
            fun rest(at: Int) = text.substring(at, minOf(text.length, at + 60)).let { if (caps) it.lowercase() else it }
            val c = m.groupValues[4][0]; var end = m.range.last + 1; val hyphen = m.groupValues[2] == "-"
            val quote = m.groupValues[3].isNotEmpty(); val closed = text.getOrElse(end) { ' ' } in "\"»“”"
            val roman = c in "XХ" && (romanNounRe.containsMatchIn(noun) || centuryRe.containsMatchIn(rest(end)))
            val byClass = c.isUpperCase() && classWordRe.containsMatchIn(noun) && (m.groupValues[3].isEmpty() || ampBehindRe.containsMatchIn(text.substring(maxOf(0, m.range.first - 6), m.range.first)))   // [classLetters]; до него «10 А класса С» должно стать амперами
            val latList = c == 'X' && latListRe.containsMatchIn(rest(end))   // «буквы X, Y и Z» — все по-английски
            val please = hyphen && c == 'с'   // «вот план-с, барин»
            if (roman || byClass || latList || please || quote && !closed ||   // «до команды "В атаку!"»
                !isName(low(c), hyphen && !text.startsWith("!", end) || quote, short, rest(end))) {
                out.append(text, from, end); from = end; continue
            }
            out.append(text, from, m.groups[2]!!.range.first).append(if (hyphen) " " else m.groupValues[2]).append(m.groupValues[3]).append(nameOf(c, noun))
            // «пункты а, б, в статьи 5»: в перечне после запятой «в» — тоже пункт
            // «группы А, Б и В»: остальные той же величины
            while (true) {
                val q = if (text.getOrElse(end) { ' ' } in "\"»“”") 1 else 0
                val l = listLetterRe.matchAt(text, end + q) ?: break
                val n = l.groupValues[3][0]; val to = l.range.last + 1
                if (n.isUpperCase() != c.isUpperCase() || !isName(low(n), l.groupValues[2].isNotEmpty(), true, rest(to)) && !(',' in l.groupValues[1] && articleAheadRe.containsMatchIn(rest(to)))) break
                out.append(text, end, end + q).append(l.groupValues[1]).append(l.groupValues[2]).append(nameOf(n, noun)); end = to
            }
            from = end
        }
        val t = if (from == 0) text else out.append(text, from, text.length).toString()
        return loneCapRe.replace(t) { m ->
            val caps = capsWordBefore.containsMatchIn(t.substring(maxOf(0, m.range.first - 40), m.range.first)) ||
                capsWordAfter.containsMatchIn(t.substring(m.range.last + 1, minOf(t.length, m.range.last + 41)))
            if (caps) m.value else cyrLetterNames.getValue(m.value[0])
        }
    }

    fun apply(text: String, rules: Rules = Rules()): String {
        val src = if (rules.on("class_letter")) classLetters(text) else text
        val inits = if (rules.on("spell_cyr")) initialRe.replace(src) { m ->
            cyrLetterNames.getValue(m.value[0]) + if (src.getOrNull(m.range.last + 1)?.isLetter() == true) " " else ""
        } else src
        val withCyr = if (rules.on("spell_cyr")) cyrLowerToken.replace(cyrToken.replace(inits) { m ->
            // соседнее слово капсом — заголовок или крик («ЧТО ДЕЛАТЬ»), не аббревиатура
            val caps = capsWordBefore.containsMatchIn(inits.substring(maxOf(0, m.range.first - 40), m.range.first)) ||
                capsWordAfter.containsMatchIn(inits.substring(m.range.last + 1, minOf(inits.length, m.range.last + 41)))
            spellCyr(m.value, !caps)
        }) { m -> if (lowerAbbr(m.value)) spellOut(m.value.uppercase(), cyrLetterNames) else m.value } else src
        return if (rules.on("spell_lat")) latToken.replace(withCyr) { spellLat(it.value) } else withCyr
    }

    private fun spellCyr(token: String, edge: Boolean = true): String {
        cyrExceptions[token]?.let { return it }
        val spell = token.none { it in CYR_VOWELS } || token in cyrSpellSet || edge && edgeVowel(token)
        return if (spell) spellOut(token, cyrLetterNames) else token
    }

    /** Буквенная часть кода («Р» в «Р-9», «К» в «8К74», «РД» в «РД-170»): одна-две буквы — всегда по буквам
     * («АК-74» — «а ка»), длиннее — как аббревиатура, а слово («ГАЗ-66», «ЗИЛ-130») остаётся словом. */
    fun codePart(letters: String): String =
        if (letters.length <= 2) spellOut(letters, cyrLetterNames) else spellCyr(letters)

    // Две заглавные латинские почти всегда сокращение («UX», «SE», «FE», «AI»), кроме английских слов.
    private val latTwoLetterWords = setOf("OK", "NO", "GO", "SO", "DO", "WE", "ME", "MY", "HE", "BE", "HI", "OH", "IF", "OR", "AT",
        "AS", "IN", "ON", "TO", "IT", "IS", "AN", "AM", "UP", "OF", "BY",
        // эра («500 CE») — отдельная нерешённая история (NORMALIZER.md), не трогаем
        "CE", "BC", "AD")

    private fun spellLat(token: String): String {
        latExceptions[token]?.let { return it }
        val spell = token.none { it in LAT_VOWELS_FOR_AUTO_SPELL } || token in latSpellSet ||
            token.length == 2 && token !in latTwoLetterWords
        return if (spell) spellOut(token, latLetterNames) else token
    }

    // имена букв через пробел, "+" перед гласной в имени последней буквы
    private fun spellOut(token: String, names: Map<Char, String>): String {
        // «рис. 3.2а», «рис. 1.5A»: номер пункта приводит сюда и строчную, и латинскую
        fun name(c: Char) = c.uppercaseChar().let { names[it] ?: latLetterNames[it] ?: cyrLetterNames[it] } ?: c.toString()
        val parts = token.map { name(it).replace("+", "") }.toMutableList()
        parts[parts.lastIndex] = withStress(name(token.last()))
        return parts.joinToString(" ")
    }

    // Запрос из одной буквы без слов вокруг (эхо ввода Jieshuo, на телефоне на слух 25.09.2026): «вэ» звучит «вы»,
    // «ы» — «пы»; точка у остальных букв хуже, поэтому только эти
    private val loneRequestNames = mapOf('В' to "в+э.", 'Ы' to "— +ы")

    /** Имя буквы, когда весь запрос — одна буква: [letterName] с поправками для голой буквы. end — имя последнее
     * во фразе: там v5_5_ru зажимает хвост в 13 кадров, и голое «б+э» звучит скомканно, а с «, заглавная» после —
     * полностью. Поэтому гласную на конце удваиваем и ставим точку: «б+ээ.», «+ээр.» (на слух 15.10.2026, лучше
     * тире после точки). Имена из двух слов («и краткое») не трогаем. */
    fun loneLetterName(c: Char, end: Boolean = true): String? = loneRequestNames[c.uppercaseChar()]
        ?: letterName(c)?.let { if (!end || ' ' in it) it else it + (if (it.last() in "аеёиоуыэюя") it.last().toString() else "") + "." }

    /** Имя буквы с ударением для любой кириллической/латинской буквы; null — не буква из таблиц.
     * Для одиночной буквы (TalkBack, посимвольная TtsSpan), не для аббревиатур. */
    fun letterName(c: Char): String? =
        (cyrLetterNames[c.uppercaseChar()] ?: latLetterNames[c.uppercaseChar()])?.let(::withStress)

    private fun withStress(name: String): String {
        if (name == "уай") return "у+ай"   // ударение не на первой гласной
        val i = name.indexOfFirst { it in VOWELS_IN_NAMES }
        return if (i < 0) name else name.substring(0, i) + "+" + name.substring(i)
    }
}
