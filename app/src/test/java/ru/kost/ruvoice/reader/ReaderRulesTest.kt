package ru.kost.ruvoice.reader

import org.junit.Assert.*
import org.junit.Test
import ru.kost.ruvoice.R
import ru.kost.ruvoice.book.*
import ru.kost.ruvoice.player.BookEntry
import ru.kost.ruvoice.player.Killed
import ru.kost.ruvoice.player.LiveState
import ru.kost.ruvoice.player.Place
import ru.kost.ruvoice.player.Trouble
import java.util.Locale

class ReaderRulesTest {
    private fun page(a: Int, b: Int) = Page(0, PageSpan(0, 0, 0, 1), a, b)
    private fun state(offset: Int, playing: Boolean, sentence: IntRange? = null, slept: IntRange? = null) =
        LiveState("u", offset, offset, sentence, 0, playing, 1f, slept = slept)

    @Test fun wordStartInsideWordAndNumber() {
        val t = "Ну, кто-то в 2026 году"
        fun at(k: Int) = ReaderRules.wordStart(t, k)
        assertEquals(4, at(4)); assertEquals(4, at(9)); assertEquals("пробел - не прошлое слово", 10, at(10))
        assertEquals(13, at(16)); assertEquals(0, at(0)); assertEquals(t.length, at(t.length))
    }

    @Test fun pageShowsVoice() {
        val p = page(100, 200)
        assertTrue(ReaderRules.onPage(p, state(100, true)))
        assertFalse("конец страницы не включается", ReaderRules.onPage(p, state(200, true)))
        assertFalse("читается начало предложения с прошлой страницы", ReaderRules.onPage(p, state(90, true, 90..130)))
        assertFalse("и на паузе листаем к началу", ReaderRules.onPage(p, state(90, false, 90..130)))
        assertTrue("но кусок предложения виден", ReaderRules.partly(p, state(90, false, 90..130)))
        assertFalse(ReaderRules.onPage(p, state(90, false, 60..99)))
        assertFalse(ReaderRules.onPage(p, state(200, false, 200..230)))
    }

    /** "Играть" на паузе: листали и места голоса на странице нет - с нее, иначе со слова. */
    @Test fun playReadsVisiblePage() {
        val p = page(100, 200); val far = state(20, false, 20..60)
        assertTrue(ReaderRules.playsPage(p, far, follow = false))
        assertFalse("страница идет за голосом", ReaderRules.playsPage(p, far, follow = true))
        assertFalse("идет чтение, кнопка - пауза", ReaderRules.playsPage(p, state(20, true, 20..60), follow = false))
        assertFalse("место голоса на странице", ReaderRules.playsPage(p, state(150, false, 140..170), follow = false))
        assertFalse("предложение началось на прошлой", ReaderRules.playsPage(p, state(90, false, 90..130), follow = false))
        assertFalse("страницы на экране нет", ReaderRules.playsPage(null, far, follow = false))
        assertFalse("книги в плеере нет", ReaderRules.playsPage(p, far.copy(uri = null), follow = false))
        // уснул и листал: решает страница, но начало проспанного на ней - еще не "далеко"
        val slept = state(900, false, 900..950, 300..900).copy(asleep = true)
        assertTrue(ReaderRules.playsPage(p, slept, follow = false))
        assertFalse(ReaderRules.playsPage(page(250, 350), slept, follow = false))
    }

    /** Кнопка возврата поверх текста: всегда, только при озвучке, никогда. */
    @Test fun returnButtonPops() {
        assertEquals(listOf(true, true, false), (0..2).map { ReaderRules.pops(it, playing = true) })
        assertEquals(listOf(true, false, false), (0..2).map { ReaderRules.pops(it, playing = false) })
    }

    /** Уведомления: один раз, на Android 13+, пока не разрешены; в тестах окна нет. */
    @Test fun notificationsAskedOnce() {
        assertTrue(ReaderRules.asksNotify(33, granted = false, asked = false, muted = false))
        assertFalse(ReaderRules.asksNotify(32, granted = false, asked = false, muted = false))
        assertFalse(ReaderRules.asksNotify(35, granted = true, asked = false, muted = false))
        assertFalse("отказали", ReaderRules.asksNotify(35, granted = false, asked = true, muted = false))
        assertFalse(ReaderRules.asksNotify(35, granted = false, asked = false, muted = true))
    }

