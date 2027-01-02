package ru.kost.ruvoice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import ru.kost.ruvoice.text.Emoji
import ru.kost.ruvoice.text.Marks
import ru.kost.ruvoice.text.Normalizer
import ru.kost.ruvoice.text.Replacements
import ru.kost.ruvoice.text.Rules
import ru.kost.ruvoice.text.Segment
import ru.kost.ruvoice.text.Stress
import ru.kost.ruvoice.text.StressModels

class PipelineTest {
    private val d = TestData.data()

    /** Неразрывный пробел не у цифры — обычный ещё до замен: regex-правило с пробелом в ключе его находит; у цифр — как был. */
    @Test fun nbspBetweenWordsBecomesSpace() {
        assertEquals("в кому, т. е. 1\u00a0200\u00a0000 и 5\u00a0км", Pipeline.wordSpaces("в\u00a0кому, т.\u202fе. 1\u00a0200\u00a0000 и 5\u00a0км"))
        val r = ru.kost.ruvoice.text.Replacements.parse(listOf("~впала в кому = впала в к+ому"))
        assertEquals("Эмма впала в к+ому.", Pipeline.plan("Эмма впала\u00a0в\u00a0кому.", d, 0, 0, r).single().text)
    }

    /** «ё» латинской буквой и «й», «ё» из двух знаков доходят до модели (жалоба 26.12.2026: «дожив\u00ebм» звучало «дож+ивём»). Длина та же: по ней подсветка. */
    @Test fun twinLettersReachModel() {
        val none = object : StressModels {
            override fun accentor(words: List<String>) = Array(words.size) { FloatArray(40) } to Array(words.size) { FloatArray(40) }
            override fun homo(ids: List<LongArray>, starts: LongArray, ends: LongArray) = FloatArray(ids.size)
        }
        val st = Stress(d, none)
        fun full(t: String) = Pipeline.plan(t, d, 0, 0).joinToString(" ") { Pipeline.accent(it.text, d, st, d.allowed, Rules()) }
        val good = "Мы просто не доживём до того времени, когда всё получится распродать. Ёлка сейчас мой ёж."
        for (bad in listOf(good.replace('ё', '\u00eb').replace('Ё', '\u00cb'), java.text.Normalizer.normalize(good, java.text.Normalizer.Form.NFD))) {
            assertEquals(bad.length, Pipeline.wordSpaces(bad).length); assertEquals(full(good), full(bad))
        }
        assertTrue(full(good), "дожив+ём" in full(good))
        // иностранное слово как было
        assertEquals("Citro\u00ebn и No\u00ebl", Pipeline.wordSpaces("Citro\u00ebn и No\u00ebl"))
    }

    /** «Года шли», «в ады» — фразами с контекстом: «два года шли дожди» и «в адах» ударения от них не получают. */
    @Test fun systemYearsAndHells() {
        val r = Replacements.parse(File(TestData.root(), "app/src/main/assets/dicts/replace/Системный.txt").readLines())
        fun p(t: String) = Pipeline.plan(t, d, 0, 0, r).single().text
        assertEquals("Год+а шли, а он не менялся.", p("Года шли, а он не менялся."))
        assertEquals("Два года шли дожди.", p("Два года шли дожди."))
        assertEquals("Он верил в ад+ы.", p("Он верил в ады."))
        assertEquals("Он бывал в адах.", p("Он бывал в адах."))
        // полет и "надоел": второе остается словарю
        assertEquals("Орел запар+ил над лесом.", p("Орел запарил над лесом.")); assertEquals("Он меня запарил.", p("Он меня запарил."))
    }

    /** Коды html от чужой читалки и из txt — знаками до деления на фразы; неполный код и чтец экрана — как написано. */
    @Test fun htmlCodesBecomeSigns() {
        fun p(t: String, rules: Rules = Rules()) = Pipeline.plan(t, d, 0, 0, rules = rules).map { it.text }
        assertEquals(p("Ел M&Ms и «сыр» — оба."), p("Ел M&amp;Ms и &laquo;сыр&#187;&nbsp;&#x2014; оба."))
        assertEquals(p("Он замолчал… Потом ушёл."), p("Он замолчал&hellip; Потом ушёл."))
        assertEquals(listOf("AT&T; и R&D, &amp без точки."), p("AT&T; и R&D, &amp без точки."))
        assertEquals(listOf("код &amp; тут"), p("код &amp; тут", Rules().with(Rules.SCREEN_READER, true)))
    }

    /** «то есть = т+оесть» из системного словаря не цепляет «-то» перед «есть» (жалоба 14.12.2026). */
    @Test fun systemToEstNotAfterHyphen() {
        val r = Replacements.parse(File(TestData.root(), "app/src/main/assets/dicts/replace/Системный.txt").readLines())
        assertEquals(listOf("кт+ото есть, т+оесть был.", "Шт+ото есть."),
            Pipeline.plan("Кто-то есть, то есть был. Что-то есть.", d, 0, 0, r).map { it.text })
    }

    /** Замена строчными в начале предложения не склеивает его с прошлым: точка перед строчной фразу не кончает. */
    @Test fun replacedStartKeepsSentence() {
        val r = Replacements.parse(listOf("небо = н+ебо", "~\\bморе\\b = м+оре", "гор* = гар*", "сша = сэ шэ а"))
        assertEquals(listOf("Он ушёл.", "Н+ебо темнело.", "М+оре шумело.", "Гары стояли в сэ шэ а давно.", "Сэ шэ а далеко, и н+ебо тоже."),
            Pipeline.plan("Он ушёл. Небо темнело. Море шумело. Горы стояли в США давно. США далеко, и небо тоже.", d, 0, 0, r).map { it.text })
        // точка в самом правиле
        assertEquals(listOf("Ушёл.", "Н+ебо темнело."), Pipeline.plan("Ушёл. Небо темнело.", d, 0, 0, Replacements.parse(listOf("~([.]\\s+)Небо = \$1н+ебо"))).map { it.text })
    }

