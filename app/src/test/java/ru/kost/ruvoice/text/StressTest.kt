package ru.kost.ruvoice.text

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.kost.ruvoice.TestData
import java.io.File

class StressTest {
    private val d = TestData.data()

    /** ударение на первую гласную, ё нет */
    private val firstVowel = object : StressModels {
        override fun accentor(words: List<String>) = Pair(
            Array(words.size) { FloatArray(10).also { it[0] = 1f } },
            Array(words.size) { FloatArray(7).also { it[0] = 1f } })
        override fun homo(ids: List<LongArray>, starts: LongArray, ends: LongArray) = FloatArray(ids.size) { 0.9f }
    }

    @Test fun exceptionsWinOverModel() {
        // «его» → [2,-1]: ударение перед индексом 2
        assertEquals("ег+о", Stress(d, firstVowel).apply("его"))
    }

    @Test fun stressInsideStretch() {
        assertTrue(Stress(d, firstVowel).apply("не+ееет").isNotBlank())
        assertTrue(Stress(d, firstVowel).apply("не+еееет").isNotBlank())
    }

    @Test fun modelStressAndSingleVowel() {
        assertEquals("+а м+ама", Stress(d, firstVowel).apply("а мама"))
    }

    /** Растяжка «Ка-а-амил» → «Кааамил»: ударение как у «Камил», серия гласных возвращается; две подряд не схлопываются. */
    @Test fun stretchedVowelStressedAsPlainWord() {
        val s = Stress(d, firstVowel, mapOf("камил" to "кам+ил"))
        assertEquals("Кааам+ил, н+ееет +и к+ооператив", s.apply("Кааамил, нееет и кооператив"))
    }

    /** Явное «+е» у слова из plusE остаётся «е», хотя акцентор хочет «ё» на ударной гласной; у прочих слов — «ё». */
    @Test fun plusEKeepsE() {
        val yoOnSecondE = object : StressModels {
            override fun accentor(words: List<String>) = Pair(Array(words.size) { FloatArray(10) }, Array(words.size) { FloatArray(7).also { it[2] = 1f } })
            override fun homo(ids: List<LongArray>, starts: LongArray, ends: LongArray) = FloatArray(ids.size)
        }
        val s = Stress(d, yoOnSecondE, rules = Rules(setOf("homo", "gram")))
        assertEquals("соверш+енная", s.apply("соверш+енная"))
        assertEquals("зел+ёный", s.apply("зел+еный"))
    }

    @Test fun userStressIsKept() {
        assertEquals("мам+а", Stress(d, firstVowel).apply("мам+а"))
    }

    @Test fun homographPicksSortedVariantByPrediction() {
        // sigmoid 0.9 → round = 1 → sorted(homodict["замок"])[1]
        val variants = d.homodict.getValue("замок").sorted()
        val out = Stress(d, firstVowel).apply("замок")
        assertEquals(variants[1], out)
    }

    @Test fun userDictAppliedLast() {
        val s = Stress(d, firstVowel, mapOf("мама" to "мам+а"))
        assertEquals("мам+а", s.apply("мама"))
    }

    @Test fun userDictSkipsPresetStress() {
        // слово пришло уже с «+» (фраза словаря замен или ударение в тексте) — словарь ударений его не переписывает
        val s = Stress(d, firstVowel, mapOf("потом" to "пот+ом"))
        assertEquals("+обливаясь п+отом, +а пот+ом", s.apply("обливаясь п+отом, а потом"))
    }

    @Test fun userDictWinsOverHomographYo() {
        // homodict «узнает» → узна+ёт по BERT (0.9 → второй вариант): словарь с «е» должен найти слово и после подмены буквы;
        // «узнаёт» в самом тексте — другое слово, словарь его не трогает
        val s = Stress(d, firstVowel, mapOf("узнает" to "узн+ает"))
        assertEquals("+он узн+ает, чт+о", s.apply("он узнает, что"))
        assertEquals("+Он узн+ает", s.apply("Он узнает"))
        assertEquals("+он узна+ёт", s.apply("он узнаёт"))
        assertEquals("узна+ёт", Stress(d, firstVowel).apply("узнает"))
    }

    @Test fun userDictKeepsOriginalCapitalization() {
        // словарное значение хранится строчными, регистр восстанавливаем по исходному слову
        val s = Stress(d, firstVowel, mapOf("мама" to "мам+а"))
        assertEquals("Мам+а", s.apply("Мама"))
    }

