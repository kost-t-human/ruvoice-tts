package ru.kost.ruvoice.text

import ru.kost.ruvoice.SileroData

interface StressModels {
    fun accentor(words: List<String>): Pair<Array<FloatArray>, Array<FloatArray>>
    fun homo(ids: List<LongArray>, starts: LongArray, ends: LongArray): FloatArray
}

/** Кто решил, как читать слово: правило движка, его словари ударений и "ё", нейросеть или слитые списки ударений. */
enum class By { RULE, WORDS, NEURAL, DICT }

/** Для "Почему так читается": слово на месте at в text решил by, key - слово, как его нашли в списках. Проходы говорят по
 * порядку, прав последний; о слове, на котором "+" уже стоял, молчат. При чтении не задан, и ничего лишнего не считается. */
typealias Heard = (text: String, at: Int, by: By, key: String) -> Unit

private val verbEnd = Regex("[а-яё]+([её]т|ит|ут|ют|ат|ят|[её]шь|ишь|[её]м|им|[её]те|ите|л|ла|ло|ли|ть|ти|чь|ай|яй|уй|юй|ой|ей|йте|ся|сь)")
/** Причастия и прилагательные, которых нет в таблице («сломанной», «кодвусийской»), и местоимения («одной», «той»). */
private val participleAny = Regex("[а-яё]+((вш|ющ|ущ|ащ|ящ)[а-яё]+|(нн|н|т|ск|ш|щ)(ой|ей|ый|ий))")
/** Глаголы, управляющие родительным: «достигли л+еса», «лишился гл+аза», «боимся л+еса», «попросил сл+ова»; возвратное
 * «держаться» — «держись б+ерега» (жалоба 15.10.2026; «держать» без -ся — вин.). */
private val genVerb = Regex("[а-яё]*(дости|косн|каса|лиш|бо[иея]|опас|избе|сторон|слуша|проси|спроси|требов|треб|доби|добе|дожид|было|прибыло)[а-яё]*|[а-яё]*держ[а-яё]*(ся|сь)")
private val notVerb = setOf("ли", "или", "бы", "же", "уж", "ль", "ведь", "здесь", "хоть", "чуть", "пусть", "ей", "ней", "ею", "нею", "мной", "мною", "тобой", "тобою",
    "собой", "собою", "ним", "нём", "нем", "тем", "всем", "этим", "одним", "своим", "моим", "твоим", "нашим", "вашим", "каким", "таким",
    "самим", "кем", "чем", "ничем", "никем", "своей", "моей", "твоей", "нашей", "вашей", "всей", "чьей", "самой")
/** Глаголов в таблице морфологии нет: слово (в нижнем регистре) не из таблицы с глагольным окончанием и не причастие. */
internal fun verbLike(t: String, morph: Morph?) = t.isNotEmpty() && (morph == null || morph.tags(t) == 0) && verbEnd.matches(t) &&
    !participleAny.matches(t) && !genVerb.matches(t) && t !in notVerb

/** morph — таблица морфологии для согласования с прилагательным в gramPass; null — правило выключено. По умолчанию та же,
 * что у нормализатора (SileroModels.data() ставит её раз на процесс; в JVM-тестах без ассета — null).
 * layer — язык текста (по полю lang пака): у белорусского и украинского ударения ставит [LangStress] по акцентору пака и словарю
 * языка (в нём и поправки пака); русский конвейер (таблицы, омографы, «ё», акцентор) остаётся как был. */