    /** «осознаёт / осознает»: будущее после «когда + подлежащее» и «, пока», настоящее после «значит, вы» и «когда» вплотную. */
    @Test fun systemVerbYoRules() {
        val r = Replacements.parse(File(TestData.root(), "app/src/main/assets/dicts/replace/Системный.txt").readLines())
        assertEquals(listOf("Подожду, когда ты осозн+аешь.", "Ждать, пока он не призн+ает вину.", "Значит, вы призна+ёте.",
            "Приятного мало, когда осозна+ёшь.", "Сама этого пока не осознает."),
            Pipeline.plan("Подожду, когда ты осознаешь. Ждать, пока он не признает вину. Значит, вы признаете. " +
                "Приятного мало, когда осознаешь. Сама этого пока не осознает.", d, 0, 0, r).map { it.text })
    }

    /** ё-омографы из жалобы 14.12.2026: системные правила ставят «+е», Stress.plusE не даёт акцентору сделать из него «ё». */
    @Test fun systemYoHomographRules() {
        val r = Replacements.parse(File(TestData.root(), "app/src/main/assets/dicts/replace/Системный.txt").readLines())
        assertEquals(listOf("Более соверш+енная броня, совершенное преступление.", "Пар шёл из ноздр+ей, левой ноздр+ёй.", "Песок из-под ступн+ей, под тонкой простын+ёй.",
            "Он не см+ел даже кашлянуть, никто не см+ел отказывать.", "Н+ебо!", "– гот+ов?", "Горечь обжигает небо."),
            Pipeline.plan("Более совершенная броня, совершенное преступление. Пар шёл из ноздрей, левой ноздрей. Песок из-под ступней, под тонкой простыней. " +
                "Он не смел даже кашлянуть, никто не смел отказывать. Небо! – Готов? Горечь обжигает небо.", d, 0, 0, r).map { it.text })
    }

    @Test fun plainTextToSentencesWithPauses() {
        val s = Pipeline.plan("Раз. Два!\nТри?", d, sentencePauseMs = 100, paragraphPauseMs = 300)
        assertEquals(listOf(
            Segment("Раз.", breakMs = 100), Segment("Два!", breakMs = 400, paragraph = true), Segment("Три?", breakMs = 100)
        ), s)
    }

    @Test fun ssmlKeepsProsodyPerSentence() {
        val s = Pipeline.plan("<speak><prosody rate=\"fast\">Раз. Два.</prosody><break time=\"1s\"/></speak>", d, 0, 300)
        assertEquals(listOf(Segment("{prosody:120:100}Раз."), Segment("{prosody:120:100}Два.", breakMs = 1000)), s)
    }

    @Test fun prosodyCarriedUntilReset() {
        val s = Pipeline.plan("<speak><prosody rate=\"fast\">Раз. Два.</prosody> Три. Четыре.</speak>", d, 0, 0)
        assertEquals(listOf(Segment("{prosody:120:100}Раз."), Segment("{prosody:120:100}Два."), Segment("{prosody}Три."), Segment("Четыре.")), s)
    }

    @Test fun prosodyBeforeSpeechDash() {
        val s = Pipeline.plan("<speak><prosody rate=\"fast\">— Привет, — сказал он.</prosody></speak>", d, 0, 0)
        assertEquals(listOf(Segment("{prosody:120:100}— Привет,", speech = true), Segment("{prosody:120:100}сказал он.")), s)
    }

    @Test fun pauseMarkerInPlainTextBecomesBreak() {
        // маркер прямо в исходном тексте, без словаря замен
        val s = Pipeline.plan("Раз.{pause:700}Два.", d, sentencePauseMs = 0, paragraphPauseMs = 300)
        assertEquals(listOf(Segment("Раз.", breakMs = 700), Segment("Два.")), s)
    }

    @Test fun pauseMarkerInsideSentenceStaysInText() {
        // внутри предложения маркер не режет — Marks сделает из него запятую заданной длины
        val s = Pipeline.plan("Он ушёл{pause:500}и всё. Два.", d, sentencePauseMs = 0, paragraphPauseMs = 0)
        assertEquals(listOf(Segment("Он ушёл{pause:500}и всё."), Segment("Два.")), s)
        val r = Pipeline.plan("Он ушёл {pause:500} и всё.", d, sentencePauseMs = 0, paragraphPauseMs = 0)
        assertEquals(listOf(Segment("Он ушёл {pause:500} и всё.")), r)
    }

    @Test fun pauseMarkerAtStartProducesEmptyLeadingSegment() {
        val s = Pipeline.plan("{pause:300}Раз.", d, sentencePauseMs = 0, paragraphPauseMs = 0)
        assertEquals(listOf(Segment("", breakMs = 300), Segment("Раз.")), s)
    }

    @Test fun twoConsecutivePauseMarkersSum() {
        val s = Pipeline.plan("Раз.{pause:200}{pause:300}Два.", d, sentencePauseMs = 0, paragraphPauseMs = 0)
        assertEquals(listOf(Segment("Раз.", breakMs = 500), Segment("Два.")), s)
    }

    @Test fun pauseMarkerThroughReplacement() {
        val r = Replacements.parse(listOf("*** = {pause:800}"))
        val s = Pipeline.plan("Раз. *** Два.", d, sentencePauseMs = 0, paragraphPauseMs = 0, replacements = r)
        assertEquals(listOf(Segment("Раз.", breakMs = 800), Segment("Два.")), s)
    }