    @Test fun userDictHyphenatedWord() {
        // слово через дефис — целиком, без такого ключа — по частям; часть с «+» из замены не трогаем
        val s = Stress(d, firstVowel, mapOf("мама-то" to "мам+а-то", "папа" to "пап+а"))
        assertEquals("Мам+а-то, пап+а-то", s.apply("Мама-то, папа-то"))
        assertEquals("м+ама-то", s.apply("м+ама-то"))
    }

    @Test fun userDictHyphenatedWordKeepsStressInEachPart() {
        // «аддис-абеба адд+ис-аб+еба»: ударение у каждой части, раньше вторая теряла «+»; лишний «+» внутри части — нет
        val s = Stress(d, firstVowel, mapOf("аддис-абеба" to "адд+ис-аб+еба", "мама" to "м+ам+а"))
        assertEquals("Адд+ис-Аб+еба", s.apply("Аддис-Абеба"))
        assertEquals("м+ама", s.apply("мама"))
    }

    @Test fun nbspTreatedAsWordSeparator() {
        // NBSP (U+00A0): JVM \s его не матчит, Python \s матчит. «в» без гласной остаётся как есть,
        // у «доме» firstVowel-заглушка ставит ударение перед первой гласной («о»): «д+оме».
        assertEquals("в\u00A0д+оме", Stress(d, firstVowel).apply("в\u00A0доме"))
    }

    @Test fun quotesAreSeparators() {
        assertEquals("з+аписи «м+ама» \"п+апа\"", Stress(d, firstVowel).apply("записи «мама» \"папа\""))
    }

    @Test fun punctuationAndHyphenPreserved() {
        assertEquals("кт+о-то, +а т+ы?", Stress(d, firstVowel).apply("кто-то, а ты?"))
    }

    @Test fun hyphenPrefixNotStressed() {
        // «в+о-п+ервых» модель тянет «воо…»: приставка перед дефисом без принудительного ударения одной гласной
        assertEquals("во-п+ервых, по-м+оему, из-з+а", Stress(d, firstVowel).apply("во-первых, по-моему, из-за"))
        assertEquals("кт+о-н+ибудь", Stress(d, firstVowel).apply("кто-нибудь"))
    }

    @Test fun goldenHomographContexts() {
        // контекст с [HOMO]-маркерами (окно 150 символов, чистка HomoSolver._clean_text) — как в Python
        val g = TestData.golden()
        var checked = 0
        for (i in 0 until g.length()) {
            val o = g.getJSONObject(i)
            if (!o.has("bert")) continue
            val exp = o.getJSONArray("bert").let { a -> List(a.length()) { a.getJSONObject(it).getString("marked") } }
            assertEquals(o.getString("prepared"), exp, Stress(d, firstVowel).tagHomos(o.getString("prepared")).map { it.marked })
            checked += exp.size
        }
        assert(checked >= 5) { "мало омографов в golden: $checked" }
    }

    @Test fun phraseBeatsModel() {
        // «замок казался очень тихим» есть во фразах Silero Stress → з+амок, хотя заглушка-BERT даёт зам+ок
        val neural = Stress(d, firstVowel).apply("замок")
        assertEquals("зам+ок", neural)
        assertEquals("З+амок к+азался +очень т+ихим.", Stress(d, firstVowel).apply("Замок казался очень тихим."))
    }

    @Test fun phraseOnlyWordWithoutPhraseIsLeftToAccentor() {
        // «толстая» есть только во фразах («людмила толстая»); без фразы слово идёт в accentor, не в BERT
        assertEquals("т+олстая", Stress(d, firstVowel).apply("толстая"))
        assertEquals("л+юдмила толст+ая", Stress(d, firstVowel).apply("людмила толстая"))
    }