    @Test fun afterTimerScreenGoesToSleptStart() {
        val s = state(900, false, 900..950, 300..900).copy(asleep = true)
        assertTrue(ReaderRules.asleep(s)); assertEquals(300, ReaderRules.place(s))
        assertTrue(ReaderRules.onPage(page(250, 350), s))
        assertFalse("страница остановки - еще не начало проспанного", ReaderRules.onPage(page(880, 1000), s))
        val chosen = state(500, false, 500..550, 300..900)
        assertFalse("место выбрал человек", ReaderRules.asleep(chosen)); assertEquals(500, ReaderRules.place(chosen))
        assertFalse(ReaderRules.asleep(state(900, true, null, 300..900)))
        assertFalse(ReaderRules.asleep(state(900, false)))
        // ушли и вернулись: play читает отсюда, на экране то же место, а выбор остается
        val again = state(900, false, 900..950, 300..900)
        assertTrue(ReaderRules.asleep(again)); assertEquals(900, ReaderRules.place(again))
        assertTrue(ReaderRules.onPage(page(880, 1000), again))
    }

    /** Старая причина тишины при начатом чтении не в счет, новая - видна. */
    @Test fun troubleWhilePlaying() {
        val silent = state(10, false); val starting = state(10, true); val sounds = starting.copy(wordEnd = 14)
        for (t in Trouble.entries) assertEquals(t, ReaderRules.trouble(silent.copy(trouble = t)))
        for (t in Trouble.entries) assertEquals(if (t == Trouble.SLOW) t else null, ReaderRules.trouble(starting.copy(trouble = t)))
        for (t in Trouble.entries) assertEquals(if (t == Trouble.SLOW || t == Trouble.VOICE || t == Trouble.OTHER_VOICE) t else null, ReaderRules.trouble(sounds.copy(trouble = t)))
    }

    @Test fun numbers() {
        assertEquals("1,25", ReaderRules.tempo(1.25f, Locale("ru"))); assertEquals("1.25", ReaderRules.tempo(1.25f, Locale.ENGLISH))
        assertEquals("1", ReaderRules.tempo(1f, Locale("ru"))); assertEquals("0,95", ReaderRules.tempo(0.95f, Locale("ru")))
        assertEquals(listOf(0, 1, 1, 2, 30), listOf(0L, 1L, 60_000L, 60_001L, 30 * 60_000L).map(ReaderRules::minutes))
        assertEquals(listOf(0.5f, 1.25f, 6f), listOf(0.1f, 1.2600001f, 9f).map(ReaderRules::snapTempo))
    }

    @Test fun timeLeftIsRoundedAfterHalfAnHour() {
        assertEquals(listOf(1, 1, 12, 30, 30, 35, 60, 305), listOf(1L, 60_000L, 11 * 60_000L + 1, 30 * 60_000L, 31 * 60_000L, 33 * 60_000L, 59 * 60_000L, 304 * 60_000L).map(ReaderRules::leftMin))
    }

    /** "Телефон остановил чтение" - только когда это он, а не человек, обновление или наше падение. */
    @Test fun killedByPhoneOnly() {
        for (r in listOf(0, 2, 3, 9, 13)) assertTrue("$r", ReaderRules.killedByPhone(r))
        for (r in listOf(1, 4, 5, 6, 10, 11, 16)) assertFalse("$r", ReaderRules.killedByPhone(r))
    }

    /** Не хватило памяти - про батарею не говорим. */
    @Test fun outOfMemoryIsNotBattery() {
        for ((reason, why, memory) in listOf(
            Triple(3, "", true), Triple(13, "MemoryLimiter: anon limit", true), Triple(13, "[TOO MANY CACHED]", false),
            Triple(2, "", false), Triple(9, "excessive cpu", false), Triple(0, "", false),
        )) {
            assertEquals("$reason $why", memory, ReaderRules.outOfMemory(Killed(0, reason, why)))
            assertTrue("$reason: оборвал телефон", ReaderRules.killedByPhone(reason))
        }
    }