    @Test fun pauseMarkerOverflowClampedTo10000() {
        val s = Pipeline.plan("Раз.{pause:99999}Два.", d, sentencePauseMs = 0, paragraphPauseMs = 0)
        assertEquals(listOf(Segment("Раз.", breakMs = 10000), Segment("Два.")), s)
    }

    @Test fun severalSentencesInPieceBeforeMarker() {
        val s = Pipeline.plan("Раз. Два.{pause:500}Три.", d, sentencePauseMs = 0, paragraphPauseMs = 0)
        assertEquals(listOf(Segment("Раз."), Segment("Два.", breakMs = 500), Segment("Три.")), s)
    }

    @Test fun pauseMarkerAtEndOfSegmentDoesNotDuplicateText() {
        // финальный fix-раунд п.4: пустой кусок после {pause:N} в конце сегмента раньше добавлял
        // весь исходный сегмент (с текстом и неразобранным маркером) ещё раз.
        val s = Pipeline.plan("<speak>Привет.{pause:300}<break time=\"200ms\"/>Пока.</speak>", d, 0, 0)
        assertEquals(1, s.count { it.text == "Привет." })
    }

    @Test fun pauseMarkerAtParagraphEndKeepsParagraphPause() {
        // финальный fix-раунд п.11: {pause:N} на конце абзаца — маркер про паузу предложения
        // (ruling), но пауза абзаца и флаг paragraph должны сохраниться, а не потеряться.
        val s = Pipeline.plan("Раз.{pause:300}\n\nДва.", d, sentencePauseMs = 100, paragraphPauseMs = 500)
        assertEquals(listOf(Segment("Раз.", breakMs = 800, paragraph = true), Segment("Два.", breakMs = 100)), s)
    }

    @Test fun directSpeechDashAndQuoteDetected() {
        // Splitter режет по «!»; «— сказал он.» — тире + строчная, это автор, не реплика.
        // ««Тише», — шепнул кто-то.» — реплика и авторская часть отдельными сегментами.
        val s = Pipeline.plan("Он вошёл. — Привет! — сказал он. «Тише», — шепнул кто-то.", d, 0, 0)
        assertEquals(listOf("Он вошёл.", "— Привет!", "— сказал он.", "«Тише»,", "шепнул кто-то."), s.map { it.text })
        assertEquals(listOf(false, true, false, true, false), s.map { it.speech })
    }

    @Test fun authorInsertInsideDirectSpeech() {
        // «— Пойдём, — сказал он, — нам пора.» → реплика / автор / реплика; пауза предложения и
        // флаг абзаца — только у последнего куска.
        val s = Pipeline.plan("— Пойдём, — сказал он, — нам пора.\n\nОн встал.", d, sentencePauseMs = 100, paragraphPauseMs = 500)
        assertEquals(listOf("— Пойдём,", "сказал он,", "нам пора.", "Он встал."), s.map { it.text })
        assertEquals(listOf(true, false, true, false), s.map { it.speech })
        assertEquals(listOf(0, 0, 600, 100), s.map { it.breakMs })
        assertEquals(listOf(false, false, true, false), s.map { it.paragraph })
    }

    @Test fun dashInsideDirectSpeechIsNotAuthorInsert() {
        // Перед авторской вставкой стоит знак («— Пойдём, — сказал»), перед тире внутри речи — нет.
        val s = Pipeline.plan("— Нам пора — уже поздно. — Да? — удивился он. — Ну — пошли.", d, 0, 0)
        assertEquals(listOf("— Нам пора — уже поздно.", "— Да?", "— удивился он.", "— Ну — пошли."), s.map { it.text })
        assertEquals(listOf(true, true, false, true), s.map { it.speech })
    }

    @Test fun replyContinuesAcrossSentencesInParagraph() {
        // Реплика из нескольких предложений в одном абзаце: второе без тире — продолжение речи,
        // авторский хвост рвёт цепочку, дальше снова автор. Новый абзац цепочку не наследует.
        val s = Pipeline.plan("— Привет. Как дела? — сказал он. Потом ушёл.\n\nНастала тишина.", d, 0, 0)
        assertEquals(listOf("— Привет.", "Как дела?", "— сказал он.", "Потом ушёл.", "Настала тишина."), s.map { it.text })
        assertEquals(listOf(true, true, false, false, false), s.map { it.speech })
        // Кавычки: закрывающая «»» кончает реплику.
        val q = Pipeline.plan("«Привет. Как дела?» — спросил он. Потом ушёл.", d, 0, 0)
        assertEquals(listOf(true, true, false, false), q.map { it.speech })
    }