    @Test fun gramPassPicksCaseByPrecedingWord() {
        val s = Stress(d, firstVowel)
        // род. ед. после предлога родительного и числительного; вин. мн. после «в»; сущ. после предлога; глагол после местоимения
        assertEquals("вдоль стен+ы", s.gramPass("вдоль стены"))
        assertEquals("из-за стен+ы", s.gramPass("из-за стены"))
        assertEquals("из за стен+ы", s.gramPass("из за стены"))
        assertEquals("две рук+и", s.gramPass("две руки"))
        assertEquals("в ст+ены", s.gramPass("в стены"))
        assertEquals("за сел+о", s.gramPass("за село"))
        assertEquals("в пыл+и", s.gramPass("в пыли"))
        assertEquals("я нош+у", s.gramPass("я ношу"))
        assertEquals("вечного г+орода", s.gramPass("вечного города"))
        assertEquals("его руки", s.gramPass("его руки"))
        assertEquals("Вдоль Стен+ы", s.gramPass("Вдоль Стены"))
        assertEquals("в Оз+ёра, у +озера", s.gramPass("в Озера, у озера"))
        // одушевлённые: после «за» — вин. ед., после «в» — не решаем («выйти в учителя»); запятая рвёт связь
        assertEquals("за уч+ителя", s.gramPass("за учителя"))
        assertEquals("в учителя", s.gramPass("в учителя"))
        assertEquals("что за свиньи", s.gramPass("что за свиньи"))
        assertEquals("вдоль, стены", s.gramPass("вдоль, стены"))
        assertEquals("ст+ены", s.gramPass("стены"))   // одно слово — начало предложения, мн.
        assertEquals("стены", s.gramPass("стены", start = false))
        // «самого» — прилагательное, кроме «у самого» («у него самого глаза вылезли»)
        assertEquals("до самого яйц+а", s.gramPass("до самого яйца"))
        assertEquals("у самого яйца", s.gramPass("у самого яйца"))
        assertEquals("лишённые душ+и, полные вод+ы", s.gramPass("лишённые души, полные воды"))
        assertEquals("отчего цены", s.gramPass("отчего цены"))
        assertEquals("размером с г+оры", s.gramPass("размером с горы"))
        // второй дательный «к утр+у» и второй предложный «в глуш+и»: в таблице нет / нет вин. мн.
        assertEquals("к утру", s.gramPass("к утру"))
        assertEquals("в глуш+и", s.gramPass("в глуши"))
        // после фазового глагола инфинитив несов. вида
        assertEquals("начал обполз+ать", s.gramPass("начал обползать"))
        assertEquals("будет разрез+ать", s.gramPass("будет разрезать"))
        assertEquals("обползать", s.gramPass("обползать"))
        // дальше омографы и акцентор слово не трогают
        assertEquals("з+а сел+о", s.apply("за село"))
    }

    @Test fun gramPassSecondPrepositional() {
        val morph = Morph.open(File(TestData.root(), "app/src/main/assets/morph.bin"))
        val s = Stress(d, firstVowel, morph = morph)
        // второй предложный после «в/на» и через прилагательное; иначе всегда основа; после глагола движения — вин. мн.
        assertEquals("в кров+и", s.gramPass("в крови"))
        assertEquals("анализ кр+ови", s.gramPass("анализ крови"))
        assertEquals("до кр+ови", s.gramPass("до крови"))
        assertEquals("в чужой кров+и", s.gramPass("в чужой крови"))
        assertEquals("в её кров+и", s.gramPass("в её крови"))
        assertEquals("в потрясённом мозг+у", s.gramPass("в потрясённом мозгу"))
        assertEquals("в открытые дв+ери", s.gramPass("в открытые двери"))
        assertEquals("бросилась в дв+ери", s.gramPass("бросилась в двери"))
        assertEquals("у толстой ц+епи", s.gramPass("у толстой цепи"))
        assertEquals("колеблющемся дыму", s.gramPass("колеблющемся дыму"))
        assertEquals("в бред+у", s.gramPass("в бреду"))
        assertEquals("в тен+и", s.gramPass("в тени"))
        // одушевлённое после существительного — род. ед.
        assertEquals("задача уч+ителя", s.gramPass("задача учителя"))
        assertEquals("пришли учителя", s.gramPass("пришли учителя"))
        assertEquals("я бреду", s.gramPass("я бреду"))
    }

    @Test fun gramPassVerbPluralAndQuantity() {
        val morph = Morph.open(File(TestData.root(), "app/src/main/assets/morph.bin"))
        val s = Stress(d, firstVowel, morph = morph)
        // после глагола слово из списка — мн.; не после причастия, не рядом с «не»; вне списка молчим
        assertEquals("заблестели глаз+а", s.gramPass("заблестели глаза"))
        assertEquals("опустил р+уки", s.gramPass("опустил руки"))
        assertEquals("поднявший глаза", s.gramPass("поднявший глаза"))
        assertEquals("лишился глаза", s.gramPass("лишился глаза"))
        assertEquals("руки или ноги", s.gramPass("руки или ноги", start = false))
        assertEquals("не поднимал глаза", s.gramPass("не поднимал глаза"))
        assertEquals("боялся высоты", s.gramPass("боялся высоты"))
        // слово из списка перед глаголом во мн. — подлежащее, и в начале фразы, и после запятой; не после «оба/два» в трёх
        // словах, существительного и «не»
        assertEquals("Глаз+а выглядели уставшими", s.gramPass("Глаза выглядели уставшими"))
        assertEquals("устал, глаз+а слипались", s.gramPass("устал, глаза слипались"))
        assertEquals("оба глаза блестели", s.gramPass("оба глаза блестели"))
        assertEquals("две костлявые рук+и обняли", s.gramPass("две костлявые руки обняли"))
        assertEquals("створки окна распахнулись", s.gramPass("створки окна распахнулись"))
        assertEquals("глаз+а не видели", s.gramPass("глаза не видели"))   // «не» сразу перед глаголом во мн. — подлежащее
        assertEquals("глаза боятся", s.gramPass("глаза боятся"))
        // количественное слово справа или слева — род. ед.
        assertEquals("а вод+ы нет", s.gramPass("а воды нет"))
        assertEquals("мало вод+ы", s.gramPass("мало воды"))
        assertEquals("много глаз", s.gramPass("много глаз"))
        // доля целого — род. ед.
        assertEquals("половину +озера", s.gramPass("половину озера"))
        assertEquals("часть стен+ы", s.gramPass("часть стены"))
    }