    @Test fun batteryToldOnce() {
        fun tells(told: Boolean = false, free: Boolean = false, min: Int = 0, recording: Boolean = false, muted: Boolean = false) =
            ReaderRules.tellsBattery(told, free, min * 60_000L, recording, muted)
        assertFalse("только начали", tells(min = 9)); assertTrue(tells(min = 10)); assertTrue(tells(recording = true))
        assertFalse("уже сказали", tells(told = true, min = 60, recording = true))
        assertFalse("ограничений нет", tells(free = true, min = 60, recording = true))
        assertFalse("тест", tells(muted = true, min = 60, recording = true))
    }

    @Test fun sharedReadsOnlyWhenAsked() {
        val send = listOf("android.intent.action.SEND", "android.intent.action.SEND_MULTIPLE")
        for (a in send) { assertTrue(a, ReaderRules.readsShared(a, true)); assertFalse(a, ReaderRules.readsShared(a, false)) }
        for (a in listOf(null, "android.intent.action.VIEW", "ru.kost.ruvoice.PICKED")) assertFalse("$a: открыли, а не поделились", ReaderRules.readsShared(a, true))
    }

    @Test fun batteryPathByMaker() {
        val s = R.string.reader_battery_samsung; val x = R.string.reader_battery_xiaomi; val h = R.string.reader_battery_huawei
        val v = R.string.reader_battery_vivo; val o = R.string.reader_battery_oppo
        for ((maker, path) in listOf("samsung" to s, "Xiaomi" to x, "Redmi" to x, "POCO" to x, "HUAWEI" to h, "HONOR" to h, "vivo" to v, "realme" to o, "OPPO" to o, "OnePlus" to o, "Google" to null, "" to null))
            assertEquals(maker, path, ReaderRules.batteryPath(maker))
    }

    private val doc = run {
        var off = 0
        fun p(t: String, k: ParaKind = ParaKind.TEXT) = Para(k, t, emptyList(), emptyList(), off).also { off += t.length + 1 }
        val c1 = Chapter("Первая", listOf(p("Глава", ParaKind.TITLE), p("Раз, два, три — четыре, пять шесть, семь."), p("Коротко.")))
        val empty = Chapter("Пустая", emptyList())
        val im = p("", ParaKind.IMAGE)
        BookDoc("t", "a", "ru", listOf(c1, empty, Chapter("Вторая", listOf(im, p("Конец.")))), emptyMap(), null, mapOf(im.start to ImageRef("#i", "Карта местности")))
    }

    @Test fun tocWithoutEmptyChapters() {
        val toc = ReaderRules.toc(doc)
        assertEquals(listOf("Первая", "Вторая"), toc.map { it.title })
        assertEquals(0, ReaderRules.tocIndex(toc, 0)); assertEquals(0, ReaderRules.tocIndex(toc, toc[1].start - 1)); assertEquals(1, ReaderRules.tocIndex(toc, toc[1].start))
    }

    /** Сборник: книги, в них части и главы. */
    @Test fun tocFolds() {
        val toc = listOf(0, 1, 2, 2, 1, 0, 2, 0).map { Chapter("", emptyList(), it) }
        assertEquals(listOf(0, 1, 5), toc.indices.filter { ReaderRules.tocHolds(toc, it) })
        assertEquals(setOf(0, 1), ReaderRules.tocPath(toc, 3)); assertEquals(setOf(5), ReaderRules.tocPath(toc, 6))
        assertEquals(emptySet<Int>(), ReaderRules.tocPath(toc, 0)); assertEquals(emptySet<Int>(), ReaderRules.tocPath(toc, -1))
        assertEquals(toc.indices.toList(), ReaderRules.tocRows(toc, emptySet()))
        assertEquals(listOf(0, 5, 7), ReaderRules.tocRows(toc, setOf(0, 1, 5)))
        assertEquals("внутренняя", listOf(0, 1, 4, 5, 6, 7), ReaderRules.tocRows(toc, setOf(1)))
    }