    /** Плеер читает абзац с любого предложения: речь и автор те же, что при чтении с начала. */
    @Test fun replyOpenKeepsSpeechFromAnySentence() {
        val rules = Rules()
        fun open(before: String) = Pipeline.replyOpen(before, d, Replacements.parse(emptyList()), rules, ru.kost.ruvoice.text.Layers.RU, d.allowed)
        var inside = 0
        for (t in listOf("— Привет. Как дела? Давно не виделись! — сказал он. Потом ушёл. Дверь хлопнула.",
            "«Привет. Как дела?» — спросил он. Потом ушёл.", "«Я приду. Жди.» Она молчала. Было тихо.",
            "— Пойдём, — сказал он, — нам пора. Все уже ушли. — Куда? — спросила она. Он молчал.",
            "Он встал. — Мне пора. Уже темно. Поезд ждать не будет.", "Он вышел. Дверь хлопнула. Стало тихо.")) {
            val whole = Pipeline.plan(t, d, 0, 0).map { it.text to it.speech }
            for (from in ru.kost.ruvoice.player.Sentences.starts(t, rules, ru.kost.ruvoice.text.Layers.RU).drop(1)) {
                val cont = open(t.substring(0, from))
                val rest = Pipeline.plan(t.substring(from), d, 0, 0, replyOpen = cont).map { it.text to it.speech }
                assertEquals("$t с $from", whole.takeLast(rest.size), rest)
                if (cont) inside++
            }
        }
        assertTrue("реплик с середины $inside", inside >= 5)
        assertEquals("без параметра как раньше", listOf(false), Pipeline.plan("Как дела?", d, 0, 0).map { it.speech })
        assertEquals("другой абзац реплику не продолжает", listOf(true, false), Pipeline.plan("Как дела?\nОн ушёл.", d, 0, 0, replyOpen = true).map { it.speech })
        // чтение продолжается посреди предложения (сбой синтеза): сразу за тире автора и за вторым тире
        assertEquals(listOf(true, false, true), listOf("— Пойдём,", "— Пойдём, — ", "— Пойдём, — сказал он, — ").map(::open))
        assertEquals("новая строка", false, open("— Пойдём.\n"))
        assertEquals("правило выключено", false, Pipeline.replyOpen("— Пойдём.", d, Replacements.parse(emptyList()), rules.with("speech", false), ru.kost.ruvoice.text.Layers.RU, d.allowed))
        assertEquals("битый тег до места", false, open("<speak>— Да.<break time=\"9999999999999999999999s\"/> Нет."))
    }

    @Test fun replyWithoutDashDetectedByAuthorTail() {
        // Читалка отдаёт по предложению: «Как дела? — спросил он.» приходит без начала реплики.
        // Авторская вставка (знак + « — » + строчная) или авторский хвост следом — признак речи.
        assertEquals(listOf(true, false), Pipeline.plan("Как дела? — спросил он.", d, 0, 0).map { it.speech })
        assertEquals(listOf(true, false, true), Pipeline.plan("Как дела, — спросил он, — всё хорошо?", d, 0, 0).map { it.speech })
        assertEquals(listOf(false, false), Pipeline.plan("Он вышел. Дверь хлопнула.", d, 0, 0).map { it.speech })
    }

    @Test fun dashInsideWordIsNotSpeech() {
        val s = Pipeline.plan("Дефис-внутри слова.", d, 0, 0)
        assertEquals(listOf(false), s.map { it.speech })
    }

    @Test fun ssmlDirectSpeechDetectedBySameCriterion() {
        val s = Pipeline.plan("<speak>— Реплика.</speak>", d, 0, 0)
        assertEquals(listOf(true), s.map { it.speech })
    }

    // TalkBack при посимвольной навигации/эхе ввода шлёт запрос из одной буквы — читаем её по имени.
    @Test fun loneLetterRequestIsSpelled() {
        fun first(t: String, rules: Rules = Rules()) = Pipeline.plan(t, d, 0, 0, rules = rules).single().text
        assertEquals("б+ээ.", first("б"))   // в конце фразы зажим хвоста: гласную удваиваем
        assertEquals("б+ээ.", first(" Б. "))
        assertEquals("прописная буква в+э", first("прописная буква В."))
        assertEquals("м+ягкий знак", first("ь"))
        assertEquals("б+ии.", first("b"))
        assertEquals("у+ай.", first("Y"))
        assertEquals("з+эдд, заглавная", first("Заглавная Z"))
        assertEquals("в+э.", first("в"))
        assertEquals("ч+ээ.", first("Ч"))
        assertEquals("ч+э, заглавная", first("Ч Заглавная"))
        assertEquals("— +ы", first("Ы"))
        assertEquals("прописная буква +ы", first("прописная буква Ы."))   // со словами вокруг — обычное имя
        assertEquals("ц+э, заглавная", first("Ц Заглавная"))   // Jieshuo
        assertEquals("+и краткое, заглавная буква", first("Й, заглавная буква"))
        assertEquals("п+э, заглавная", first("Заглавная П"))   // имя буквы вперёд
        assertEquals("+ы, заглавная буква", first("заглавная буква Ы"))
        assertEquals("в заглавной роли", first("в заглавной роли"))
        assertEquals("+ээр.", first("р"))   // «+эр» модель читает «р»
        assertEquals("прописная буква +энн", first("прописная буква Н."))
        assertEquals("+эмм.", first("м"))
        assertEquals("+эмм.", first("m"))    // латинские M и N — как русские М и Н
        assertEquals("+энн.", first("N"))
        assertEquals("у+ай.", first("y"))    // /waɪ/: ударение на «ай», не «У́-ай»
        assertEquals("з+эдд.", first("Z"))    // «з+ед» модель читает «зет»
        assertEquals("у+ай.", first("y , "))   // символ под курсором у Jieshuo — с запятой (21.12.2026); было «й»
        assertEquals("д+абл ю", first("w , "))
        assertEquals("удаление, у+ай, заглавная", Pipeline.plan("Удаление заглавная Y", d, 0, 0, rules = Rules().screenReader()).single().text)
        // внутри текста «в» — предлог, не трогаем
        assertEquals("в 1917 году.", first("в 1917 году."))
        assertEquals("б", first("б", Rules(off = setOf("letter_name"))))
    }
    // одиночный знак, которого нет в алфавите модели, — по имени, а не тишина
    @Test fun loneSymbolRequestIsNamed() {
        fun first(t: String, rules: Rules = Rules()) = Pipeline.plan(t, d, 0, 0, rules = rules).single().text
        assertEquals("решётка", first("#"))
        assertEquals("стрелка вправо", first(" → "))
        assertEquals("#", first("#", Rules(off = setOf("letter_name"))))
    }
    @Test fun fastStartCutsOnlyFirstSegment() {
        val long = "Поздним вечером старый смотритель запер тяжёлые ворота, пошёл вдоль стены, а потом долго стоял у окна и смотрел, как гаснут огни в деревне за рекой, где его никто не ждал."
        val text = "$long\n$long"
        val off = Pipeline.plan(text, d, 100, 300)
        assertEquals(2, off.size)
        val on = Pipeline.plan(text, d, 100, 300, rules = Rules(off = setOf("fast_start")))
        assertEquals(3, on.size)
        assertEquals(Segment("Поздним вечером старый смотритель запер тяжёлые ворота, пошёл вдоль стены"), on[0])
        assertEquals(Segment(long.substring(on[0].text.length + 2), breakMs = 400, paragraph = true), on[1])
        assertEquals(off[1], on[2])
    }