    @Test fun gramPassPossessiveAndSubjectThroughAdverb() {
        val morph = Morph.open(File(TestData.root(), "app/src/main/assets/morph.bin"))
        val s = Stress(d, firstVowel, morph = morph)
        // притяжательное перед словом из короткого списка — мн.; после род. предлога или «оба/два» — род. ед.; вне списка молчим
        assertEquals("её глаз+а снова сверкнули", s.gramPass("её глаза снова сверкнули"))
        assertEquals("Его Глаз+а", s.gramPass("Его Глаза"))
        assertEquals("мои слов+а", s.gramPass("мои слова"))
        assertEquals("в его глаз+а", s.gramPass("в его глаза"))
        assertEquals("оба его гл+аза", s.gramPass("оба его глаза"))
        assertEquals("из его гл+аза", s.gramPass("из его глаза"))
        assertEquals("его руки", s.gramPass("его руки"))
        assertEquals("его голоса", s.gramPass("его голоса"))
        // подлежащее через наречие перед глаголом во мн.; не через существительное, союз или местоимение
        assertEquals("Глаз+а снова сверкнули", s.gramPass("Глаза снова сверкнули"))
        assertEquals("р+уки его дрожали", s.gramPass("руки его дрожали"))
        assertEquals("глаз+а мальчика блестели", s.gramPass("глаза мальчика блестели"))   // первое слово предложения
        assertEquals("глаза и уши болели", s.gramPass("глаза и уши болели", start = false))
        assertEquals("стены снова дрожали", s.gramPass("стены снова дрожали", start = false))
        // первое слово предложения из списка — мн.; не перед «не/нет», не вне списка, не в середине
        assertEquals("стр+елы, прочертив дугу, упали", s.gramPass("стрелы, прочертив дугу, упали"))
        assertEquals("стрелы, прочертив дугу, упали", s.gramPass("стрелы, прочертив дугу, упали", start = false))
        assertEquals("— Стр+елы!", s.gramPass("— Стрелы!"))
        assertEquals("Ушёл. Стр+елы летели", s.gramPass("Ушёл. Стрелы летели"))
        assertEquals("Стрелы не было", s.gramPass("Стрелы не было"))
        assertEquals("Дома, улицы", s.gramPass("Дома, улицы"))
        assertEquals("Наконечник стрелы", s.gramPass("Наконечник стрелы"))
        // родительный в начале — молчим: отрицание дальше, глагол с родительным, прилагательное в ед., существительное без род.
        assertEquals("Слова сочувствия от них не дождёшься", s.gramPass("Слова сочувствия от них не дождёшься"))
        assertEquals("Губы коснулся ветерок", s.gramPass("Губы коснулся ветерок"))
        assertEquals("Леса густого тень", s.gramPass("Леса густого тень"))
        assertEquals("Свечи огарок", s.gramPass("Свечи огарок"))
        assertEquals("Ст+ены домов украсили", s.gramPass("Стены домов украсили"))
        // правило first_pl выключено — молчим, но «глаза блестели» (verbPl) остаётся
        val noFirst = Stress(d, firstVowel, rules = Rules(setOf("first_pl")))
        assertEquals("Стрелы, прочертив дугу, упали", noFirst.gramPass("Стрелы, прочертив дугу, упали"))
        assertEquals("глаз+а блестели", noFirst.gramPass("глаза блестели"))
        // «самого» перед словом с заглавной — «сам», кроме «до/от/у самого» и «того/этого самого»
        assertEquals("атаковать самог+о зарецкого", s.gramPass("атаковать самого зарецкого", source = "Атаковать самого Зарецкого"))
        assertEquals("атаковать самого зарецкого", s.gramPass("атаковать самого зарецкого"))
        assertEquals("до самого парижа", s.gramPass("до самого парижа", source = "до самого Парижа"))
        assertEquals("того самого зарецкого", s.gramPass("того самого зарецкого", source = "того самого Зарецкого"))
        assertEquals("самого лучшего", s.gramPass("самого лучшего"))
        assertEquals("уничтожить самог+о мерзавца", s.gramPass("уничтожить самого мерзавца"))
        assertEquals("ждали самого худшего", s.gramPass("ждали самого худшего"))
        // «самому» перед именем или существительным в дат. — «сам», кроме «к/по/тому/этому самому» и прилагательного
        assertEquals("сказать самом+у андрею", s.gramPass("сказать самому андрею", source = "Сказать самому Андрею"))
        assertEquals("поклонился самом+у императору", s.gramPass("поклонился самому императору"))
        assertEquals("подошёл к самому краю", s.gramPass("подошёл к самому краю"))
        assertEquals("тому самому герострату", s.gramPass("тому самому герострату", source = "Тому самому Герострату"))
        assertEquals("даже самому равнодушному", s.gramPass("даже самому равнодушному"))
    }