    /** Последняя пройденная в этой главе: продолжение длинной главы - та же глава, метка без текста сноски не в счет. */
    @Test fun lastNotePassed() {
        var off = 0
        fun p(t: String, vararg n: Pair<Int, String>) = Para(ParaKind.TEXT, t, emptyList(), n.map { NoteRef(it.first, it.second, "[1]") }, off).also { off += t.length + 1 }
        val d = BookDoc("t", "a", "ru", listOf(Chapter("1", listOf(p("Раз два", 3 to "a", 7 to "b"))), Chapter("", listOf(p("Три", 3 to "нет")), part = true), Chapter("2", listOf(p("Шесть семь", 5 to "a")))),
            mapOf("a" to listOf(Para(ParaKind.TEXT, "А", emptyList(), emptyList(), 0)), "b" to emptyList()), null)
        assertEquals(listOf(null, "a", "b", "b", null, "a"), listOf(0, 4, 8, 11, 12, 18).map { ReaderRules.lastNote(d, it) })
    }

    @Test fun wordsAtPlace() {
        assertEquals("Раз, два, три — четыре, пять…", ReaderRules.firstWords(doc, 6))
        assertEquals("два, три…", ReaderRules.firstWords(doc, 11, 2))
        val short = doc.chapters[0].paras[2]
        assertEquals("Коротко.", ReaderRules.firstWords(doc, short.start))
        assertEquals("Карта местности", ReaderRules.text(doc, doc.chapters[2].start..doc.chapters[2].start))
        assertEquals("Раз, два", ReaderRules.text(doc, 6..13))
        assertEquals("за концом абзаца пусто", "", ReaderRules.text(doc, short.start + 8..short.start + 20))
    }

    /** Проба голоса: предложение книги, длинное - целыми словами; отбивку и картинку без описания произнести нельзя. */
    @Test fun sampleOfVoice() {
        assertEquals("Раз, два", ReaderRules.sample(doc, 6..13))
        val long = "Слово ".repeat(60).trim() + "."
        val d = BookDoc("", "", "ru", listOf(Chapter("", listOf(Para(ParaKind.TEXT, long, emptyList(), emptyList(), 0), Para(ParaKind.TEXT, "* * *", emptyList(), emptyList(), long.length + 1),
            Para(ParaKind.IMAGE, "", emptyList(), emptyList(), long.length + 7)))), emptyMap(), null)
        ReaderRules.sample(d, long.indices)!!.let { assertTrue("${it.length}", it.length in 190..ReaderRules.SAMPLE); assertTrue(it, it.endsWith("Слово")) }
        assertNull(ReaderRules.sample(d, long.length + 1..long.length + 5)); assertNull(ReaderRules.sample(d, long.length + 7..long.length + 7))
    }

    /** Процент вниз, а место по проценту - первое, где он уже есть: набрал 43 - шапка скажет 43, а не 42. */
    @Test fun percentAndPlace() {
        assertEquals(listOf(0, 0, 42, 43, 99, 100), listOf(0, 9, 429, 430, 999, 1000).map { ReaderRules.percent(it, 1000) })
        assertEquals(0, ReaderRules.percent(5, 0)); assertEquals("дольше 2^31 / 100", 50, ReaderRules.percent(1_000_000_000, 2_000_000_000))
        for (n in listOf(101, 997, 1_234_567)) for (p in 0..99) assertEquals("$p из $n", p, ReaderRules.percent(ReaderRules.offsetAt(p.toDouble(), n), n))
        assertEquals("последний знак", 996, ReaderRules.offsetAt(100.0, 997)); assertEquals(0, ReaderRules.offsetAt(50.0, 0))
        assertEquals(435, ReaderRules.offsetAt(43.5, 1000))
    }

    @Test fun percentAsTyped() {
        assertEquals(listOf(43.5, 43.5, 0.0, 100.0, 7.0), listOf("43,5", "43.5", "0", "100", " 7, ").map(ReaderRules::percentTyped))
        for (bad in listOf("", ",", "101", "100,1", "-1", "1e1", "4 3", "NaN", "1,2,3")) assertNull(bad, ReaderRules.percentTyped(bad))
    }