    /** Длинный сегмент - головой и хвостом: слова те же и в том же порядке, пауза и абзац у хвоста. */
    @Test fun headFirst() {
        val s = "ночь прошла тихо и без ветра, ".repeat(10).trim(' ', ',') + "."
        val all = listOf(Segment("Да.", breakMs = 100), Segment(s, breakMs = 400, paragraph = true, speech = true), Segment("Нет."))
        val cut = Pipeline.headFirst(all, 1)
        assertEquals(4, cut.size); assertEquals(all[0], cut[0]); assertEquals(all[2], cut[3])
        assertTrue("${cut[1].text.length}", cut[1].text.length in 50..150)
        assertEquals(Segment(cut[1].text, speech = true), cut[1]); assertEquals(all[1].copy(text = cut[2].text), cut[2])
        assertEquals(s, cut[1].text + ", " + cut[2].text)
        for (one in listOf(Segment("Коротко."), Segment(s.take(200)), Segment(s, en = true), Segment("{prosody:1:1}$s"), Segment("а".repeat(300))))
            assertEquals(listOf(one), Pipeline.headFirst(listOf(one), 0))
        assertEquals(all, Pipeline.headFirst(all, 3))
    }

    /** Сноска посреди реплики: читается отдельно, а реплика за ней остается репликой. */
    @Test fun asides() {
        val t = "— Я видел замок Сноска. Дом. Конец сноски. , и он горит, — сказал он. — Да. Сноска. Два. »."
        fun at(from: String, to: String, i: Int = 0) = t.indexOf(from, i)..t.indexOf(to, i) + to.length - 1
        val notes = listOf(at("Сноска", "Конец сноски."), at("Сноска", "Два.", t.indexOf("Да.")))
        val firsts = ArrayList<Boolean>()
        val all = Pipeline.withAsides(t, notes, null) { s, before, first ->
            firsts += first; Pipeline.plan(s, d, 0, 0, replyOpen = before != null && Pipeline.replyOpen(before, d, Replacements.parse(emptyList()), Rules(), ru.kost.ruvoice.text.Layers.RU, d.allowed))
        }
        assertEquals("Сноска. Дом. Конец сноски. Сноска. Два.", all.filter { it.aside }.joinToString(" ") { it.text })
        val book = all.filter { !it.aside }
        assertEquals("и он горит, сказал он. — Да.", book.drop(1).joinToString(" ") { it.text })
        assertEquals(listOf("— Я видел замок" to true, "и он горит," to true, "сказал он." to false, "— Да." to true), book.map { it.text to it.speech })
        assertEquals(listOf(true, false, false, false), firsts)
        // сноска в начале, в конце и без текста вокруг; границы за краем не роняют
        fun parts(s: String, vararg r: IntRange) = Pipeline.withAsides(s, r.asList(), null) { x, _, _ -> listOf(Segment(x.trim())) }.map { it.text to it.aside }
        assertEquals(listOf("Раз." to true, "Два." to false), parts("Раз. Два.", 0..3)); assertEquals(listOf("Раз." to false, "Два." to true), parts("Раз. Два.", 4..99))
        assertEquals(listOf("Раз." to true), parts("Раз.", 0..3)); assertEquals(listOf("Раз." to false), parts("Раз."))
    }

    @Test fun screenReaderFastStartByDefault() {
        // сообщение из чата без точек — у чтеца первый кусок режется по запятой, у книг по умолчанию нет
        val msg = "Иван Петров, ребята кто знает где можно купить нормальный зарядник для редми ноут тринадцать а то мой сдох вчера, 19:05"
        assertEquals(1, Pipeline.plan(msg, d, 0, 0).size)
        val sr = Pipeline.plan(msg, d, 0, 0, rules = Rules().screenReader())
        assertEquals(listOf(Segment("Иван Петров"), Segment(msg.substringAfter(", "))), sr)
    }

    @Test fun fastStartCountsModelLength() {
        val sr = Rules().screenReader()
        // ссылка: 89 символов исходного текста, для модели 215 — голова до ссылки
        val link = "Иван Петров, Смотрите https://t.me/c/1234567890/98765?thread=4321 тут всё написано, 19:05"
        val a = Pipeline.plan(link, d, 0, 0, rules = sr)
        assertEquals("Иван Петров", a.first().text)
        // хвост для модели длиннее предела чтеца (200) — режется ещё по запятой, но весь на месте
        assertEquals(listOf("Смотрите https://t.me/c/1234567890/98765?thread=4321 тут всё написано", "19:05"), a.drop(1).map { it.text })
        // число: голова без длинного кода
        val num = "Иван Петров, ваш код 4815162342 номер заказа 20260927000123, 19:05"
        assertEquals("Иван Петров", Pipeline.plan(num, d, 0, 0, rules = sr).first().text)
        // эмодзи
        val old = Emoji.shared
        Emoji.shared = File(TestData.root(), "app/src/main/assets/emoji_ru.tsv").bufferedReader().useLines { Emoji(it) }
        try {
            val emo = "Иван Петров, 😂😂😂 ну вы даёте 👍🔥❤️🎉🙏😎🤣😭💯 молодцы, 19:05"
            assertEquals("Иван Петров", Pipeline.plan(emo, d, 0, 0, rules = sr).first().text)
        } finally { Emoji.shared = old }
        // короткая фраза без раздувания и одна ссылка без пробелов — как были
        assertEquals(1, Pipeline.plan("Кнопка, Назад", d, 0, 0, rules = sr).size)
        assertEquals(1, Pipeline.plan("https://t.me/c/1234567890/98765", d, 0, 0, rules = sr).size)
    }