    /** Отчёт пользователя 29.09.2026: фразы из фэнтези-книги, где gramPass молчал или ошибался. */
    @Test fun gramPassUserReport() {
        val morph = Morph.open(File(TestData.root(), "app/src/main/assets/morph.bin"))
        val s = Stress(d, firstVowel, morph = morph)
        assertEquals("Глаз+а не слезятся?", s.gramPass("Глаза не слезятся?"))
        assertEquals("Стрелы не было", s.gramPass("Стрелы не было"))
        // прилагательное только в ед. — не подлежащее во мн., хоть глагол и во мн.
        assertEquals("у дальней стен+ы стояли", s.gramPass("у дальней стены стояли"))
        assertEquals("высокие ст+ены стояли", s.gramPass("высокие стены стояли", start = false))
        assertEquals("были толщиной с мои н+оги", s.gramPass("были толщиной с мои ноги"))
        assertEquals("масса вод+ы которой", s.gramPass("масса воды которой"))
        assertEquals("только коснусь кр+ая вставки", s.gramPass("только коснусь края вставки"))
        assertEquals("шрам на пол-лиц+а", s.gramPass("шрам на пол-лица"))
        assertEquals("Пол-Г+орода", s.gramPass("Пол-Города"))
    }

    @Test fun gramPassAgreesWithAdjective() {
        val morph = Morph.open(File(TestData.root(), "app/src/main/assets/morph.bin"))
        val s = Stress(d, firstVowel, morph = morph)
        // прилагательное согласуется со словом только в одном числе: мн. или род. ед.; после «две» — род. ед.
        assertEquals("высокие ст+ены", s.gramPass("высокие стены"))
        assertEquals("высокой стен+ы", s.gramPass("высокой стены"))
        assertEquals("эти р+уки", s.gramPass("эти руки"))
        assertEquals("крупные оз+ёра", s.gramPass("крупные озера"))
        assertEquals("крупного +озера", s.gramPass("крупного озера"))
        assertEquals("две толстые ног+и", s.gramPass("две толстые ноги"))
        assertEquals("две короткие толстые ног+и", s.gramPass("две короткие толстые ноги"))
        assertEquals("четыре кривые тощие ног+и", s.gramPass("четыре кривые тощие ноги"))
        // «все» + слово только мн. ч. → «вс+е»; перед ед. ч. и не по таблице — молчим
        assertEquals("вс+е +окна", s.gramPass("все окна"))
        assertEquals("Вс+е крупные оз+ёра", s.gramPass("Все крупные озера"))
        // «все» + сравнительная степень → «вс+ё»; «ранее», «более-менее», «ее» (её) — нет
        assertEquals("Вс+ё сильнее дул ветер", s.gramPass("Все сильнее дул ветер"))
        assertEquals("его слушают вс+ё внимательнее", s.gramPass("его слушают все внимательнее"))
        assertEquals("все ранее начатые", s.gramPass("все ранее начатые"))
        assertEquals("все более-менее пригодные", s.gramPass("все более-менее пригодные"))
        assertEquals("все ее друзья", s.gramPass("все ее друзья"))
        assertEquals("все время", s.gramPass("все время"))
        assertEquals("не все дома", s.gramPass("не все дома"))
        assertEquals("все они", s.gramPass("все они"))
        assertEquals("все новых", s.gramPass("все новых"))
        assertEquals("всё дома", s.gramPass("всё дома"))
        // прилагательное или причастие во мн. через слово или предложную группу: «почерневшие от времени доски» → мн.
        assertEquals("Я остановился около стен+ы...", s.gramPass("Я остановился около стены..."))
        assertEquals("увидел почерневшие от вр+емени д+оски", s.gramPass("увидел почерневшие от времени доски"))
        assertEquals("покрытые пылью д+оски", s.gramPass("покрытые пылью доски"))
        assertEquals("мокрые от дождя ст+ены", s.gramPass("мокрые от дождя стены"))
        assertEquals("стоящие вдоль дороги дом+а", s.gramPass("стоящие вдоль дороги дома"))
        assertEquals("две покрытые лесом гор+ы", s.gramPass("две покрытые лесом горы"))
        assertEquals("поросшие лесом горы", s.gramPass("поросшие лесом горы"))              // действительное причастие через слово — BERT
        assertEquals("бревенчатые ст+ены терема", s.gramPass("бревенчатые стены терема"))   // «бревенчатые» про стены, «терема» — BERT
        assertEquals("искавшие души", s.gramPass("искавшие души"))                         // рядом — BERT
        assertEquals("все население страны", s.gramPass("все население страны"))
        // без таблицы — как раньше
        assertEquals("высокие стены", Stress(d, firstVowel, morph = null).gramPass("высокие стены"))
        assertEquals("все окна", Stress(d, firstVowel, morph = null).gramPass("все окна"))
    }