class Stress(private val d: SileroData, private val models: StressModels, private val userDict: Map<String, String> = emptyMap(),
             private val rules: Rules = Rules(), private val morph: Morph? = Normalizer.morph, private val yo: YoDict? = YoDict.shared,
             private val hardE: HardE? = HardE.shared, val layer: TextLayer = Layers.RU, private val heard: Heard? = null) {
    private val vowels = "аоуыэиеяёю"
    private val tok = BertTokenizer(d)

    /** Ударения языка слоя (у белорусского — акцентор пака и словарь); null — русский конвейер ниже. */
    private val own = layer.stress(models, userDict, rules, heard)

    /** source — текст сегмента до нормализации: нормализатор опускает регистр, а правилу «самого + Имя» нужна заглавная
     * следующего слова. По умолчанию — сам sentence (тесты, аудит). */
    /** «Разбор»: не null — сюда пишется текст после каждого прохода и вероятности акцентора по словам. */
    var trace: MutableList<String>? = null

    fun apply(sentence: String, source: String = sentence): String {
        val own = own ?: return ruApply(sentence, source)
        trace?.add("input: $sentence")
        return own(sentence).also { trace?.add("${layer.code}: $it") }
    }

    /** Названия букв: «Эс-ка Мэна» — аббревиатура по буквам, не частица. */
    private val letterNames = setOf("а", "бэ", "бе", "вэ", "ве", "гэ", "ге", "дэ", "де", "жэ", "зэ", "зе", "ка", "ха", "эль", "эл",
        "эм", "эн", "пэ", "пе", "эр", "эс", "тэ", "те", "эф", "це", "цэ", "че", "ша", "ща", "ще")
    private fun fuseKa(s: String, source: String): String {
        if ("-к+а" !in s.lowercase()) return s
        val words = kaSourceRe.findAll(source).filter { it.value.endsWith("ка") }.map { it.groupValues[1].lowercase().replace('ё', 'е') }
            .filter { it !in letterNames }.toSet()
        return kaRe.replace(s) { m -> if (m.groupValues[1].replace("+", "").lowercase().replace('ё', 'е') in words) m.groupValues[1] + "ка" else m.value }
    }

    private fun ruApply(sentence: String, source: String): String {
        if (!runRe.containsMatchIn(sentence)) return ruApplyPlain(sentence, source)
        fun key(w: String) = w.replace("+", "").lowercase().replace('ё', 'е')
        val counts = ArrayList<Pair<String, IntArray>>()   // схлопнутое слово → сколько букв было на месте каждой его буквы
        val collapsed = wordRe.replace(sentence) { m ->
            if (!runRe.containsMatchIn(m.value)) return@replace m.value
            val w = m.value.replace("+", ""); val cnt = ArrayList<Int>(); var i = 0
            while (i < w.length) {
                var j = i + 1
                while (j < w.length && w[j].lowercaseChar() == w[i].lowercaseChar()) j++
                if (j - i >= 3 && w[i].lowercaseChar() in vowels) { cnt += j - i; i = j } else { cnt += 1; i++ }
            }
            runRe.replace(m.value) { it.value.take(1) }.also { counts += key(it) to cnt.toIntArray() }
        }
        val s = ruApplyPlain(collapsed, runRe.replace(source) { it.value.take(1) })
        return wordRe.replace(s) { m ->
            val k = counts.indexOfFirst { it.first == key(m.value) }
            if (k < 0) return@replace m.value
            val cnt = counts.removeAt(k).second; var j = 0
            buildString { for (c in m.value) if (c == '+') append(c) else { append(c); repeat(cnt.getOrElse(j++) { 1 } - 1) { append(c.lowercaseChar()) } } }
        }
    }

    private fun ruApplyPlain(sentence: String, source: String): String {
        var s = sentence
        fun step(name: String, next: String) { trace?.add("$name: $next"); s = next }
        trace?.add("input: $sentence")
        // слова, пришедшие уже с «+» (фраза из словаря замен или ударение в самом тексте): словарь ударений их не трогает,
        // фраза конкретнее слова («обливаясь п+отом» против «потом = пот+ом»)
        val preset = wordRe.findAll(sentence).filter { '+' in it.value }.map { it.value.lowercase() }.toSet()
        if (rules.on("gram")) { val was = s; step("gram", gramPass(surnamePass(s, source), source = source)); heard?.let { changed(was, s, it) } }
        if (rules.on("homo")) step("homo", homographPass(s))
        // «ё» только из текста: что поставили таблицы и омографы поверх «е» автора — назад; акцентор её не ставит
        if (rules.on("yo_text")) step("yo_text", YoDict.keepTextYo(s, source))
        if (rules.on("accentor")) step("accentor", accentorPass(s))
        step("dict", userDictPass(s, sentence, preset))
        // «скаж+и-к+а» — у частицы свой «+», модель тянет «а»: слитно и без знака, «скаж+ика» (жалоба 28.10.2026). После словаря:
        // слитное слово сдвинуло бы ему счёт слов, а «давай» из словаря пусть сначала получит своё ударение
        if (rules.on("accentor")) step("ka", fuseKa(s, source))
        // твёрдое [э] в заимствованиях — после всех ударений, чтобы модель и словари видели обычное «е»
        if (rules.on("hard_e") && hardE != null) step("hard_e", hardE.apply(s, source))
        return s
    }

    /** Какие слова поменял проход правил. */
    private fun changed(was: String, now: String, heard: Heard) {
        val a = wordRe.findAll(was).toList(); val b = wordRe.findAll(now).toList()
        if (a.size == b.size) for (i in b.indices) if (a[i].value != b[i].value) heard(now, b[i].range.first, By.RULE, "")
    }

    private fun surnamePass(sentence: String, source: String): String {
        val caps = surnameRe.findAll(source).map { m ->
            m.value[0].isUpperCase() && m.value.drop(1).all { it.isLowerCase() } && !sentStartRe.containsMatchIn(source.substring(0, m.range.first))
        }.toList()
        if (caps.none { it } || surnameRe.findAll(sentence).count() != caps.size) return sentence
        var i = 0
        return surnameRe.replace(sentence) { m ->
            if (!caps[i++]) m.value else surnames.getValue(m.value.lowercase()).let { if (m.value[0].isUpperCase()) it.replaceFirstChar(Char::uppercaseChar) else it }
        }
    }

    // ---- грамматика: падеж или часть речи по предыдущему слову ----
    private val genGov = setOf("с", "со", "из", "изо", "от", "ото", "у", "до", "без", "безо", "для", "около", "вдоль", "возле",
        "мимо", "после", "кроме", "вокруг", "против", "среди", "из-за", "из-под", "ради", "вместо", "подле", "близ", "накануне",
        "вне", "насчёт", "насчет", "ввиду", "вследствие", "позади", "впереди", "посреди", "сверх", "свыше", "внутри", "внутрь", "вроде",
        "поперёк", "поперек",   // «поперёк седл+а» (жалоба 15.10.2026)
        "два", "две", "три", "четыре", "полтора", "полторы", "нет")
    /** «мало вод+ы», «много дом+ов»: только род. ед. (без запасного n — «он много сопел» глагол); по narusco 110:5. */
    private val quantGov = setOf("мало", "много", "немного", "немало", "больше", "меньше", "достаточно", "сколько", "столько", "полно")
    /** «половину оз+ера», «часть сл+ова»: доля целого — дальше род. п.; у омографов из таблицы это род. ед. (род. мн. другой: «озёр»). */
    private val partGov = setOf("половина", "половину", "половины", "половине", "половиной", "треть", "трети", "третью",
        "четверть", "четверти", "четвертью", "часть", "частью", "середина", "середину", "середины", "середине", "серединой")
    /** «воды нет», «времени мало»: количественное слово справа — род. ед. (по narusco 81:16). */
    private val quantNext = setOf("нет", "мало", "много", "немного", "достаточно", "больше", "меньше", "немало", "хватает", "хватало", "хватит")
    /** После глагола эти слова во мн. в ≥93 % (narusco+СинТагРус, n≥6): «заблестели глаз+а», «опустил р+уки». Общее правило
     * «глагол + слово → мн.» держится лишь на 74 % («бояться высот+ы», «дай вод+ы»), поэтому список. */
    private val verbPl = setOf("глаза", "руки", "слова", "ноги", "цены", "голоса", "войска", "слезы", "губы", "звезды", "трубы", "окна",
        "стены", "яйца", "острова", "весла", "колеса", "леса", "ордена", "поля", "свечи", "судьбы")
    private val neg = setOf("не", "нет", "ни")
    /** Первое слово предложения — подлежащее во мн. («Стрелы, прочертив дугу, упали»; BERT без глагола рядом берёт род. ед.):
     * по золоту библиотеки ≥98 % для этих слов (глаза 15 613:24, стрелы 416:0), не «дома» (наречие, 57 %), «земли», «города»,
     * «войны», «луны», не «воды» («Воды!» — родительный). Исключения — [initGen].
     * Регистра у Stress нет (нормализатор опускает), начало предложения — начало сегмента (start) или конец предложения перед словом. */
    private val initPl = setOf("глаза", "руки", "слова", "губы", "ноги", "ворота", "стены", "лица", "окна", "дела", "тела", "облака", "горы",
        "ноздри", "войска", "стрелы", "письма", "копы", "яйца", "леса", "свечи", "толпы", "цены", "пятна", "доски", "берега", "трубы",
        "семена", "реки", "семьи", "колокола")
    /** Первое слово всё же в род. ед. — молчим, решает BERT: отрицание дальше в предложении («Слова сочувствия не дождёшься»,
     * «Ноги моей не будет», «Леса поблизости не было»; но не «Глаза не слезятся» — «не» сразу перед глаголом во мн.), глагол с родительным рядом («Губы коснулся ветерок», «Стены замка
     * коснулся луч»), согласованное прилагательное в ед. («Леса густого тень», «Цены высокой») или существительное без
     * родительного («Свечи огарок», «Стрелы наконечник» — инверсия; «Глаза Анфертьева», «Стены домов» — род., мн.). */
    private fun initGen(w: String, nxt: String, nxt2: String, words: List<MatchResult>, i: Int): Boolean {
        val negPl = nxt in neg && verbLike(nxt2) && verbPlEnd.matches(nxt2)
        if (!negPl && words.drop(i + 1).any { it.value.lowercase() in neg } || genVerb.matches(nxt) || genVerb.matches(nxt2)) return true
        if (morph == null || nxt.isEmpty()) return false
        val t = morph.tags(nxt)
        if (Morph.isAdjective(t) && !Morph.isNoun(t)) return Morph.adjCases(t, null, true).none { it == Case.NOM || it == Case.ACC }
        return Morph.isNoun(t) && (Morph.nounCases(t, false) + Morph.nounCases(t, true)).none { it == Case.GEN }
    }
    /** «самого» перед словом с заглавной — «сам»: «атаковать самог+о Зарецкого» (BERT: «с+амого»). По золоту библиотеки 4819:1565,
     * весь «с+амого» — «до/от/у/с/из самого Х» (место: «до с+амого Парижа» 1003:4) и «того/этого самого Х». Без них ~1600:20. */
    private val samPlace = setOf("до", "от", "у", "с", "со", "из", "к", "ко", "около", "возле", "подле", "мимо", "вокруг", "вплоть",
        "того", "этого", "самого")
    private val dual = setOf("два", "две", "три", "четыре", "оба", "обе", "полтора")
    /** После притяжательного эти слова во мн. в ≥92 % (золото библиотеки: «его глаза» 16 289:135, «мои слова» 99,3 %), а BERT
     * на «его/её глаза» даёт род. ед. в 87 % случаев. Не «руки» (90 %, «коснулся его рук+и») и не «голоса» (48 %). После
     * род. предлога или «оба/два» перед притяжательным — род. ед.: «из его гл+аза», «оба его гл+аза». */
    private val possPl = setOf("глаза", "слова", "губы", "яйца", "окна", "ноги", "трубы", "войска")
    private val possPron = setOf("его", "её", "ее", "их", "мои", "твои", "свои", "наши", "ваши", "чьи")
    /** Подлежащее через одно слово перед глаголом во мн. («глаза снова сверкнули», «руки его дрожали»): по золоту ≥94 % для
     * этих слов, для «стены», «окна», «леса» 50–70 % — молчим. Между — не существительное, не глагол, не союз и не местоимение. */
    private val subjAdv = setOf("глаза", "руки", "слова", "ноги", "цены", "войска", "губы", "яйца", "свечи")
    private val notAdverb = setOf("и", "а", "но", "или", "же", "ли", "я", "ты", "он", "она", "оно", "мы", "вы", "они")
    private fun verbLike(t: String) = verbLike(t, morph)
    private fun adverbLike(t: String) = t.isNotEmpty() && t !in notAdverb && t !in neg && t !in dual && !verbLike(t) &&
        (morph == null || !Morph.isNoun(morph.tags(t)))
    private val prepOther = setOf("в", "во", "на", "за", "под", "подо", "через", "про", "сквозь", "о", "об", "обо", "по", "при",
        "к", "ко", "над", "надо", "перед", "передо", "между", "меж")
    /** Причастие в род. п. управляет винительным: «прикрывавшего ворота», «туманящего глаза». */
    private val participle = listOf("вшего", "ющего", "ущего", "ащего", "ящего")
    private val locPrep = setOf("в", "во", "на", "при")
    private val pronouns = setOf("я", "ты", "он", "она", "оно", "мы", "вы", "они")
    private val possessive = setOf("его", "её", "ее", "их")
    /** Местоимения с окончанием прилагательного: «не на чем ча́ю выпить» — не «в чужой крови́». */
    private val pronAdjLike = setOf("чем", "кем", "ничем", "никем", "ним", "нём", "нем", "ней", "ей", "ею", "нею", "мной", "тобой", "собой")
    /** На «-ого/-его» кончаются и местоимения, после которых стоит именительный: «его руки», «у него дела». */
    private val notAdjective = setOf("его", "него", "чего", "кого", "ничего", "никого", "некого", "нечего", "всего", "сего", "много", "немного", "итого",
        "отчего", "оттого")   // «отчего цены» наречие, «отчего дома» прилагательное — BERT прав в обоих, правило нет
    /** «масса вод+ы которой»: как partGov, мера вещества — дальше род. ед. (фраза Silero «воды которой» ставила мн.). */
    private val massGov = setOf("масса", "массу", "массы", "массой")
    /** «размером с горы», «высотой с дома»: после «с» вин. мн., не родительный. */
    private val sizeWords = setOf("размером", "высотой", "ростом", "величиной", "длиной", "шириной", "толщиной", "весом")
    /** После «две/три/четыре» прилагательное во мн., а слово — в род. ед.: «две толстые ноги». */
    private val count = setOf("два", "две", "три", "четыре", "оба", "обе", "полтора", "полторы")

    /** «вдоль стены» → «стен+ы», «за село» → «сел+о», «я ношу» → «нош+у», «вечного города» → «г+орода», «в озера» → «оз+ёра»: слово из
     * таблицы d.gram получает ударение по слову перед ним (между ними только пробелы). Дальше омографы и акцентор
     * его не трогают. Проверено на фразах чужих словарей: по каждой ветке правило право в 85–95 % расхождений с
     * моделью; согласование с прилагательным по окончанию («-ые», «-ой») пробовали — не лучше BERT, по таблице
     * морфологии (agree) — спорит со словарями в 1,5 % сработок. С той же таблицей «все» перед словом, которое
     * бывает только во мн. ч. («все крупные») или согласовано с «все» во мн. («все окна»), становится «вс+е».
     * Ещё: после фазового глагола инфинитив несов. вида («начал обполз+ать»), после «лишённые/полные» род.
     * («полные вод+ы»), после «размером с» вин. мн. («с г+оры»), второй предложный после в/на/при («в глуш+и»).
     * На корпусе GramPassCorpusTest споров со словарями ноль (с поправками gram_pass_overrides.txt). */
    /** «все» + сравнительная степень → «вс+ё» («всё сильнее», «всё больше»): по книгам с честной «ё» 97,7 % из 12 тыс.
     * «ранее/заранее» — нет («все ранее начатые»), «более-менее» с дефисом — тоже, «ее» — это «её». Зеркало — tools/phrases_extra.vse_yo. */
    private val vseCmp = setOf("больше", "меньше", "лучше", "хуже", "чаще", "реже", "дальше", "ближе", "выше", "ниже", "громче", "тише",
        "глубже", "короче", "дороже", "дешевле", "легче", "проще", "строже", "моложе", "старше", "позже", "раньше", "жарче", "ярче",
        "крепче", "слаще", "жестче", "резче", "толще", "тоньше", "шире", "круче", "гуще", "мягче")
    private val vseCmpNot = setOf("ее", "ранее", "заранее")
    private fun vseYo(w: String): Boolean {
        val v = w.replace("+", "").replace('ё', 'е')
        return '-' !in v && v !in vseCmpNot && (v.endsWith("ее") || v in vseCmp)
    }
    private val samDatPlace = setOf("к", "ко", "по", "тому", "этому", "же", "одному", "самому")
    /** start — sentence начинается с начала предложения (сегменты конвейера — да; обрывки словарей в GramPassCorpusTest — нет). */
    internal fun gramPass(sentence: String, start: Boolean = true, source: String = sentence): String {
        if (d.gram.isEmpty()) return sentence
        // регистр слова после «самого» — из исходного текста, по порядку вхождений
        val samCaps = samNameRe.findAll(source).map { it.groupValues[1][0].isUpperCase() }.toList(); var samI = 0
        val samDatCaps = samDatRe.findAll(source).map { it.groupValues[1][0].isUpperCase() }.toList(); var samDatI = 0
        val sb = StringBuilder(sentence)
        var prev = ""; var prev2 = ""; var prev3 = ""; var prev4 = ""; var prevStart = -1; var prevEnd = -1; var offset = 0
        var chainHead = ""   // слово перед цепочкой прилагательных во мн. ч., кончающейся на prev
        val words = gramWordRe.findAll(sentence).toList()
        for ((i, m) in words.withIndex()) {
            val w = m.value.lowercase()
            val e = d.gram[w]
            val adjacent = prevEnd >= 0 && sentence.subSequence(prevEnd, m.range.first).all { it.isWhitespace() }
            val nm = words.getOrNull(i + 1)
            val nxt = if (nm != null && sentence.subSequence(m.range.last + 1, nm.range.first).all { it.isWhitespace() }) nm.value.lowercase() else ""
            val nm2 = words.getOrNull(i + 2)
            val nxt2 = if (nxt.isNotEmpty() && nm2 != null && sentence.subSequence(nm!!.range.last + 1, nm2.range.first).all { it.isWhitespace() }) nm2.value.lowercase() else ""
            var vse = adjacent && prev == "все" && morph != null && Morph.pluralOnly(morph.tags(w.replace("+", "")))
            val prevOffset = offset
            if (e != null) {
                val verbNext = verbLike(nxt) && verbPlEnd.matches(nxt) || w in subjAdv && adverbLike(nxt) && verbLike(nxt2) && verbPlEnd.matches(nxt2)
                val subjPl = w in verbPl && "p" in e && verbNext && prev !in neg &&
                    prev !in dual && prev2 !in dual && prev3 !in dual && (morph == null || !Morph.isNoun(morph.tags(prev)) && !singularAdj(morph, prev))
                val pick = when {
                    !adjacent -> if (subjPl || rules.on("first_pl") && w in initPl && "p" in e && !initGen(w, nxt, nxt2, words, i) &&
                        (if (prevEnd < 0) start else sentEnd.containsMatchIn(sentence.subSequence(prevEnd, m.range.first)))) e["p"] else null
                    "i" in e -> if (phaseRe.matches(prev)) e["i"] else null
                    // «её глаз+а», «в его глаз+а», «из его гл+аза»; за существительным или прилагательным в косвенном падеже
                    // («хрусталик его глаза», «одного его слова») — молчим, там род. ед. и решают фразы Silero
                    prev in possPron && w in possPl -> if (prev2 == "с" && prev3 in sizeWords) e["p"]   // «толщиной с мои н+оги»
                        else if (prev2 in genGov || prev2 in dual || prev2 in quantGov || genVerb.matches(prev2) ||
                        (prev2 == "под" || prev2 == "за") && prev3 == "из") e["g"]
                        else if (obliqueEnd.matches(prev2) || morph != null && morph.tags(prev2) != 0) null else e["p"]
                    (prev == "под" || prev == "за") && prev2 == "из" -> e["g"] ?: e["n"]   // «из под», «из за» без дефиса
                    prev == "за" && prev2 == "что" -> null                                 // «что за свиньи» — именительный
                    prev == "с" && prev2 in sizeWords -> e["p"]
                    prev in genGov -> e["g"] ?: e["n"]
                    prev in partGov -> e["g"]
                    prev in quantGov -> if (prev2 == "не" && (prev == "столько" || prev == "сколько")) null else e["g"]   // «не столько слов+а, сколько…»
                    prev in massGov -> e["g"]
                    // «которой касались р+уки»: дополнение — «которой», слово за глаголом подлежащее
                    touchVerb.matches(prev) -> if (prev2.startsWith("котор")) null else e["g"]
                    "l" in e && e["l"] != e["g"] -> loc2Pick(prev, prev2, prev3, e, w)      // «в кров+и» / «ана́лиз кр+ови»
                    prev in locPrep && "l" in e -> e["l"]                                  // «в глуш+и» — второй предложный
                    (prev == "в" || prev == "во") && "g" in e && "p" !in e -> null         // «выйти в учителя» — им. мн.
                    // второй предложный («в пыл+и», «в цвет+у») совпадает с глаголом — омографы из homodict после в/на оставляем BERT
                    prev in prepOther -> e["p"] ?: e["g"] ?: if (prev in locPrep && w in d.homodict) null else e["n"]
                    prev in pronouns -> e["v"]
                    // прилагательное в род. ед. («вечного города», «тёплой стены» не берём: «-ой» и у творительного — «вытер рукой глаза»);
                    // «у самого» — ещё и «у него самого»: «у самог+о глаз+а вылезли», только тут «самого» оставляем BERT
                    prev.endsWith("ого") || prev.endsWith("его") || genAdjRe.matches(prev) ->
                        if (prev in notAdjective || prev.startsWith("сам") && prev2 == "у" || prev.startsWith("котор") || participle.any { prev.endsWith(it) }) null else e["g"] ?: e["n"]
                    prev == "все" && w == "дома" -> null   // «не все дома»: идиома, BERT прав в 7 строках корпуса из 9, согласование в 6
                    w in verbPl && "p" in e && verbLike(prev) && prev2 !in neg && prev3 !in neg && nxt !in neg -> e["p"]   // «не успел сказать сл+ова»
                    subjPl -> e["p"]   // «глаза блестели»
                    nxt in quantNext && "g" in e && "p" in e -> e["g"]
                    morph != null && ("g" in e || "p" in e) -> agree(morph, prev, prev2, prev3, prev4, chainHead, w, e)
                    else -> null
                }
                if (pick != null) {
                    // вариант может быть с «ё» (озера → оз+ёра): переписываем слово, сохраняя регистр букв
                    val raw = m.value; var k = 0
                    val out = StringBuilder(pick.length)
                    for (c in pick) if (c == '+') out.append('+') else { out.append(if (raw[k].isUpperCase()) c.uppercaseChar() else c); k++ }
                    sb.replace(m.range.first + offset, m.range.last + 1 + offset, out.toString()); offset += out.length - raw.length
                    if (prev == "все" && pick == e["p"]) vse = true   // «все окна»: слово согласовано с «все» во мн.
                }
            }
            // «пол-лиц+а», «пол-г+орода»: после «пол-» всегда род. ед. (акцентор читает части по отдельности: «п+ол-л+ица»)
            val half = if (e == null && w.startsWith("пол-")) d.gram[w.substring(4)]?.get("g") else null
            if (half != null) {
                val start = m.range.first + offset + 4; val raw = m.value.substring(4); var k = 0
                val out = StringBuilder(half.length)
                for (c in half) if (c == '+') out.append('+') else { out.append(if (raw[k].isUpperCase()) c.uppercaseChar() else c); k++ }
                sb.replace(start, start + raw.length, out.toString()); offset += out.length - raw.length
            }
            if (e == null && w == "самому" && nxt.isNotEmpty()) {
                val caps = samDatCaps.getOrNull(samDatI++) ?: false
                val t = morph?.tags(nxt) ?: 0
                val nounDat = Morph.isNoun(t) && Morph.animate(t) && !Morph.isAdjective(t) && (Morph.nounCases(t, false) + Morph.nounCases(t, true)).contains(Case.DAT)
                if (prev !in samDatPlace && (caps || nounDat)) { sb.insert(m.range.first + offset + 5, '+'); offset++ }   // «самом+у Андрею»
            }
            if (e == null && w == "самого" && nxt.isNotEmpty()) {
                val caps = samCaps.getOrNull(samI++) ?: false
                // и перед одушевлённым существительным в род.: «самог+о мерзавца» (жалоба 14.12.2026); по narusco+СинТагРус без
                // samPlace все «с+амого» перед прилагательным, но место без предлога бывает: «достигли с+амого дна» — потому только одушевлённые
                val t = morph?.tags(nxt) ?: 0
                val nounGen = Morph.isNoun(t) && Morph.animate(t) && !Morph.isAdjective(t) && (Morph.nounCases(t, false) + Morph.nounCases(t, true)).contains(Case.GEN)
                if ((caps || nounGen) && prev !in samPlace) { sb.insert(m.range.first + offset + 5, '+'); offset++ }   // «самог+о Зарецкого»
            }
            if (vse) { sb.insert(prevStart + prevOffset + 2, '+'); offset++ }
            else if (adjacent && prev == "все" && vseYo(w)) {   // «все сильнее» → «вс+ё сильнее»
                val k = prevStart + prevOffset + 2
                sb.replace(k, k + 1, if (sb[k].isUpperCase()) "+Ё" else "+ё"); offset++
            }
            chainHead = if (adjacent && adjPl.matches(w) && adjPl.matches(prev)) chainHead else prev
            prev4 = prev3; prev3 = prev2; prev2 = prev; prev = w; prevStart = m.range.first; prevEnd = m.range.last + 1
        }
        return sb.toString()
    }


    /** Слово со вторым предложным с иным ударением (кр+ови / кров+и): после «в/на/при» — l («в кров+и»), но после глагола
     * движения это вин. мн. («бросилась в дв+ери»); через прилагательное в предл. — l («в чужой кров+и», «в её кров+и»),
     * а без предлога перед таким прилагательным молчим («сосновом лесу» — не знаем, что слева); иначе всегда g
     * («ана́лиз кр+ови»). У слов, совпадающих с глаголом («бреду́»), g нет — без «в/на» молчим. Фразы системного
     * словаря («превратились в т+ени») применяются к тексту раньше и слово с «+» сюда не попадает. */
    private fun loc2Pick(prev: String, prev2: String, prev3: String, e: Map<String, String>, w: String): String? {
        // глагол движения может стоять и через слово: «сунул голову в дв+ери»
        if (prev in locPrep) return if (accVerb.matches(prev2) || accVerb.matches(prev3)) e["g"] else e["l"]
        if (prev == "и" && prev3 in locPrep) return e["l"]   // «в крови и гряз+и»
        val adj = prev in possessive || (if (morph != null && morph.tags(prev) != 0) adjLoc(morph, prev, w) else prev !in pronAdjLike && prpAdj.matches(prev))
        if (!adj) return e["g"]
        if (prev2 in locPrep) return e["l"]
        val adj2 = prev2 in possessive || prpAdj.matches(prev2)
        if (prev3 in locPrep && adj2) return e["l"]
        return if (prev2.isNotEmpty() && !adj2) e["g"] else null   // «у толстой ц+епи»; «толстой цепи» без левого контекста — молчим
    }

    /** Прилагательное согласовано со словом в предл. ед. («густой тени», «самом лесу»), а не в им./вин. мн. («открытые двери»). */
    private fun adjLoc(m: Morph, adj: String, w: String): Boolean {
        val ta = m.tags(adj.replace("+", "")); val tw = m.tags(w)
        if (!Morph.isAdjective(ta) || !Morph.isNoun(tw)) return false
        if (Morph.adjCases(ta, null, true).any { it == Case.NOM || it == Case.ACC }) return false
        return Morph.genders(tw).ifEmpty { Gender.values().toList() }.any { Case.PRE in Morph.adjCases(ta, it, false) }
    }

    /** Прилагательное только в ед. ч. («у дальней стены стояли»): слово за ним — не подлежащее во мн. */
    private fun singularAdj(m: Morph, prev: String): Boolean {
        val t = m.tags(prev.replace("+", ""))
        return Morph.isAdjective(t) && !Morph.isNoun(t) && Morph.adjCases(t, null, true).none { it == Case.NOM || it == Case.ACC }
    }

    private fun agree(m: Morph, prev: String, prev2: String, prev3: String, prev4: String, chainHead: String, w: String, e: Map<String, String>): String? {
        if (prev == "всё") return null   // в таблице «ё» = «е», а «всё» — не «все»
        val tw = m.tags(w)
        if (!Morph.isNoun(tw)) return null
        val ta = m.tags(prev.replace("+", ""))
        if (!Morph.isAdjective(ta) || Morph.isNoun(ta)) {
            // одушевлённое без вин. мн. в таблице (учителя, врача): после существительного — род. ед. («задача уч+ителя»),
            // им. мн. учителя́ после существительного почти не бывает (СинТагРус: 273 против 11, Silero тут ошибается в 18 %)
            // существительное только в им./вин. мн. («маги учителя», «были мастера» — «были» и есть быль) — молчим
            if ("p" !in e) return if (prev != "были" && Morph.isNoun(ta) && !Morph.isAdjective(ta) && Morph.animate(tw) &&
                (Morph.nounCases(ta, false).isNotEmpty() || Morph.nounCases(ta, true).any { it != Case.NOM && it != Case.ACC })) e["g"] else null
            if (prev in genGov || prev in prepOther) return null
            val far = prev2 in genGov || prev2 in prepOther
            val cand = if (far) prev3 else prev2
            // «бревенчатые стены терема»: прилагательное согласовано с соседом во мн. — не наше
            if (!far && Morph.isNoun(ta) && Morph.nounCases(ta, true).any { it == Case.NOM || it == Case.ACC }) return null
            val tc = m.tags(cand)
            // действительное причастие берём только за предлогом: «прослужившие и года», «искавшие души» — дополнение
            val adjPlural = cand != "все" && nomPl.matches(cand) && if (tc == 0) (if (far) participlePl else passivePl).matches(cand) else Morph.isAdjective(tc) && !Morph.isNoun(tc)
            return if (!adjPlural) null else if ((if (far) prev4 else prev3) in count) e["g"] else e["p"]
        }
        if (chainHead in count) return e["g"]
        fun fit(plural: Boolean): Boolean {
            val noun = Morph.nounCases(tw, plural) intersect if (plural) setOf(Case.NOM, Case.ACC) else setOf(Case.GEN)
            val genders: List<Gender?> = if (plural) listOf(null) else Morph.genders(tw).ifEmpty { Gender.values().toList() }
            return genders.any { g -> Morph.adjCases(ta, g, plural).any { it in noun } }
        }
        val sg = fit(false); val pl = fit(true)
        return if (sg && !pl) e["g"] else if (pl && !sg) e["p"] else null
    }

    // ---- homosolver (Silero Stress) ----
    /** Окно контекста вокруг омографа: по 150 символов очищенного текста с каждой стороны. */
    private val window = 300

    /** HomoSolver._clean_text: контекст без лишних символов, с одной заглавной в начале и точкой в конце. */
    private fun cleanText(text: String, isStart: Boolean): String {
        if (text.isEmpty()) return ""
        var t = reExtra.replace(text, "")
        t = reSpaces.replace(t, " ")
        t = reDoubleDash.replace(t, " - ")
        t = reRepeatPunct.replace(t, "$1"); t = reRepeatComma.replace(t, ",")
        t = reSpaceBeforePunct.replace(t, "$1")
        t = reRepeatPunct.replace(t, "$1"); t = reRepeatComma.replace(t, ",")
        t = rePunctAddSpace.replace(t, "$1 ")
        t = reSpaces.replace(t, " ").trim()
        if (isStart) {
            t = t.trimStart(' ', '.', ',', '!', '?', '-')
            if (t.isNotEmpty()) t = t[0].uppercase() + t.substring(1).lowercase()
        } else {
            if (t.isNotEmpty()) t = t[0] + t.substring(1).lowercase()
            if (t.isNotEmpty() && t.last() !in ".!?") t += "."
        }
        return t
    }

    /** Regex фраз слова, как в HomoSolver._load_phrases_dict: группа на вариант, внутри фразы через «|»,
     * слово в них обёрнуто в [HOMO] … [/HOMO]. Группы нумерованные (Java не даёт кириллицу в именах),
     * номер группы → вариант. Компилируется при первом омографе этого слова и хранится у данных: Stress на каждый запрос новый. */
    internal class Phrases(val re: Regex, val variants: List<String>)
    private fun phrases(word: String): Phrases? {
        val list = d.phrases[word] ?: return null
        return d.phraseRes[word] ?: run {
            val variants = ArrayList<String>()
            val byVariant = LinkedHashMap<String, ArrayList<String>>()
            for ((phrase, v) in list) byVariant.getOrPut(v) { ArrayList() } += phrase
            val body = byVariant.entries.joinToString("|") { (v, ps) ->
                variants += v
                val alts = ps.joinToString("|") { Regex.escape(it.replace(word, "[HOMO] $word [/HOMO]").trim()) }
                "((?<![а-яА-ЯёЁ\\-])(?:$alts)(?![а-яА-ЯёЁ\\-]))"
            }
            Phrases(Regex(body, RegexOption.IGNORE_CASE), variants).also { d.phraseRes[word] = it }
        }
    }

    /** Омограф в предложении: marked — контекст с [HOMO]-маркерами для BERT, pred — вариант по фразам
     * (null — решает BERT). */
    class Hit(val start: Int, val end: Int, val word: String, var pred: String?, val marked: String)

    /** HomoSolver._find_and_tag_homos + фразы: слова из homodict или из списка фраз; слово только из
     * фраз без совпадения фразы пропускается. */
    internal fun tagHomos(sentence: String): List<Hit> {
        val hits = ArrayList<Hit>()
        for (m in homoWordRe.findAll(sentence)) {
            val w = m.value.lowercase()
            val inDict = w in d.homodict; val ph = phrases(w)
            if (!inDict && ph == null) continue
            val startText = cleanText(sentence.substring(0, m.range.first), true).takeLast(window / 2)
            val endText = cleanText(sentence.substring(m.range.last + 1), false).take(window / 2)
            val marked = "$startText [HOMO] $w [/HOMO] $endText".trim()
            // сначала фразы, при промахе — BERT (только для слов из homodict)
            var pred: String? = null
            if (ph != null) ph.re.find(marked)?.let { mm -> pred = ph.variants[mm.groups.indices.drop(1).first { mm.groups[it] != null } - 1] }
            if (pred == null && !inDict) continue
            hits += Hit(m.range.first, m.range.last + 1, m.value, pred, marked)
        }
        return hits
    }

    private fun homographPass(sentence: String): String {
        val hits = tagHomos(sentence)
        if (hits.isEmpty()) return sentence
        val neural = hits.filter { it.pred == null }
        if (heard != null) for (h in hits) heard.invoke(sentence, h.start, if (h.pred == null) By.NEURAL else By.RULE, "")
        if (neural.isNotEmpty()) {
            val ids = neural.map { tok.encode(it.marked) }
            val starts = LongArray(neural.size) { ids[it].indexOf(d.bertHomoStart.toLong()).toLong() }
            val ends = LongArray(neural.size) { ids[it].indexOf(d.bertHomoEnd.toLong()).toLong() }
            val probs = models.homo(ids, starts, ends)
            // torch.round: half-to-even, ровно 0.5 округляется в 0.
            for ((i, h) in neural.withIndex()) {
                h.pred = d.homodict.getValue(h.word.lowercase()).sorted()[if (probs[i] > 0.5f) 1 else 0]
            }
        }
        val sb = StringBuilder(sentence)
        var offset = 0
        for (h in hits) {
            var variant = h.pred!!
            val stressIdx = variant.indexOf('+')
            variant = variant.replace("+", "")
            variant = variant.mapIndexed { k, c -> if (k < h.word.length && h.word[k].isLowerCase()) c.lowercaseChar() else if (k < h.word.length) c.uppercaseChar() else c }.joinToString("")
            // stress_single_vowel=True, put_stress=True в Python — ударение ставится всегда
            variant = variant.substring(0, stressIdx) + "+" + variant.substring(stressIdx)
            sb.replace(h.start + offset, h.end + offset, variant)
            offset += variant.length - (h.end - h.start)
        }
        return sb.toString()
    }

    // ---- accentor ----
    private class Positions(val stress: List<Int>, val yo: List<Int>, val numVowels: Int, val firstVowel: Int)

    private fun positions(word: String, stressedVowelIds: List<Int>, yoVowelIds: List<Int>): Positions {
        val vowelIds = word.indices.filter { word[it] in vowels }
        val yeIds = word.indices.filter { word[it] == 'е' }
        val stress = stressedVowelIds.filter { it < vowelIds.size && vowelIds.isNotEmpty() }.map { vowelIds[it] }
        val yo = yoVowelIds.filter { it > 0 && it - 1 < yeIds.size && yeIds.isNotEmpty() }.map { yeIds[it - 1] }
        return Positions(stress, yo, vowelIds.size, vowelIds.firstOrNull() ?: -1)
    }

    /** Безударные приставки перед дефисом: «в+о-п+ервых» модель тянет «воо…» (о 8 кадров + дефис 7 почти тишины
     * против 5 у «во-п+ервых»), у Silero Stress так же. «кто-нибудь», «кое-как» ударение на первой части держат. */
    private val hyphenPrefix = setOf("во", "по", "из")

    fun forModel(accented: String): String {
        var s = if (own == null && rules.on("prefix_space")) prefixHyphenRe.replace(accented, "$1 ") else accented
        // «Пиноккио», «Никки»: двойное «кк» модель читает как «пк»; в русском оно и так звучит одним [к] (хоккей, аккорд)
        // «Карпаччо», «Фибоначчи»: «чч» модель тянет сплошным шипением без смычки, слышно долгое «щ»; «тч» она читает со смычкой,
        // и это тот же звук [ч:] («лётчик»), длина та же (замер по пяти голосам, 17.12.2026)
        if (own == null && rules.on("double_k")) s = s.replace("кк", "к").replace("Кк", "К").replace(doubleChRe, "тч")
        // «п+отом» модель читает «п+атом», как наречие; с «ъ» верно. В своём словаре он уже есть, а замену человек пишет без него (30.12.2026)
        if (own == null) s = sweatRe.replace(s, "$0ъ")
        return s
    }

    /** Последняя гласная входа модели всегда тянется (13 кадров) и без знака в конце перетягивает ударение:
     * «страд+ала» звучит «страдал+а», с точкой — верно. Перед точкой наоборот: ударная последняя гласная
     * («востр+о.») глохнет и падает по высоте, громче звучит предударная — слышно «в+остро» (v5_5_ru, все голоса).
     * end_dot: кусок без знака в конце — точка (second = true: ей кадр длины, чтобы не добавлять тишины);
     * end_oxy: точку после слова с ударением на последний слог снимаем. Такому слову точку и не добавляем. */
    fun modelEnd(accented: String): Pair<String, Boolean> {
        val t = accented.trimEnd()
        if (t.isEmpty()) return accented to false
        val oxy = oxytoneEndRe.containsMatchIn(t.removeSuffix("."))
        if (t.last().isLetter()) return if (rules.on("end_dot") && !oxy) "$t." to true else accented to false
        if (rules.on("end_oxy") && oxy && t.endsWith(".") && !t.endsWith("..")) return t.dropLast(1) to false
        return accented to false
    }
    fun stretchShort(accented: String) =
        if (rules.on("short_word")) smiEndRe.replace(vowelOnlyRe.replace(shortWordRe.replace(accented, "$1$2$2"), "$1$2$2"), "$1$2$2") else accented
    /** Голос aidar, кусок начинается со слова «я» («+Я пошёл домой.»): модель тянет «+» до 14 кадров, в них тихое «я»
     * с провалом громкости — слышно «я-я». С тире перед куском «+» 4–5 кадров, начало мягкое, остальное ±1–4 кадра
     * (10.10.2026; symb_durs тут не годится — делает из кадров тишину, «я» начинается с обрыва). */
    fun yaOnset(spoken: String) = noLeadDash(spoken).let { if (yaStartRe.containsMatchIn(it)) "– $it" else it }
    /** Начало куска для голоса с основой [base] (Speaker.base). kseniya двоит «я» так же, как aidar: «Я, признаться» и еще 10 фраз из 13
     * с провалом громкости внутри «я», с тире 3 (28.12.2026, подтверждено на слух). eugene двоит только «я» перед знаком. С запятой: 9 из 13, с тире 0, а без запятой 0 из 12
     * и так (жалоба и слух 28.12.2026). То же с «Я?», «Я!», «Я…» (жалоба 29.12.2026): «й» держится 11-13 кадров вместо 6, слышно «ии-я». У baya и xenia «я» на слух чистое. */
    fun onset(spoken: String, base: String) = when (base) {
        "aidar" -> yaOnset(spoken)
        "kseniya" -> yaOnset(spoken).let { if (it.startsWith('–')) it else clusterOnset(it) }
        "eugene" -> clusterOnset(spoken).let { if (yaSignRe.containsMatchIn(it)) "– $it" else it }
        else -> spoken
    }
    /** Конец куска для голоса с основой [base]. eugene глотал «её» последним словом («позвала бы её!»): с «+» на «ё» 2-3 кадра и тишина, без «+» 9-10,
     * распознавание слышит 9 из 9 против 6. У других голосов, у «моё», «неё» и у «Её!» отдельной фразой без «+» хуже, их не трогаем. Предлог из одной согласной перед обрывом
     * («потянулись к…») он тоже глотает: буква 2 кадра, у baya 8. Сдвоенную слышно чаще (жалоба и слух 29.12.2026). У kseniya сдвоенная «к»
     * звучит дважды, забраковано на слух. */
    fun ending(spoken: String, base: String) =
        if (base == "eugene") herEndRe.replace(lonePrepRe.replace(spoken, "$1$1"), "$1$2") else spoken
    /** Тире посреди фразы («не я – они») модель предвидит и комкает последний слог перед ним: «+я» 3–5 кадров против 6–10
     * без тире, на слух «не – они» (жалоба 21.12.2026; v5_5, пауза тире 150 мс: aidar 7/10, kseniya 5/8, eugene 4/6).
     * Запятая вместо тире у kseniya и eugene комкает так же. Лечится темпом слога (durs_rate) — [rates] по индексам seq,
     * seq = sos + spoken + eos; согласную после гласной не тянем («он» — «н» и так 8–10). Тире после знака не трогаем:
     * там пауза знака, слог не сжат. Слову из двух и больше букв — множитель DASH_HOLD сразу; голосу xenia не нужно
     * (у неё «я» перед тире 19 кадров, с правкой 32), [voice] — Speaker.base.
     * Слову из одной гласной («я», «и») темп не помогает, ему — [dashGlue]. ponytail: множитель подобран по кадрам и на слух. */
    private val DASH_HOLD = 0.6f
    fun dashHold(spoken: String, rates: FloatArray, voice: String) {
        if (voice == "xenia") return
        for ((p, c) in spoken.withIndex()) {
            if (c != '–' && c != '—') continue
            var e = p - 1
            while (e >= 0 && spoken[e] == ' ') e--
            if (e < 0 || !spoken[e].isLetter()) continue
            var v = e
            while (v >= 0 && spoken[v].isLetter() && spoken[v].lowercaseChar() !in vowels) v--
            if (v < 0 || !spoken[v].isLetter()) continue
            val start = if (v > 0 && spoken[v - 1] == '+') v - 1 else v
            if (v + 1 >= rates.size) continue
            for (i in start..v) rates[i + 1] *= DASH_HOLD
        }
    }

    /** Слово из одной гласной перед тире: «Я – говорит» → «Я- – говорит». Перед « –» модель отдаёт гласной 1–7 кадров, а в начале
     * фразы почти всё забирает знак ударения («+» 23, «я» 1), и слово то пропадало, то при растягивании темпом звучало «яяя»
     * на 1–3,5 с (жалоба 25.12.2026). С дефисом вплотную (подсказал пользователь) она сама даёт 5–16; по GigaAM слово слышно
     * в 54 фразах из 55 (11 фраз × 5 голосов v5_5). Тире остаётся: пауза на самом дефисе тянет хвост гласной и рвёт его, слышно
     * хлопок (у aidar −25 дБ против −41). */
    fun dashGlue(accented: String) = dashOneRe.replace(accented, "$1- $2")

    /** Паузы знаков: индекс seq (место в [text], который уходит модели, + 1) → кадры из [frames].
     * Первый символ сегмента мимо: тире перед репликой («— Привет»), пауза там — тишина до слов.
     * Тире после знака («, —», «! —») — авторская ремарка, паузу уже дал сам знак; дефис от [dashGlue] паузы не даёт. */
    fun signPauses(text: String, frames: Map<Char, Long>): Map<Long, Long> {
        val out = HashMap<Long, Long>()
        for (i in 1 until text.length) {
            val fr = frames[text[i]] ?: continue
            if (text[i] in "–—" && text.substring(0, i).trimEnd().lastOrNull()?.let { it != '-' && it in Marks.PUNCT } == true) continue
            out[(i + 1).toLong()] = fr
        }
        return out
    }

    /** «СКС и сетей» → «эскаэсы сетей» (жалоба 21.12.2026): «с» + «и» на стыке слов звучит как [сы], у baya и eugene «и»
     * пропадает совсем. Растягивать «и» бесполезно — длиннее «ы». Пробел между буквой «эс» и «и» — 10 кадров тишины
     * (symb_durs, индекс seq = индекс в spoken + 1). По GigaAM на СКС/ЛВС/РФ/СССР × 5 голосов «и» слышно в 18 из 20 против 17,
     * запятая 19, но на слух пользователя лучше тишина. После «РФ», «СССР», «МВД» «и» слышно и так — их не трогаем. */
    fun abbrevGap(spoken: String): Map<Long, Long> =
        esIRe.findAll(spoken).associate { (it.range.first + 1 + it.value.indexOf(' ')).toLong() to ABBREV_GAP }
    private val ABBREV_GAP = 10L

    /** Голоса kseniya и eugene, кусок начинается с двух согласных («Страх», «Спасибо», «Что», «Штора») или с предлога
     * перед согласной («С тех пор», «С помощью», «К тому же»): модель даёт sos 1 кадр и первой согласной 1–3, «с»/«ч»/«к»
     * не слышно. С тире перед куском 4–5 кадров до согласной и 5–7 на неё, как у baya без тире. У xenia и baya тире
     * добавляет паузу 150–280 мс, им не нужно (19.10.2026). */
    fun clusterOnset(spoken: String) = noLeadDash(spoken).let { if (clusterStartRe.containsMatchIn(it)) "– $it" else it }
    /** Тире реплики («– Да.», «– Эй!») у kseniya, eugene и aidar сжимает первый звук: «эй» 140–210 мс и на 3–6 дБ тише,
     * чем без тире, в «да»/«нет» согласная 2–4 кадра вместо 6–10. Снимаем, начало с двух согласных и «я» его вернут (20.10.2026). */
    private fun noLeadDash(spoken: String) = spoken.replace(leadDashRe, "")

    /** Слова, где «+е» из фразы значит «е», а акцентор вписал бы «ё»: «суета су+ет», «я съ+ем», «М+ел Гибсон», «ст+ек».
     * Общее правило «не ставить ё в слово с +» нельзя: системные фразы пишут «ещ+е», «сч+ета», «пад+еж» и ждут «ё» от
     * акцентора (прогон 2762 фраз, 13.11.2026). */
    private val plusE = setOf("сует", "съем", "мел", "стек",
        // ё-омографы из жалоб 14.12.2026: «Н+ебо!» без контекста акцентор делал «нёбо», «более соверш+енная» — «совершённая»,
        // «из ноздр+ей» — «ноздрёй», «не см+ел» — «смёл»; «+» им ставят фразы и правила системного словаря
        "небо", "ноздрей", "смел", "клешней", "ступней", "простыней", "соплей") + listOf("ый", "ая", "ое", "ой", "ым", "ую", "ых", "ые", "ыми", "ого", "ому", "ом", "ою").map { "совершенн$it" }

    private fun tokenize(sentence: String): Triple<List<String>, List<String>, List<Boolean>> {
        val tokens = ArrayList<String>(); val inputs = ArrayList<String>(); val mask = ArrayList<Boolean>()
        for (word in splitKeep(sentence)) {
            val parts = word.split("-")
            val cur: List<String>; val curMask: List<Boolean>
            if (parts.size == 1) { cur = parts; curMask = listOf(true) }
            else {
                cur = parts.dropLast(1).map { "$it-" } + parts.last()
                curMask = parts.dropLast(1).map { it.lowercase() !in hyphenPrefix } + (parts.last() != "то")
            }
            val curInputs = cur.map { nonCyr.replace(it.lowercase(), "") }
            tokens += cur; inputs += curInputs
            mask += curInputs.zip(curMask).map { (x, m) -> x.isNotEmpty() && m }
        }
        return Triple(tokens, inputs, mask)
    }

    /** re.split с захватывающей группой: слова и разделители по очереди. */
    private fun splitKeep(s: String): List<String> {
        val out = ArrayList<String>(); var last = 0
        for (m in splitRe.findAll(s)) { out += s.substring(last, m.range.first); out += m.value; last = m.range.last + 1 }
        out += s.substring(last)
        return out
    }

    private fun accentuateException(clean: String, raw: String, haveStress: Boolean): String {
        val exc = d.exceptions.getValue(clean); val excStress = exc[0]; val excYo = exc[1]
        if (haveStress) {
            val userPos = raw.indices.filter { raw[it] == '+' }
            var w = raw.replace("+", "")
            if (excYo != -1 && (excYo + 1) in userPos) w = w.substring(0, excYo) + (if (w[excYo].isLowerCase()) 'ё' else 'Ё') + w.substring(excYo + 1)
            for (p in userPos) w = w.substring(0, p) + "+" + w.substring(p)
            return w
        }
        var w = raw
        if (excYo != -1) w = w.substring(0, excYo) + (if (w[excYo].isLowerCase()) 'ё' else 'Ё') + w.substring(excYo + 1)
        return w.substring(0, excStress) + "+" + w.substring(excStress)
    }

    private fun yoPrefix(w: String) = yoPrefixRe.matchEntire(w)?.takeIf { it.groupValues[2].length >= 4 }

    private fun accentorPass(sentence: String): String {
        val (raw, clean, mask) = tokenize(sentence)
        val batch = clean.filterIndexed { i, _ -> mask[i] }.map { w -> numPrefixRe.matchEntire(w)?.let { "двух" + it.groupValues[2] } ?: yoPrefix(w)?.let { w.replace('ё', 'е') } ?: w }
        val (stressProbs, yoProbs) = if (batch.isEmpty()) Pair(emptyArray(), emptyArray()) else models.accentor(batch)
        trace?.let { t -> for ((k, w) in batch.withIndex()) t += "  $w: " + stressProbs[k].take(w.count { it in vowels }.coerceAtLeast(1)).joinToString(" ") { "%.2f".format(it) } }
        val out = StringBuilder()
        var bi = 0; var at = 0
        for (i in raw.indices) {
            var rawWord = raw[i]; val cleanWord = clean[i]; val from = at; at += rawWord.length
            if (!mask[i]) { out.append(rawWord); continue }
            fun by(b: By) { if (heard != null && '+' !in raw[i]) heard.invoke(sentence, from, b, "") }
            val sp = stressProbs[bi]; val yp = yoProbs[bi]; bi++
            // бесспорная «ё» по словарю раньше модели: «ежик» → «ёжик», ударение на «ё» поставит ветка haveYo ниже;
            // слово из пользовательского словаря не трогаем, иначе он его не найдёт (как и setYo)
            if (rules.on("yo") && !rules.on("yo_text") && yo != null && '+' !in rawWord && 'ё' !in rawWord && 'Ё' !in rawWord && cleanWord !in userDict)
                yo.restore(rawWord.trimEnd('-'))?.let { rawWord = it + rawWord.substring(rawWord.trimEnd('-').length) }
            val lower = rawWord.lowercase()
            val haveStress = '+' in lower; val haveYo = 'ё' in lower
            if (haveStress && haveYo) { out.append(rawWord); continue }
            val num = if (!haveStress && cleanWord !in d.exceptions) numPrefixRe.matchEntire(lower) else null
            if (num != null) {
                val pl = num.groupValues[1].length; val rest = num.groupValues[2]
                val v = rest.indices.filter { rest[it] in vowels }
                val pred = (sp.indices.maxByOrNull { sp[it] } ?: 0) - 1   // гласные «двух…» без «у»
                val k = if ('ё' in rest) pl + rest.indexOf('ё') else if (pred in v.indices && sp[pred + 1] > 0.5f) pl + v[pred] else -1
                if (k >= 0) { by(if ('ё' in rest) By.RULE else By.NEURAL); out.append(rawWord.substring(0, k) + "+" + rawWord.substring(k)); continue }
            }
            val yoPre = if (!haveStress && haveYo) yoPrefix(lower) else null
            if (yoPre != null) {
                val pl = yoPre.groupValues[1].length; val rest = yoPre.groupValues[2]
                val v = lower.indices.filter { lower[it] in vowels }
                val best = v.indices.filter { it < sp.size && v[it] >= pl }.maxByOrNull { sp[it] }
                val k = if ('ё' in rest) pl + rest.indexOf('ё') else best?.let { v[it] } ?: -1
                if (k >= 0) { by(if ('ё' in rest) By.RULE else By.NEURAL); out.append(rawWord.substring(0, k) + "+" + rawWord.substring(k)); continue }
            }
            if (!haveStress && haveYo) {
                if (heard != null) by(if (raw[i].contains('ё', true)) By.RULE else By.WORDS)   // "ё" стояла в тексте или пришла из словаря "ё"
                val yoPos = lower.indices.filter { lower[it] == 'ё' }
                for ((k, p) in yoPos.withIndex()) rawWord = rawWord.substring(0, p + k) + "+" + rawWord.substring(p + k)
                out.append(rawWord); continue
            }
            // исключение с «ё» при yo_text — мимо: его ударение стоит на месте «ё», а автор написал «е» («осел» не «ос+ел»)
            if (cleanWord in d.exceptions && !(rules.on("yo_text") && d.exceptions.getValue(cleanWord)[1] != -1)) { by(By.WORDS); out.append(accentuateException(cleanWord, rawWord, haveStress)); continue }
            val stressPred = sp.indices.maxByOrNull { sp[it] } ?: 0
            var stressedVowelIds = listOf(stressPred)
            val passedStress = sp[stressPred] > 0.5f
            var setStress = passedStress && !haveStress
            val yoPred = yp.indices.maxByOrNull { yp[it] } ?: 0
            val yoVowelIds = listOf(yoPred)
            // акцентор без второго выхода (пак bel/ukr) отдаёт пустые строки «ё»
            val setYo = yp.isNotEmpty() && yp[yoPred] > 0.5f && cleanWord !in userDict && !rules.on("yo_text") &&   // «бытие быти+е» в словаре: модель не ставит «ё», иначе словарь слово не найдёт
                !(haveStress && cleanWord in plusE)
            // номер гласной перед каждым «+» с начала слова; кусок после последнего «+» не ударение — иначе «сует+е»
            // давало [2, 1], и «ё» акцентора на гласной 1 вписывалась: «суёт+е» (жалоба 28.10.2026)
            if (haveStress) stressedVowelIds = lower.split("+").dropLast(1).map { part -> part.count { it in vowels } }.runningReduce(Int::plus)
            val pos = positions(lower, stressedVowelIds, yoVowelIds)
            by(if (pos.numVowels > 1) By.NEURAL else By.RULE)   // одна гласная - выбирать не из чего
            if (pos.numVowels == 0) { out.append(rawWord); continue }
            for (yoPos in pos.yo) if (yoPos in pos.stress && setYo && lower[yoPos] == 'е')
                rawWord = rawWord.substring(0, yoPos) + (if (rawWord[yoPos].isLowerCase()) 'ё' else 'Ё') + rawWord.substring(yoPos + 1)
            var stressPositions = pos.stress
            if (pos.numVowels == 1) { stressPositions = listOf(pos.firstVowel); setStress = true }
            if (!haveStress && setStress) for ((k, p) in stressPositions.withIndex())
                rawWord = rawWord.substring(0, p + k) + "+" + rawWord.substring(p + k)
            out.append(rawWord)
        }
        return out.toString()
    }


    private fun userDictPass(sentence: String, original: String, preset: Set<String>): String {
        if (userDict.isEmpty()) return sentence
        // ключ — слово из исходного текста: проходы выше могли поставить «ё» («узна+ёт» из homodict, «бёдра» из gram-таблицы),
        // и «узнает» из словаря не нашлось бы; авторское «ё» в тексте так и остаётся другим словом
        val src = wordRe.findAll(original).map { it.value.replace("+", "").lowercase() }.toList()
        fun key(i: Int, orig: String) = src.getOrNull(i)?.takeIf { it.replace('ё', 'е') == orig.lowercase().replace('ё', 'е') } ?: orig.lowercase()
        // регистр по исходному слову; первый «+» в каждой части через дефис («адд+ис-аб+еба»), лишние внутри части — прочь
        fun cased(orig: String, value: String): String {
            val sb = StringBuilder(value.length)
            var k = 0; var placed = false
            for (c in value) {
                if (c == '+') { if (!placed) sb.append('+'); placed = true; continue }
                if (c == '-') placed = false
                sb.append(if (k < orig.length && orig[k].isLowerCase()) c.lowercaseChar() else if (k < orig.length) c.uppercaseChar() else c)
                k++
            }
            return sb.toString()
        }
        var i = 0   // номер слова без дефисов, как в src
        return dictWordRe.replace(sentence) { m ->
            val parts = m.value.split('-'); val at = i; i += parts.size
            val bare = parts.map { it.replace("+", "") }
            fun find(key: String, k: Int) = userDict[key]?.also { heard?.invoke(sentence, m.range.first + parts.take(k).sumOf { p -> p.length + 1 }, By.DICT, key) }
            if (parts.size > 1 && parts.none { it.lowercase() in preset })
                find(bare.indices.joinToString("-") { key(at + it, bare[it]) }, 0)?.let { return@replace cased(bare.joinToString("-"), it) }
            parts.indices.joinToString("-") { k ->
                if (parts[k].lowercase() in preset) parts[k] else find(key(at + k, bare[k]), k)?.let { cased(bare[k], it) } ?: parts[k]
            }
        }
    }

    /** Одни на все запросы: Stress заводится на каждый, а сборка этих выражений - десятки миллисекунд до первого звука. */
    private companion object {
        private val homoWordRe = Regex("(?=.*[а-яё])[а-яё+]+", RegexOption.IGNORE_CASE)
        // JVM \s матчит только ASCII-пробелы; Python \s матчит любой Unicode-пробел (NBSP и т.п.),
        // поэтому класс явно расширен \p{Zs} и прочими Unicode-разделителями.
        // кавычки тоже разделители: у Silero «слово с кавычкой — один токен, и «ё» встаёт не на ту букву («+ёерного»)
        private val splitRe = Regex("([\\s\\p{Zs}\\u0085\\u2028\\u2029\\u001C-\\u001F.,!?;:<>=()/\\\\«»„“”\"'‘’‹›]+)")
        private val nonCyr = Regex("[^А-Яа-яёЁ]")
        private val wordRe = Regex("[а-яё+]+", RegexOption.IGNORE_CASE)
        private val kaRe = Regex("([\\p{L}+]+)-к\\+а(?![\\p{L}+-])", RegexOption.IGNORE_CASE)
        /** «-ка» строчными за кириллическим словом в исходном тексте: «Т-34-ка», «Ли-Ка», «7-ка», «№ 301-КГ» — не частица. */
        private val kaSourceRe = Regex("([а-яё]+)-ка(?![\\p{L}\\d+-])", RegexOption.IGNORE_CASE)
        /** Растяжка «Ка-а-амил» → «Кааамил» (правило stretch): такого слова нет ни в словарях, ни у модели, ударение уходит
         * куда попало (жалоба 14.12.2026). Серию из трёх и больше одинаковых гласных схлопываем до одной, слово получает
         * ударение как обычное («Кам+ил»), потом серию возвращаем: «Кааам+ил», «н+еееет». Две подряд не трогаем: «кооператив». */
        private val runRe = Regex("([аоуыэиеяёю])\\1{2,}", RegexOption.IGNORE_CASE)
        /** Фамилия-омограф с заглавной не в начале предложения: «Иван Волков» — «в+олков», а не род. мн. «волк+ов» из exceptions
         * (жалоба 15.10.2026; косвенные «Волкова», «Волкову» и так верно). Регистр — из source: нормализатор его опускает;
         * вхождения сопоставляются по порядку, не сошлось число — молчим. В начале предложения и реплики («Волков не было»)
         * заглавная ничего не говорит — тоже молчим. Только слова, где род. мн. и фамилия расходятся ударением. */
        private val surnames = mapOf("волков" to "в+олков", "рогов" to "р+огов", "жуков" to "ж+уков", "котов" to "к+отов",
            "носов" to "н+осов", "зубов" to "з+убов", "сомов" to "с+омов")
        private val surnameRe = Regex("(?<![\\p{L}+-])(${surnames.keys.joinToString("|")})(?![\\p{L}+-])", RegexOption.IGNORE_CASE)
        private val sentStartRe = Regex("(?:^|[.!?…])[\\s«»\"„“”'(—–-]*$")
        private val sentEnd = Regex("[.!?…]")
        /** Слово из [verbPl] перед глаголом во мн. ч. — подлежащее: «глаза блестели», «Глаза выглядели» (BERT в начале фразы
         * берёт род. ед.). Не после «не», не после «два/оба» в трёх словах («две костлявые р+уки обняли» — счётная форма) и не
         * после существительного («створки окн+а распахнулись», «у края л+еса вели»). По narusco+Викисловарю+HomographEval 62:2. */
        private val verbPlEnd = Regex("[а-яё]+(ут|ют|ат|ят|ли)(ся|сь)?")
        private val obliqueEnd = Regex("[а-яё]+(ых|их|ого|его|ой|ей|ом|ем|ами|ями|ах|ях|ам|ям|ою|ею|ую|ов|ев)(ся)?")
        /** «коснись жел+еза», «коснусь кр+ая»: «коснуться/касаться» управляют только родительным. */
        private val touchVerb = Regex("(при)?(косн|каса)[а-яё]*")
        private val gramWordRe = Regex("[а-яё+-]+", RegexOption.IGNORE_CASE)
        /** Прилагательное во мн. ч.: цепочка таких перед словом («две короткие толстые ноги») не заслоняет числительное. */
        private val adjPl = Regex("[а-яё]+(ые|ие|ых|их)")
        private val nomPl = Regex("[а-яё]+(ые|ие)")
        /** Причастие во мн. ч. — их нет в таблице морфологии: «почерневшие», «поросшие», «стоящие», «покрытые», «сложенные», «видимые». */
        private val participlePl = Regex("[а-яё]+((вш|ш|щ)ие|(нн|т|м)ые)")
        private val passivePl = Regex("[а-яё]+(нн|т|м)ые")
        /** Прилагательные, управляющие родительным: «лишённые душ+и», «полные вод+ы» (по корпусу 25 из 25). */
        private val genAdjRe = Regex("(лишённ|лишенн|полн)(ый|ая|ое|ые|ого|ой|ых|ым|ыми|ую|ому|ом)")
        /** Фазовые глаголы и «буду»: инфинитив после них только несов. вида («начал обполз+ать», не «обп+олзать»). */
        private val phaseRe = Regex("нач(ал[аио]?|ать|ав|ина[а-яё]+|н[а-яё]+)|ста(л[аио]?|ть|в|н(у|ем|ет|ут|ешь|ете|ь|ьте))|продолж[а-яё]+|" +
            "перест(ал[аио]?|ать|ав|ан[а-яё]+)|прекра[тщ][а-яё]+|конч(ил[аи]?|ать|ай|айте)|" +
            "брос(ил[аи]?|ить|ь|ьте|ив)|приня(лся|лась|лись|ться)|прим(ется|усь|емся|утся)|буд(у|ешь|ет|ем|ете|ут)")
        private val samNameRe = Regex("самого\\s+(\\p{L})", RegexOption.IGNORE_CASE)
        /** «самому» — «сам», когда дальше имя с заглавной или одушевлённое существительное в дат. («самом+у Андрею», «самом+у императору»;
         * BERT: «с+амому»). По narusco+СинТагРус 132:25, весь «с+амому» — перед прилагательным («самому большому») или после
         * «к/по/тому/этому/же» («к с+амому краю», «тому самому Герострату») (жалоба 14.12.2026). */
        private val samDatRe = Regex("самому\\s+(\\p{L})", RegexOption.IGNORE_CASE)
        /** «высокие стены» → мн., «высокой стены» → род. ед., «эти руки» → мн.: прилагательное (не существительное
         * одновременно — «больной») согласуется со словом в клетке род. ед. (вариант g) или им./вин. мн. (p), но не в
         * обеих; в обеих или ни в одной («вся округа» — им. ед. другой леммы) — молчим.
         * Через слово или предложную группу («покрытые пылью доски», «почерневшие от времени доски», «мокрые от дождя
         * стены») прилагательное или причастие на «-ые/-ие» даёт мн.: BERT рядом с причастием прав, а через слово путает.
         * Причастий в таблице нет — узнаём по суффиксу; рядом с ним молчим («искавшие души» — дополнение). По корпусу
         * GramPassCorpusTest ~100 сработок без споров, «две поросшие лесом горы» — род. ед. по числительному. */
        /** Глаголы движения и превращения: после них «в двери», «в тени» — вин. мн., не второй предложный. */
        private val accVerb = Regex("(преврат|превращ|брос|попа[лдсв]|сун|стуч|стукн|закова|заков|ломи|влет|вбе[жг]|ворв|кинул|швыр|толкн|во(шёл|шел|шла|шли|йти|йд)|заман|улов|пойма|разворач|вгляд|загляд)[а-яё]*")
        /** Прилагательное или причастие в предл. ед. по окончанию — для слов, которых нет в таблице морфологии («потрясённом»). */
        private val prpAdj = Regex("[а-яё]+(ом|ем|ой|ей)(ся)?(-то)?")
        private val reExtra = Regex("[^a-zA-Zа-яА-ЯёЁ0-9\\s\\p{Z}.!?,\\-]")
        private val reSpaces = Regex("[\\s\\p{Z}]+")
        private val reDoubleDash = Regex("-{2,}")
        private val reRepeatPunct = Regex("([.!?])\\1+")
        private val reRepeatComma = Regex(",{2,}")
        private val reSpaceBeforePunct = Regex("[\\s\\p{Z}]+([.,!?])")
        private val rePunctAddSpace = Regex("([.,!?])(?=[^\\s\\p{Z}])")
        /** Дефис после такой приставки модель растягивает в паузу («из-п+од», «по-друг+ому» на слух хуже, чем через пробел).
         * Подменяем только в символах для модели: длина та же, accented с дефисом остаётся для tokens/align/подсветки.
         * Только русский путь: у слоя со своими ударениями ключа нет ([BeLayer.unsupported]), «по-русски» в белорусском
         * тексте идёт как есть. «в-третьих», «в-четвёртых» — так же (жалоба 14.12.2026). */
        private val prefixHyphenRe = Regex("(?<![а-яё+])(во|по|из|в)-(?=[а-яё])", RegexOption.IGNORE_CASE)
        private val sweatRe = Regex("(?<![\\p{L}+])п\\+отом(?![\\p{L}+])", RegexOption.IGNORE_CASE)
        private val doubleChRe = Regex("(?<=[аеёиоуыэюя])чч(?!ч)", RegexOption.IGNORE_CASE)
        /** Последнее слово: есть гласная до ударной, после ударной — только согласные. «і» — белорусская и украинская гласная
         * («дар+огі» не ударное на конце), «є», «ї» — украинские («зн+ає»); в русском тексте их нет. */
        private val oxytoneEndRe = Regex("[аеёиоуыэюяієї]\\S*\\+[аеёиоуыэюяієї][^\\sаеёиоуыэюяієї]*$", RegexOption.IGNORE_CASE)
        /** Кусок из одного слова в 2–3 буквы с единственной гласной на конце («— Да.», «Кто?», «Всё.»): последней букве куска
         * модель всегда даёт 13 кадров (162 мс, symb_durs и durs_rate не действуют), при ускорении от «да» остаётся «д'».
         * Сдвоенная гласная — 255–330 мс, на слух лучше (30.09.2026). После ёфикации, длину меняет: tokens/подсветка — по accented. */
        // Числа («2.», «Глава… 3») — нет: в ряду цифр и глав удвоенное «дваа» тянется (жалоба 26.12.2026).
        // «ў» и «і» — белорусские («ўсё», «ці»), «ґ», «є», «ї» — украинские («ґ+е» — имя буквы); в русском тексте их нет
        private val shortWordRe = Regex("^([^\\p{L}]*(?!(?:дв\\+?[аеі]|тр\\+?[иы]|ст\\+?о)(?!\\p{L}))[бвгґджзйклмнпрстфхцчшщў]{1,2}\\+?)([аеёиоуыэюяієї])(?=[.!?…][^\\p{L}]*$)", RegexOption.IGNORE_CASE)
        /** Кусок из одной гласной («О...», «И...», «— А?»): тоже 13 кадров, на синтезе 0,1-0,3 с против 0,3-0,45 у сдвоенной
         * (16.11.2026, v5_5, aidar/baya/xenia). Йотированные «я/е/ё/ю» не сдваиваем: «+я.» начинается с «й», «яя» не слушали.
         * Одна точка не в счет: ее дописывает modelEnd, «и» между английскими кусками («iPhone и YouTube») тянуть незачем. */
        private val vowelOnlyRe = Regex("^([^\\p{L}]*\\+?)([аиоуыэі])(?=(?:\\.\\.|[!?…])[^\\p{L}]*$)", RegexOption.IGNORE_CASE)
        /** «пишут см+и.»: то же на конце куска после других слов — только для «СМИ» (жалоба «И глотается», 30.09.2026). */
        private val smiEndRe = Regex("(?<![\\p{L}+])(см\\+)(и)(?=[.!?…][^\\p{L}]*$)", RegexOption.IGNORE_CASE)
        private val dashOneRe = Regex("(?<![\\p{L}+-])(\\+?[аеёиоуыэюя]) ([–—])", RegexOption.IGNORE_CASE)
        private val yaSignRe = Regex("^\\+я[,.?!…]", RegexOption.IGNORE_CASE)
        private val herEndRe = Regex("(?<=\\p{L} )(е)\\+(ё)(?=[.!?…][^\\p{L}]*$)", RegexOption.IGNORE_CASE)
        private val lonePrepRe = Regex("(?<=\\p{L} )([квс])(?=[.!?…][^\\p{L}]*$)", RegexOption.IGNORE_CASE)
        private val yaStartRe = Regex("^\\+я(?!\\p{L})", RegexOption.IGNORE_CASE)
        private val esIRe = Regex("(?<![\\p{L}+])\\+?эс \\+?и(?![\\p{L}])", RegexOption.IGNORE_CASE)
        private val clusterStartRe = Regex("^[бвгджзйклмнпрстфхцчшщ] ?[бвгджзйклмнпрстфхцчшщ]", RegexOption.IGNORE_CASE)
        private val leadDashRe = Regex("^[–—]\\s*")
        /** «трёхметровый», «четырёхдневный»: «ё» в первой части безударная, а ветка haveYo ставила на неё «+» («тр+ёхметровый»,
         * 155 слов из словаря с форума, 08.12.2026). Модель видит «двух…» и ставит ударение во второй части: 152 из 155 верно,
         * на «трёх…»/«трех…» как есть — 24. Первая гласная «двух» в выходе модели — гласная перед второй частью. */
        private val numPrefixRe = Regex("(тр[её]х|четыр[её]х)([а-яё]*[аоуыэиеяёю][а-яё]*)")
        /** То же у сложных слов с «ё» в первой части: «самол+ётостроения», «плат+ёжеспособный», «т+ёмноволосый». Модель видит слово
         * через «е», ударение — лучшая гласная второй части. Только перечисленные первые части: общее правило (любая «ё» перед
         * соединительной «о/е») цепляло имена («Бёрдеттом», «Гёмстеттер»). Суффиксы «-ов-/-оват-/-ость» — нет: «шёлковыми», «зелёноватый»,
         * «жёсткостью», ударение на «ё»; «приёмочный» — тоже. Список собран из AOT, Викисловаря, книг и eyo_safe.txt (откуда «ё»
         * ставит сама аппка). По AOT и Викисловарю (09.12.2026): на 113 тыс. слов с ударной «ё» срабатывает только
         * на «зелёноармеец» (там «ё» и правда побочная), на безударной верно 427 из 526, раньше 0. ponytail: список, дополнять по жалобам. */
        private val yoPrefixRe = Regex("((?:не|по)?(?:шёлко|самолёто|вертолёто|платёже|тёмно|чёрно|колёсо|щётко|плёнко|лепёшко|казённо|" +
            "зелёно|амёбо|флёрдо|жёлче|перекрёстно|вперёд|щёлоче|лёссо|приёмо(?!ч)|веретёно|счёто|жёстко|объёмно|дёгте))" +
            "(?!ват|ст(?:ь|и|ью|ей|ям|ями|ях)$|в[аеиоуыя][а-я]{0,2}$)([а-яё]*[аоуыэиеяёю][а-яё]*)")
        // ---- user dictionary ----
        /** Слово через дефис ищется в словаре целиком («кому-то ком+у-то»), потом по частям — как в LangStress. */
        private val dictWordRe = Regex("[а-яё+]+(?:-[а-яё+]+)*", RegexOption.IGNORE_CASE)
    }
}