    @Test fun fastStartLeavesShortFirstSegment() {
        val on = Pipeline.plan("Раз. Два!", d, 100, 0, rules = Rules(off = setOf("fast_start")))
        assertEquals(listOf(Segment("Раз.", breakMs = 100), Segment("Два!", breakMs = 100)), on)
    }


    @Test fun englishPhraseBecomesOwnSegment() {
        val t = "Он сказал: «I don't know what you mean», и ушёл. Потом вернулся."
        val s = Pipeline.plan(t, d, 100, 0, englishWords = 1)
        // на стыках со знаком — пауза запятой (по умолчанию 100 мс)
        assertEquals(listOf(
            Segment("Он сказал: «", breakMs = 100), Segment("I don't know what you mean", breakMs = 100, en = true), Segment("», и ушёл.", breakMs = 100),
            Segment("Потом вернулся.", breakMs = 100)), s)
        // без движка для английского — как раньше
        assertEquals(2, Pipeline.plan(t, d, 100, 0).size)
    }

    @Test fun englishSentenceKeepsPauseAndParagraph() {
        val s = Pipeline.plan("Эпиграф.\nHello, world!\nДальше.", d, 0, 300, englishWords = 1)
        assertEquals(listOf(Segment("Эпиграф.", breakMs = 300, paragraph = true), Segment("Hello, world!", breakMs = 300, paragraph = true, en = true),
            Segment("Дальше.")), s)
    }

    @Test fun punctuationOnlyPieceDropped() {
        val s = Pipeline.plan("«Nice to meet you», — сказала она.", d, 0, 0, englishWords = 1)
        assertEquals(listOf("Nice to meet you" to true, "сказала она." to false), s.map { it.text to it.en })
    }

    @Test fun letterEchoWithActionWord() {
        fun first(t: String) = Pipeline.plan(t, d, 0, 0, rules = Rules().screenReader()).single().text
        assertEquals("удаление, +ээр, заглавная", first("Удаление заглавная Р"))
        assertEquals("удаление, +ээр, заглавная", first("Удаление Р заглавная"))
        assertEquals("удаление, +ээр.", first("Удаление р"))
        assertEquals("+ээр, удалено", first("р удалено"))                         // Jieshuo msg_deleted
        assertEquals("+ээр, заглавная буква, удалено", first("Р Заглавная буква Р удалено"))  // upper_case_format
        assertEquals("удаление, в+э.", first("Удаление в"))                       // буква, не предлог: других слов нет
        assertEquals("удаление, в+э, заглавная", first("Удаление заглавная В"))
        assertEquals("удаление, — +ы", first("Удаление ы"))
        assertEquals("удаление, ч+ээ.", first("Удаление ч"))
        assertEquals("удаление, +ар, заглавная", first("Удаление заглавная R"))
        // шаблоны TalkBack
        assertEquals("текст, +ээр, прописная буква, удален", first("Текст прописная буква Р. удален."))
        assertEquals("вставлен текст, +ээр.", first("Вставлен текст \"р\""))
        assertEquals("+ээр, буква, удалена", first("Буква \"р\" удалена."))
        // удалённый знак — по имени
        assertEquals("удаление, запятая", first("Удаление ,"))
        assertEquals("текст, запятая, удален", first("Текст \",\" удален."))
        assertEquals("удаление, решётка", first("Удаление #"))
        // точка в конце фразы — не удалённый знак
        assertEquals("Текст удален.", first("Текст удален."))
        // обычный текст не трогаем
        assertEquals("Удаление в два этапа.", first("Удаление в два этапа."))
        assertEquals("Удаление файла Р.", first("Удаление файла Р."))
        // выключено правило — как раньше
        assertEquals("Удаление заглавная Р", Pipeline.plan("Удаление заглавная Р", d, 0, 0, rules = Rules().screenReader().with("letter_name", false)).single().text)
        // книги и приложения — только по тумблеру
        assertEquals("Удаление заглавная Р", Pipeline.plan("Удаление заглавная Р", d, 0, 0).single().text)
        assertEquals("удаление, +ээр, заглавная", Pipeline.plan("Удаление заглавная Р", d, 0, 0, rules = Rules().with("letter_echo_all", true)).single().text)
    }

    @Test fun englishJoinPauses() {
        // без знака на стыке — короткая пауза, со знаком — переданная (пауза запятой)
        val s = Pipeline.plan("Открыл Microsoft Word на iPhone, потом закрыл.", d, 0, 0, englishWords = 1, englishJoinMs = 150)
        assertEquals(listOf("Открыл" to 60, "Microsoft Word" to 60, "на" to 60, "iPhone" to 150, "потом закрыл." to 0),
            s.map { it.text to it.breakMs })
        // пауза выброшенного обрывка из знаков уходит соседу
        val q = Pipeline.plan("«Nice to meet you», — сказала она.", d, 0, 0, englishWords = 1, englishJoinMs = 150)
        assertEquals(listOf(150, 0), q.map { it.breakMs })
    }