    @Test fun userDictForbidsModelYo() {
        // акцентор: ударение на вторую гласную и «ё» на первую «е» — «афера» → «аф+ёра»; словарь с «е» это отменяет
        val yo = object : StressModels {
            override fun accentor(words: List<String>) = Pair(
                Array(words.size) { FloatArray(10).also { it[1] = 1f } }, Array(words.size) { FloatArray(7).also { it[1] = 1f } })
            override fun homo(ids: List<LongArray>, starts: LongArray, ends: LongArray) = FloatArray(ids.size) { 0.9f }
        }
        assertEquals("аф+ёра", Stress(d, yo).apply("афера"))
        assertEquals("аф+ера", Stress(d, yo, mapOf("афера" to "аф+ера")).apply("афера"))
        // исключение модели «истекший» = [3, 3] (ударение и «ё»); «ист+екший» из замены оставляет «е»
        assertEquals("ист+ёкший +и ист+екший", Stress(d, yo).apply("истекший и ист+екший"))
    }

    @Test fun accentorWithoutYoOutput() {
        // пак lang=ru с акцентором bel/ukr: «ё» — пустые строки (accentorOut), индекс по ним падал
        val noYo = object : StressModels {
            override fun accentor(words: List<String>) = Pair(
                Array(words.size) { FloatArray(10).also { it[1] = 1f } }, Array(words.size) { FloatArray(0) })
            override fun homo(ids: List<LongArray>, starts: LongArray, ends: LongArray) = FloatArray(ids.size) { 0.9f }
        }
        assertEquals("аф+ера", Stress(d, noYo).apply("афера"))
    }

    @Test fun surnameByCapitalInSource() {
        val s = Stress(d, firstVowel)
        fun full(src: String) = s.apply(Normalizer.prepare(src, d.allowed), src)
        assertTrue(full("Пришёл Иван Волков.").contains("в+олков"))
        assertTrue(full("Это был Рогов, не Жуков.").let { "р+огов" in it && "ж+уков" in it })
        // строчная и начало предложения — род. мн. из exceptions
        assertTrue(full("Стая волков.").contains("волк+ов"))
        assertTrue(full("Волков не было.").contains("волк+ов"))
        assertTrue(full("— Волков не было.").contains("волк+ов"))
        // вхождения по порядку: строчное и заглавное в одном сегменте
        assertEquals(listOf("волк+ов", "в+олков"), Regex("в\\+?олк\\+?ов").findAll(full("Много волков, сказал Волков.")).map { it.value }.toList())
    }
    @Test fun kaParticleFused() {
        // жалоба 28.10.2026: «скаж+и-к+а» — частица со своим «+»; слитно, одно ударение
        val s = Stress(d, firstVowel)
        for (w in listOf("скажи", "ну", "давай", "смотри")) s.apply("$w-ка, дядя.").let { assertTrue(it, it.startsWith(s.apply(w) + "ка, ")) }
        assertEquals("к+а", Stress(d, firstVowel).apply("ка"))
        // не частица: буква и число через дефис в исходном тексте («RRRR-0-K», «7-ка»), имя «Ли-Ка»
        assertEquals("н+оль-к+а", s.apply("ноль-ка", "0-K"))
        assertEquals("с+емь-к+а", s.apply("семь-ка", "7-ка"))
        assertEquals("л+и-к+а", s.apply("ли-ка", "Ли-Ка"))
        // название буквы: «Эс-ка Мэна» — по буквам
        assertTrue(s.apply("эс-ка мэна", "Эс-ка Мэна").startsWith("+эс-к+а "))
        assertTrue(s.apply("цэ-ка партии", "Цэ-ка партии").startsWith("ц+э-к+а "))
    }