    @Test fun timerClock() = assertEquals(listOf("20:00", "19:42", "0:01", "0:00", "65:00"),
        listOf(1_200_000L, 1_181_001L, 1L, 0L, 3_900_000L).map(ReaderRules::clock))

    /** Без секунд: минуты, а последняя - "<1"; следующий показ не раньше, чем надпись сменится, и ни одной смены не пропустит. */
    @Test fun timerWithoutSeconds() {
        assertEquals(listOf("20", "20", "2", "<1", "<1"), listOf(1_200_000L, 1_181_001L, 60_001L, 60_000L, 1L).map(ReaderRules::clockMin))
        for ((seconds, show) in listOf(true to ReaderRules::clock, false to ReaderRules::clockMin)) {
            val said = ArrayList<String>(); var left = 150_500L
            while (left > 1) { said += show(left); left -= ReaderRules.nextTick(left, seconds) }
            assertEquals(said.distinct(), said); assertEquals(if (seconds) 151 else 3, said.size)
        }
    }

    /** Два места в одном предложении - одно место для списка недавних. */
    @Test fun sameSentence() {
        val a = Para(ParaKind.TEXT, "Ну что, две полосочки. Она села.", emptyList(), emptyList(), 100)
        val d = BookDoc("t", "a", "ru", listOf(Chapter("c", listOf(a, Para(ParaKind.TEXT, "Ночь.", emptyList(), emptyList(), 133)))), emptyMap(), null)
        assertEquals("обрыв после точки", "Ну что, две полосочки…", ReaderRules.firstWords(d, 100, 4))
        assertTrue(ReaderRules.sameSentence(d, 100, 100)); assertTrue(ReaderRules.sameSentence(d, 108, 100))
        assertFalse(ReaderRules.sameSentence(d, 100, 123)); assertFalse(ReaderRules.sameSentence(d, 123, 133))
        assertFalse("битое место из чужого файла", ReaderRules.sameSentence(d, -5, 101)); assertFalse(ReaderRules.sameSentence(d, 900, 901))
    }

    /** Предложение начать с начала прошлого раза: только через сутки и только если оно не там же, где встали. */
    @Test fun lastStartAfterDay() {
        val a = Para(ParaKind.TEXT, "Он вошел. Она села. Ночь прошла.", emptyList(), emptyList(), 0)
        val d = BookDoc("t", "a", "ru", listOf(Chapter("c", listOf(a))), emptyMap(), null); val h = 3_600_000L; val now = 1000 * h
        val e = BookEntry("u", "t", "a", 20, now, emptyList(), null, false, emptyList(), pausedAt = now - 24 * h, readAt = now - 24 * h, sessionStart = Place(0, now - 26 * h, "Он вошел."))
        fun offered(e: BookEntry) = ReaderRules.lastStart(d, e, now)?.offset
        assertEquals(0, offered(e))
        assertNull("меньше суток", offered(e.copy(pausedAt = now - 23 * h, readAt = now - 23 * h)))
        assertNull("потом листали глазами", offered(e.copy(readAt = now - h))); assertNull(offered(e.copy(view = 20)))
        assertNull("то же предложение", offered(e.copy(position = 5))); assertNull("отмотали назад", offered(e.copy(sessionStart = Place(20, 1, ""))))
        assertNull(offered(e.copy(finishedAt = 5))); assertNull(offered(e.copy(sessionStart = null)))
    }

    /** Главы разной плотности: число страниц берется на первой разумной выборке и до конца верстки не меняется. */
    @Test fun pageGuessHoldsStill() {
        val dense = listOf(40, 900, 900, 900, 900, 500)   // страницы главы: символы
        val chapters = listOf(listOf(60)) + List(4) { dense } + List(6) { listOf(150, 200, 180, 90) }
        val length = chapters.flatten().sum()
        val g = PageGuess(length, 0); var from = 0
        val laid = chapters.mapIndexed { c, sizes -> sizes.map { n -> Page(c, PageSpan(0, 0, 0, 1), from, from + n).also { from += n } } }
        g.add(laid[0]); assertNull("титул - не выборка", g.number(0)); assertEquals(0, g.total)
        g.add(laid[1]); val total = g.total
        assertTrue("$total", total > 0)
        for (c in laid.drop(2)) { g.add(c); assertEquals(total, g.total) }
        var last = 0
        for (p in laid.flatten()) { val n = g.number(p.startOffset)!!.first; assertTrue("номер ушел назад", n >= last); last = n }
        assertEquals(total, g.number(length)!!.first)
        for (n in 1..total) assertEquals(n, g.number(g.offsetOf(n))!!.first)
    }