    @Test fun latinLetterEchoStaysRussianNamed() {
        // набор по буквам: одиночная латинская буква и эхо с ней — имя буквы русским голосом, не другому движку
        val sr = Rules().screenReader()
        assertEquals(listOf("+ар." to false), Pipeline.plan("r", d, 0, 0, rules = sr, englishWords = 1).map { it.text to it.en })
        assertEquals(listOf("удаление, +ар, заглавная" to false), Pipeline.plan("Удаление заглавная R", d, 0, 0, rules = sr, englishWords = 1).map { it.text to it.en })
    }

    /** sr_link_word: разрез (быстрый старт, предел куска чтеца) не должен приходиться внутрь адреса —
     * иначе в модель уйдёт «ссылка» с обрывком сайта, а хвост адреса прочитается по частям. */
    @Test fun linkWordNotCutInsideUrl() {
        val pad = "Привет смотри что я нашёл вчера вечером когда искал новые голоса для телефона и читалки"
        val cases = listOf(
            "$pad https://example.com/list?ids=1,2,3,4,5&sort=asc,desc там всё есть",
            "https://example.com/" + "a".repeat(260) + " вот",
            "$pad www.ya.ru/page,part,two и ещё https://github.com/x/y,z потом",
            "раз,два,три https://t.me/c/123,456/789 и " + "очень длинное сообщение без точек ".repeat(10),
        )
        for (srMax in listOf(100, 200)) for (msg in cases) {
            val r = Rules(off = setOf("sr_link_word"), srMaxLen = srMax).screenReader()
            val segs = Pipeline.plan(msg, d, 0, 0, rules = r)
            val model = segs.map { Normalizer.prepare(Marks.parse(it.text, 0).text, d.allowed, r) }
            // куски вместе — слово в слово как всё сообщение без разрезов: адрес нигде не порван
            fun words(t: String) = t.split(Regex("[^\\p{L}\\d+]+")).filter { it.isNotEmpty() }
            assertEquals("[$srMax] $msg", words(Normalizer.prepare(msg, d.allowed, r)), words(model.joinToString(" ")))
            assertEquals(msg, Regex("https?://|www\\.").findAll(msg).count(), model.sumOf { Regex("ссылка").findAll(it).count() })
            assertTrue(model.joinToString(" "), model.none { it.contains("слэш") || it.contains("аааа") })
            assertTrue(segs.size > 1)
        }
    }

    /** Предел куска чтеца меряется текстом для модели: ссылка и числа раздуваются, кусок режется раньше. Книги — по исходнику. */
    @Test fun srMaxLenMeasuredAfterNormalization() {
        val msg = "Привет смотри что нашёл вчера вечером https://github.com/snakers4/silero-models/issues?page=2 😀😀 " +
            "там пишут что новая версия читает быстрее и лучше а ещё можно настроить профили для книг и для чтеца так что попробуй " +
            "обязательно и напиши мне своё мнение про вариант номер 12345 когда будет время"
        val r = Rules(off = setOf("sr_fast_start"), srMaxLen = 200).screenReader()
        fun model(t: String, rr: Rules) = Normalizer.prepare(Marks.parse(t, 0).text, d.allowed, rr)
        val sr = Pipeline.plan(msg, d, 0, 0, rules = r)
        assertTrue(sr.all { model(it.text, r).length <= 200 })
        // книги: по исходнику, как было (предел 200 для сравнения)
        val parts = Rules(setOf("link_domain"), maxLen = 200) // ссылка по частям — длинная
        val books = Pipeline.plan(msg, d, 0, 0, rules = parts)
        assertTrue(books.any { model(it.text, parts).length > 200 })
    }

    /** Словарь и список пользователя 26.12.2026: фразы и правила системного списка. */
    @Test fun userList2612() {
        val r = Replacements.parse(File(TestData.root(), "app/src/main/assets/dicts/replace/Системный.txt").readLines())
        for ((text, want) in listOf(
            "Мы готовы к большим тратам." to "больш+им тратам", "С большим количеством камня." to "Больш+им количеством", "Это грозит большими неприятностями." to "больш+ими неприятностями",
            "Веди!" to "вед+и!", "– Веди, – сказал он." to "вед+и,", "Он велел: – Веди давай." to "вед+и", "Хорошо, веди нас." to "вед+и нас",
            "Доктора не смогли его спасти." to "Доктор+а не смогли", "Семь стрелок и две стрелки." to "стр+елок", "Стрелок лежал." to "Стрел+ок лежал", "Без брони туда лучше не ходить." to "брон+и туда",
            "Она стоит месячной зарплаты." to "ст+оит месячной", "Вы их не отловите." to "отл+овите", "Позади ворота захлопнулись." to "вор+ота", "Я видел Боба и Юну. Юна ушла." to "Б+оба",
            "В бухгалтерии работает бухгалтер." to "бугалт+ерии работает буг+алтер", "Аппаратом и аппаратурой." to "апар+атом и апарат+урой", "Два шеф-повара." to "шефп+овара", "До тех пор." to "дот+ех пор",
            "Стрелки показывали полночь." to "стр+елки показывали", "Шота взял шота." to "Шот+а взял")) r.apply(text).let { assertTrue("$text -> $it", it.contains(want, ignoreCase = true)) }
        for (text in listOf("С ещё большим количеством камня.", "Гораздо большими проблемами.", "С большим риском, чем вчера.", "Буки, веди, глаголь.", "Мы с Веди пошли.", "Слова доктора не смогли помочь.", "Три боба и бобу.", "Новый стрелок стоит у дома."))
            r.apply(text).let { assertTrue("$text -> $it", Regex("больш\\+|вед\\+|доктор\\+|б\\+об|стр\\+ел|ст\\+оит", RegexOption.IGNORE_CASE).find(it) == null) }
    }