    @Test fun presetStressDoesNotLetModelYoIn() {
        // жалоба 28.10.2026: «сует+е» из фразы, акцентор ставит «ё» на вторую гласную — «суёт+е»; лишний индекс после «+»
        val yo2 = object : StressModels {
            override fun accentor(words: List<String>) = Pair(
                Array(words.size) { FloatArray(10).also { it[1] = 1f } }, Array(words.size) { FloatArray(7).also { it[1] = 1f } })
            override fun homo(ids: List<LongArray>, starts: LongArray, ends: LongArray) = FloatArray(ids.size) { 0.9f }
        }
        assertEquals("в сует+е", Stress(d, yo2).apply("в сует+е"))
        assertEquals("в суёте", Stress(d, yo2).apply("в суете").replace("+", ""))
        // 13.11.2026: «+е» из фразы у слов списка plusE остаётся «е» («суета су+ет», «я съ+ем»); у прочих слов «ё» от
        // акцентора по-прежнему вписывается в слово с «+» — системные фразы пишут «сч+ета» и ждут «счёта»
        assertEquals("сует+а су+ет", Stress(d, yo2).apply("сует+а су+ет"))
        assertEquals("+я съ+ем", Stress(d, yo2).apply("я съ+ем"))
        assertEquals("н+омер сч+ёта", Stress(d, yo2).apply("н+омер сч+ета"))
        assertEquals("су+ёт", Stress(d, yo2).apply("сует"))
    }
    @Test fun numPrefixYoUnstressed() {
        // 08.12.2026: «тр+ёхметровый» — «+» вставал на «ё» первой части; модель видит «двух…», ударение во второй части
        val seen = ArrayList<String>()
        val third = object : StressModels {
            override fun accentor(words: List<String>) = Pair(
                Array(words.size) { FloatArray(10).also { it[2] = 1f } }, Array(words.size) { FloatArray(7).also { it[0] = 1f } })
                .also { seen += words }
            override fun homo(ids: List<LongArray>, starts: LongArray, ends: LongArray) = FloatArray(ids.size) { 0.9f }
        }
        val s = Stress(d, third)
        assertEquals("трёхметр+овый Четырехметр+овая трёхзв+ёздный", s.apply("трёхметровый Четырехметровая трёхзвёздный"))
        assertEquals(listOf("двухметровый", "двухметровая", "двухзвёздный"), seen)
        assertEquals("тр+ёх", s.apply("трёх"))
    }

    @Test fun yoFirstPartUnstressed() {
        // 09.12.2026: «самол+ётостроения» — первая часть из списка; модель видит «е», ударение — лучшая гласная второй части,
        // даже если в первой вероятность выше; «шёлковый» (вторая часть на «в») и слова не из списка — по-старому, на «ё»
        val seen = ArrayList<String>()
        val m = object : StressModels {
            override fun accentor(words: List<String>) = Pair(
                Array(words.size) { FloatArray(10).also { it[1] = 1f; it[5] = 0.9f } }, Array(words.size) { FloatArray(7).also { it[0] = 1f } })
                .also { seen += words }
            override fun homo(ids: List<LongArray>, starts: LongArray, ends: LongArray) = FloatArray(ids.size) { 0.9f }
        }
        assertEquals("Самолётостро+ения ш+ёлковый вес+ёлого", Stress(d, m).apply("Самолётостроения шёлковый весёлого"))
        assertEquals("самолетостроения", seen[0])
        // суффиксы «-ов-/-оват-» и «приёмочный» — на «ё»; «тёмноволосый» (вторая часть на «в», но не суффикс) — во второй части
        assertEquals("ш+ёлковыми зел+ёноватый при+ёмочный тёмнов+олосый ж+ёсткостью",
            Stress(d, m).apply("шёлковыми зелёноватый приёмочный тёмноволосый жёсткостью"))
        assert("темноволосый" in seen && "шелковыми" !in seen)
    }