    /** Книгу с тем же видом страницы уже верстали целиком: число верно сразу. */
    @Test fun pageGuessKnown() {
        val g = PageGuess(1000, 7)
        assertEquals(1 to 7, g.number(0)); assertEquals(7 to 7, g.number(999)); assertEquals(1 to 7, g.number(142)); assertEquals(2 to 7, g.number(143))
        g.add(List(5) { Page(0, PageSpan(0, 0, 0, 1), it * 10, it * 10 + 10) }); assertEquals(7, g.total)
    }

    /** Одни короткие главы: полных страниц нет, но десяти страниц для оценки хватает. */
    @Test fun pageGuessShortChapters() {
        val g = PageGuess(4000, 0)
        repeat(9) { g.add(listOf(Page(it, PageSpan(0, 0, 0, 1), it * 100, it * 100 + 100))) }; assertEquals(0, g.total)
        g.add(listOf(Page(9, PageSpan(0, 0, 0, 1), 900, 1000))); assertEquals(40, g.total)
    }

    @Test fun numberNotRepeated() {
        for ((note, label) in listOf("[1] Слово." to "[1]", "1. Слово." to "[1]", "1 Слово." to "1", "* Слово." to "[*]", "(а) Слово." to "а")) assertTrue(note, ReaderRules.numbered(note, label))
        for ((note, label) in listOf("Слово." to "[1]", "1812 год." to "1", "Слово." to "", "2. Слово." to "1", "аист." to "а")) assertFalse(note, ReaderRules.numbered(note, label))
    }

    /** Страница бумажного издания: где идет сейчас и куда ведет набранное. */
    @Test fun printedPages() {
        val p = listOf(PrintPage("vi", 10), PrintPage("1", 20), PrintPage("2", 30), PrintPage("1", 400))
        assertEquals(listOf(null, "vi", "vi", "1", "2", "1"), listOf(9, 10, 19, 20, 399, 900).map { ReaderRules.printedAt(p, it)?.label })
        assertEquals(10, ReaderRules.printedTyped(p, " VI ", 500)!!.offset); assertNull(ReaderRules.printedTyped(p, "3", 0)); assertNull(ReaderRules.printedTyped(p, "", 0))
        assertEquals("два тома в книге: ближняя", listOf(20, 400), listOf(100, 300).map { ReaderRules.printedTyped(p, "1", it)!!.offset })
    }

    @Test fun findsSettings() {
        val all = listOf("Тема" to "Экран. Ночь, чёрный фон", "Играть вместе с музыкой" to "звонок, звонки", "Встряхивание" to "Таймер сна, экран",
            "Приглушать картинки в тёмных темах" to "", "与音乐同时播放" to "来电, 通话")
        fun find(q: String) = ReaderRules.find(q, all)
        assertEquals("по названию - первым", listOf(0, 2), ReaderRules.find("экран", listOf("Экран" to "", "Тема" to "", "Сон" to "экран")))
        assertEquals("регистр, е и ё", listOf(3), find("ТЕМНЫХ")); assertEquals(listOf(3), find("тёмных")); assertEquals(listOf(0), find("черный"))
        assertEquals(listOf(1), find("звонок")); assertEquals("без окончания", listOf(1), find("звонков")); assertEquals(listOf(1), find("музыка"))
        assertEquals("начало слова, не середина", listOf(0), find("фон")); assertEquals(emptyList<Int>(), find("лефон"))
        assertEquals("все слова, порядок любой", listOf(1), find(" музыкой,  играть ")); assertEquals(emptyList<Int>(), find("музыкой ночь"))
        assertEquals("иероглифы и с середины", listOf(4), find("音乐")); assertEquals(listOf(4), find("通话"))
        for (q in listOf("", "  ", "...")) assertEquals(emptyList<Int>(), find(q))
    }