    /** Список с форума 02.01.2027: директора нет, первоуровневые, Паша. */
    @Test fun userList0201() {
        val r = Replacements.parse(File(TestData.root(), "app/src/main/assets/dicts/replace/Системный.txt").readLines())
        for ((text, want) in listOf(
            "Охрана на месте, а директора нигде рядом не видно." to "дир+ектора", "Ни завуча, ни директора в кабинете не было." to "дир+ектора", "Странно, директора нет." to "дир+ектора",
            "Стая первоуровневых крыс." to "перво+уровневых", "Среднеуровневый моб." to "Средне+уровневый", "Безуровневая модель." to "+уровневая",
            "Трехуровневый дом." to "Трёх+уровневый", "Пять четырёхуровневых домов." to "четырёх+уровневых", "Двадцатитрехуровневый маг." to "Двадцатитрёх+уровневый",
            "Мы с Пашей пошли." to "П+ашей", "Паша ушёл." to "П+аша", "Он увидел Пашу." to "П+ашу", "Маму, Пашу и Колю." to "П+ашу"))
            assertTrue("$text -> ${r.apply(text)}", want in r.apply(text))
        for (text in listOf("Директора школ собрались.", "Директора заводов не приехали.", "А директора, как нам сказали, не было.", "Султан созвал всех пашей.", "Это Карим-Паша.", "Пашу как лошадь.", "Ох. — Пашу с утра.", "Он ответил: «Пашу как вол».", "«Кто здесь?» — Пашу! — крикнул он.", "«кавычки открываются, Пашу как вол».", "Он живёт на уровне моря."))
            assertFalse("$text -> ${r.apply(text)}", Regex("дир\\+ект|п\\+аш|\\+уровн", RegexOption.IGNORE_CASE).containsMatchIn(r.apply(text)))
    }

    /** Список с форума 28.12.2026: цена, «дома ждали», «лишить руки», вводное «допустим». */
    @Test fun userList2812() {
        val lines = File(TestData.root(), "app/src/main/assets/dicts/replace/Системный.txt").readLines()
        for (l in lines) if (l.startsWith("~")) Regex(l.substring(1).substringBeforeLast(" = "))   // битое правило приложение бросает молча
        val r = Replacements.parse(lines)
        for ((text, want) in listOf(
            "Он стоит пять тысяч долларов." to "ст+оит пять", "Билет стоит 300 рублей." to "ст+оит 300", "Земля стоит больше полутора миллионов." to "ст+оит больше", "Стоит он недёшево." to "Ст+оит он",
            "Такая ошибка стоит жизни." to "ст+оит жизни", "Хлопок едва не стоит гоблину жизни." to "ст+оит гоблину", "Лодка стоит колоссальных денег." to "ст+оит колоссальных", "Он один стоит сотни бойцов." to "ст+оит сотни",
            "Башня стоит тысячу лет." to "сто+ит тысячу", "Она стоит здесь уже триста лет." to "сто+ит здесь",
            "Его дома ждали." to "д+ома ждали", "Дома меня уже ждёт жена." to "Д+ома меня", "А дома Сашу уже ждали мама и папа." to "д+ома Сашу", "Дома нас встретили с цветами." to "Д+ома нас",
            "Взрыв лишил его руки." to "рук+и", "Ты лишишься головы!" to "голов+ы", "Они лишили врага ноги." to "ног+и", "Наказывали лишением бороды." to "бород+ы", "Их лишили воды." to "вод+ы",
            "Но допустим." to "доп+устим", "Возьмём пример: допустим, вы ушли." to "доп+устим", "— Допустим, это так." to "Доп+устим", "Он открыл дверь их номера." to "н+омера",
            "Он поднял обе руки." to "рук+и", "Обе её сестры ушли." to "сестр+ы", "Две оплывшие свечи горели." to "свеч+и", "Расцеловал в обе щеки." to "щек+и", "Можно и ноги лишиться." to "ног+и", "Стоять вдоль стены." to "стен+ы",
            "Дурак что-ли?" to "Дурак что ли?", "Стрелять не в кого." to "н+евкого.", "Идти не к кому." to "н+еккому.", "Говорить не о чем." to "н+еочем.", "Не с кем и не перед кем." to "Н+ескем и н+епередкем")) r.apply(text).let { assertTrue("$text -> $it", it.contains(want)) }
        for (text in listOf("Бартер допустим.", "Риск вполне допустим.", "На кону стоит 1 миллион долларов.", "Здесь стоит пять тысяч солдат.", "Тут стоит вопрос жизни и смерти.", "Он стоит на пороге жизни.", "На столе стоит бутылка вина.",
            "Великие дома ждут, когда мы ошибёмся.", "Она выучила все дома и ждала.", "Дома встречались всё реже.", "Лишённые волос головы блестели.", "Он лишил древние семьи их символов.", "Она набрала номера телефонов.",
            "Через три минуты щеки покраснели.", "Обе кусали губы.", "По обе стороны дороги.", "Руки лишились подвижности.", "Не в кого-то конкретного.", "Да не в кого попало!", "Ну, ладно, не к кому угодно.", "Речь не о чем-то важном.", "Обратился он не к кому иному, как к ней."))
            r.apply(text).let { assertTrue("$text -> $it", Regex("ст\\+оит|д\\+ома|доп\\+устим|голов\\+ы|семь\\+и|рук\\+и|щек\\+и|губ\\+ы|сторон\\+ы|н\\+омера|н\\+е").find(it) == null) }
    }
}