    @Test fun systemStressFixesOct28() {
        // жалобы 28.10.2026: однозначные слова, модель ставила иначе
        val dict = ru.kost.ruvoice.DictCache.stress(listOf(File(TestData.root(), "app/src/main/assets/dicts/stress/Системный.txt")))
        val s = Stress(d, firstVowel, dict)
        assertEquals("б+ездарю поддосп+ешником засоп+ожника ив+ашка кругол+я ерм+ошка", s.apply("бездарю поддоспешником засопожника ивашка круголя ермошка"))
        assertEquals("восьмифунт+овых четырехфунт+овою четырёхфунт+овых", s.apply("восьмифунтовых четырехфунтовою четырёхфунтовых"))
        // фраза «п+отомъ» (жалоба 28.10.2026): словарь «потом = пот+ом» её не трогает, «ъ» остаётся
        assertEquals("пахн+уло п+отомъ, пот+ом", s.apply("пахн+уло п+отомъ, потом"))
    }

    /** «Я – то есть брильянтщик» (жалоба 25.12.2026): слову из одной гласной перед тире — дефис вплотную, пауза на тире. */
    @Test fun dashGluesToOneVowel() {
        val s = Stress(d, firstVowel)
        assertEquals("+я- – т+о есть", s.dashGlue("+я – т+о есть"))
        assertEquals("н+е +я- – он+и.", s.dashGlue("н+е +я – он+и."))
        assertEquals("– И- – вперёд, т+ы и- – +я- –", s.dashGlue("– И – вперёд, т+ы и – +я –"))
        for (same in listOf("мо+я – тво+я", "он+а – +это", "+я, – сказ+ал", "кт+о-то – +я", "«+я» – сл+ово", "5 – 2")) assertEquals(same, s.dashGlue(same))
    }

    /** Паузы знаков — места в тексте модели (в seq они на 1 дальше). */
    @Test fun signPausesInModelText() {
        val s = Stress(d, firstVowel)
        fun paused(t: String) = s.signPauses(t, mapOf('–' to 22L, ',' to 14L)).keys.map { it.toInt() - 1 }.sorted()
        assertEquals(emptyList<Int>(), paused("прив+ет."))
        assertEquals(emptyList<Int>(), paused("– прив+ет"))   // тире в начале — не пауза
        assertEquals(listOf(4), paused("+я- – т+о есть"))
        assertEquals(listOf(3), paused("д+а, – сказ+ал"))   // тире после знака молчит, пауза у запятой
        assertEquals(emptyList<Int>(), paused("кт+о-то +а-та-та"))
        assertEquals(emptyMap<Long, Long>(), s.signPauses("+я- – т+о", emptyMap()))   // паузы выключены
        // «кк» модель получает одной буквой: места знаков — в её тексте
        val m = s.forModel(s.dashGlue("хокк+ей и – +он"))
        assertEquals("хок+ей и- – +он", m); assertEquals(listOf(10), paused(m))
    }

    /** Последний слог перед тире посреди фразы медленнее (жалоба 21.12.2026); индексы rates — seq = sos + spoken + eos. */
    @Test fun dashHoldSlowsSyllableBeforeDash() {
        val s = Stress(d, firstVowel)
        fun slowed(spoken: String) = FloatArray(spoken.length + 2) { 1f }.also { s.dashHold(spoken, it, "aidar") }
            .withIndex().filter { it.value < 1f }.joinToString("") { spoken[it.index - 1].toString() }
        assertEquals("+а", slowed("д+ом +ам – д+а."))
        assertEquals("", slowed(s.dashGlue("н+е +я – он+и.")))          // одна гласная: сюда она приходит уже с дефисом
        assertEquals("", slowed("– д+а, – сказ+ал."))      // тире реплики и тире после запятой
        assertEquals("", slowed("кт+о-то."))
        assertTrue(FloatArray(17) { 1f }.also { s.dashHold("д+ом +ам – д+а.", it, "xenia") }.all { it == 1f })
    }

    /** «СКС и» — тишина на пробеле между «эс» и «и» (жалоба 21.12.2026); индекс seq = индекс в spoken + 1. */
    @Test fun abbrevGapAfterEs() {
        val s = Stress(d, firstVowel)
        val t = "монтажник+и +эс к+а +эс +и сет+ей"
        assertEquals(mapOf((t.indexOf("эс +и") + 2 + 1).toLong() to 10L), s.abbrevGap(t))   // пробел за «эс», +1 за sos
        assertEquals(emptyMap<Long, Long>(), s.abbrevGap("+эр +эф +и др+угих"))
        assertEquals(emptyMap<Long, Long>(), s.abbrevGap("в+есь +и"))
        assertEquals(emptyMap<Long, Long>(), s.abbrevGap("+эс +их"))
    }
}