    /** Слова вставленной сноски стоят на ее метке, слова книги - нет. */
    @Test fun spokenNoteByItsMark() {
        val text = "Слово[1], дело.[2]"
        val doc = BookDoc("t", "a", "ru", listOf(Chapter("c", listOf(Para(ParaKind.TEXT, "Начало.", emptyList(), emptyList(), 0),
            Para(ParaKind.TEXT, text, emptyList(), listOf(NoteRef(8, "a", "[1]"), NoteRef(text.length, "b", "[2]")), 8)))), emptyMap(), null)
        fun at(from: Int, to: Int) = ReaderRules.spokenNote(doc, state(8 + from, true).copy(wordEnd = 8 + to))
        assertEquals(16, at(8, 8)); assertEquals("с приклеенной запятой", 16, at(8, 9)); assertEquals(8 + text.length, at(text.length, text.length))
        assertNull(at(0, 8)); assertNull(at(8, 14)); assertNull(at(10, 15)); assertNull(ReaderRules.spokenNote(doc, state(0, true)))
    }

    /** "Назад" возвращает: после поиска всегда, после перехода - пока не вышел выбранный срок. */
    @Test fun backReturns() {
        val m = 60_000L; fun r(after: Long, min: Int, looked: Boolean = false, back: Boolean = true) = ReaderRules.returns(m, m + after, looked, back, min)
        assertTrue(r(4 * m + 59_999, 5)); assertFalse(r(5 * m, 5)); assertFalse(r(0, 0)); assertTrue(r(60 * m, -1)); assertFalse("возвращать некуда", r(0, -1, back = false))
        for (min in listOf(0, 5)) assertTrue("место из поиска", r(60 * m, min, looked = true, back = false))
        assertFalse("прыгали не сейчас, а в прошлый раз", ReaderRules.returns(0, m, false, true, -1))
    }

    /** Подписи шапки - в две строки: сначала мельче, и только потом без последних. */
    @Test fun headerFits() {
        // знак шириной с размер шрифта: при размере 10 в строку шириной 200 входит 20 знаков
        fun fit(room: Int, vararg p: String) = ReaderRules.headFit(p.toList(), room * 10f, 10f) { s, size -> s.length * size }
        fun text(room: Int, vararg p: String) = fit(room, *p).first
        val all = arrayOf("43 %", "526 / 1222", "гл. 12 мин", "кн. 5 ч")   // 4, 10, 10, 7
        assertEquals("в одну строку", "43 % · 526 / 1222 · гл. 12 мин · кн. 5 ч" to 10f, fit(40, *all))
        assertEquals("17 и 20", "43 % · 526 / 1222\nгл. 12 мин · кн. 5 ч" to 10f, fit(20, *all))
        fit(15, *all).let { (t, size) -> assertEquals("мельче, но видны все", "43 % · 526 / 1222\nгл. 12 мин · кн. 5 ч", t); assertTrue("$size", size in 6.6f..7.5f) }
        assertEquals("четвертой нет, три есть", "43 % · 526 / 1222\nгл. 12 мин", text(12, *all)); assertEquals("43 %\n526 / 1222" to 10f, fit(12, *all.take(2).toTypedArray()))
        fit(4, "43 %", "526 / 1222").let { (t, size) -> assertEquals("две - всегда, и точка не висит", "43 %\n526 / 1222", t); assertEquals("не мельче половины", 5f, size) }
        fit(1, "43 %").let { (t, size) -> assertEquals("43 %", t); assertEquals(5f, size) }; assertEquals("", text(1))
    }

    @Test fun pinchedFont() {
        assertEquals(30f, ReaderRules.pinched(20f, 1.5f, false)); assertEquals(18f, ReaderRules.pinched(20f, 0.91f, false))
        assertNull("дрожание", ReaderRules.pinched(20f, 1.07f, false)); assertNull(ReaderRules.pinched(20f, Float.NaN, false))
        assertEquals(12f, ReaderRules.pinched(20f, 0.1f, false)); assertEquals("крупный шрифт не мельче 28", 28f, ReaderRules.pinched(40f, 0.1f, true))
        assertEquals(64f, ReaderRules.pinched(40f, 9f, true)); assertNull("дальше некуда", ReaderRules.pinched(64f, 2f, false)); assertNull(ReaderRules.pinched(28f, 0.5f, true))
    }

    @Test fun glossarySearch() {
        val all = listOf(Term("Алтарь", "Часть храма, где стоит престол."), Term("Престо\u0301л", "Стол в алтаре."), Term("Ёлка", "Дерево."), Term("Малая ектения", "Прошения."), Term("Кот", "Зверь."))
        fun words(q: String) = ReaderRules.terms(all, q).map { it.word }
        assertEquals(all, ReaderRules.terms(all, "  "))
        assertEquals("само слово раньше объяснения", listOf("Престо\u0301л", "Алтарь"), words("престол"))
        assertEquals("ё и е", listOf("Ёлка"), words("ЕЛ"))
        assertEquals("другая форма", listOf("Малая ектения"), words("ектений")); assertEquals("Ёлка", words("ёлками").single())
        assertEquals(emptyList<String>(), words("который")); assertEquals(emptyList<String>(), words("собака"))
    }

    @Test fun noteCardWhileItSounds() {
        val here = 4..30
        assertEquals(16, ReaderRules.noteCard(16, true, null, null, here))
        assertEquals("на паузе посреди сноски стоит", 16, ReaderRules.noteCard(16, false, 16, null, here))
        assertEquals("пауза вернула к началу предложения", 16, ReaderRules.noteCard(null, false, 16, null, here)); assertEquals("метка в конце абзаца", 31, ReaderRules.noteCard(null, false, 31, null, here))
        assertNull("на паузе ушли на другое предложение", ReaderRules.noteCard(null, false, 16, null, 40..50)); assertNull(ReaderRules.noteCard(null, false, 16, null, null))
        assertNull("закрыта на паузе", ReaderRules.noteCard(null, false, 16, 16, here))
        assertNull("молчащая книга сама не показывает", ReaderRules.noteCard(16, false, null, null, here)); assertNull(ReaderRules.noteCard(16, false, 8, null, here))
        assertNull("дочитана", ReaderRules.noteCard(null, true, 16, null, here)); assertNull("закрыта крестиком", ReaderRules.noteCard(16, true, null, 16, here))
        assertEquals("следующая сноска", 40, ReaderRules.noteCard(40, true, null, 16, 32..50))
    }

    /** Автолистание: страница в 1200 знаков при 200 словах в минуту - минута; картинка не мелькает; свиток с крупными буквами едет быстрее. */
    @Test fun autoTurn() {
        assertEquals(60_000L, ReaderRules.autoMs(1200, 200)); assertEquals(30_000L, ReaderRules.autoMs(1200, 400)); assertEquals(3000L, ReaderRules.autoMs(1, 200))
        val usual = ReaderRules.screenChars(980, 2000, 52f, 1.15f)
        assertTrue("$usual", usual in 700..1100); assertTrue(ReaderRules.screenChars(980, 2000, 104f, 1.15f) in usual / 5..usual / 3)
        assertTrue(ReaderRules.screenChars(1, 1, 52f, 1f) > 0)
    }

    /** Гнутый лист: сначала лежит ровно, правый край идет за пальцем, слева щели нет, части не складываются. */
    @Test fun bentSheet() {
        for (curved in listOf(true, false)) for (k in 0..100) {
            val p = k / 100f; val m = bent(p, curved, 24); val x = List(25) { m[2 * it] }; val s = List(25) { m[2 * it + 1] }
            if (k == 0) for (i in 0..24) { assertEquals(i / 24f, x[i], 1e-4f); assertEquals(1f, s[i], 1e-4f) }
            assertEquals(1 - p, x[24], 1e-6f); assertTrue("$curved $p щель слева ${x[0]}", x[0] < 1e-4f)
            assertTrue("$curved $p", x.zipWithNext().all { (a, b) -> a < b } && s.zipWithNext().all { (a, b) -> a >= b } && s[24] >= 1f)
        }
    }
}
