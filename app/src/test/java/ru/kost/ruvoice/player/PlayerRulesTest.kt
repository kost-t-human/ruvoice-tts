package ru.kost.ruvoice.player

import android.media.AudioManager
import org.junit.Assert.*
import org.junit.Test
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.book.Chapter
import ru.kost.ruvoice.book.Para
import ru.kost.ruvoice.book.ParaKind
import ru.kost.ruvoice.library.LibBook
import ru.kost.ruvoice.player.PlayerRules.Focus

class PlayerRulesTest {
    private val min = 60_000L

    @Test fun rewindByPauseLength() {
        assertEquals(listOf(0, 0, 1, 1, 2, 2, 3, 3), listOf(0, min - 1, min, 10 * min - 1, 10 * min, 60 * min - 1, 60 * min, 9000 * min).map(PlayerRules::rewind))
        assertEquals("часы перевели назад", 0, PlayerRules.rewind(-5 * min))
    }

    /** Play, который машина шлет сама, едва подключившись, после долгой паузы не от человека. */
    @Test fun mediaButtonIgnoredRightAfterConnect() {
        assertFalse(PlayerRules.buttonMayStart(30 * min + 1, 0))
        assertFalse(PlayerRules.buttonMayStart(8 * 60 * min, 10_000))
        assertTrue("подключено давно", PlayerRules.buttonMayStart(8 * 60 * min, 10_001))
        assertTrue("пауза короткая", PlayerRules.buttonMayStart(30 * min, 0))
        assertTrue("сервис только поднялся", PlayerRules.buttonMayStart(8 * 60 * min, null))
    }

    private fun focus(change: Int, playing: Boolean = false, firing: Boolean = false, paused: Boolean = false) =
        PlayerRules.onFocus(change, playing, firing, paused)

    @Test fun focusWhilePlaying() {
        assertEquals(Focus.DUCK, focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK, playing = true))
        assertEquals(Focus.PAUSE, focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, playing = true))
        assertEquals(Focus.STOP, focus(AudioManager.AUDIOFOCUS_LOSS, playing = true))
        assertEquals("конец приглушения", Focus.UNDUCK, focus(AudioManager.AUDIOFOCUS_GAIN, playing = true))
    }

    @Test fun focusReturns() {
        assertEquals("пауза была от звонка", Focus.RESUME, focus(AudioManager.AUDIOFOCUS_GAIN, paused = true))
        assertEquals("паузу поставил человек или таймер", Focus.UNDUCK, focus(AudioManager.AUDIOFOCUS_GAIN))
        assertEquals("другой плеер занял насовсем", Focus.STOP, focus(AudioManager.AUDIOFOCUS_LOSS, paused = true))
    }

    /** Таймер уже сработал и дочитывается предложение: любая потеря фокуса - остановка таймера, возврат не продолжает. */
    @Test fun focusLossAfterTimerIsTimerStop() {
        assertEquals(Focus.TIMER_STOP, focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, playing = true, firing = true))
        assertEquals(Focus.TIMER_STOP, focus(AudioManager.AUDIOFOCUS_LOSS, playing = true, firing = true))
        assertEquals(Focus.DUCK, focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK, playing = true, firing = true))
    }

    @Test fun fadeInLastMinute() {
        assertEquals(1f, PlayerRules.fade(min), 1e-4f)
        assertEquals(0.55f, PlayerRules.fade(min / 2), 1e-4f)
        assertEquals(0.1f, PlayerRules.fade(0), 1e-4f)
        assertEquals(1f, PlayerRules.fade(5 * min), 1e-4f)
    }

    /** Свой список сроков таймера: что набрали пальцем, то и понятно, а негодное не берется целиком. */
    @Test fun ownTimerTerms() {
        assertEquals(listOf(5, 25, 40), PlayerRules.timerTerms("40, 5;25"))
        assertEquals("пробелы, строки, лишние знаки и повторы", listOf(1, 7, 1440), PlayerRules.timerTerms(" 7 1\n1440,, 7， 1; "))
        assertEquals((1..12).toList(), PlayerRules.timerTerms((12 downTo 1).joinToString(",") + ",12"))
        for (bad in listOf("", " , ;", "0", "1441", "-5", "10, пять", "10.5", "10мин", "99999999999", (1..13).joinToString())) assertNull(bad, PlayerRules.timerTerms(bad))
        assertEquals("обычный список сам годится", PlayerRules.TIMER_TERMS, PlayerRules.timerTerms(PlayerRules.TIMER_TERMS.joinToString(", ")))
    }

    @Test fun termStaysNearest() {
        val terms = listOf(10, 20, 60)
        assertEquals(listOf(10, 10, 10, 20, 20, 60, 60), listOf(1, 10, 15, 16, 40, 41, 500).map { PlayerRules.nearestTerm(it, terms) })
        assertEquals("до конца главы и выключен", listOf(-1, 0), listOf(-1, 0).map { PlayerRules.nearestTerm(it, terms) })
    }

    @Test fun pausedForUnknownIsZero() {
        assertEquals(0, PlayerRules.pausedFor(0, 5_000_000))
        assertEquals(5 * min, PlayerRules.pausedFor(min, 6 * min))
        assertEquals(0, PlayerRules.pausedFor(6 * min, min))
    }

    /** Место, метки, проспанное и правки принадлежат содержимому, а не uri. */
    @Test fun entryOnOpen() {
        val old = BookEntry("u", "Т", "А", 500, 10, listOf(AwakeMark(1, 2)), 1..9, true, listOf(ParaEdit(0, 0, 1, "х")), 7, "h1")
        assertEquals("тот же файл скачан еще раз", old.copy(openedAt = 20), PlayerRules.entry(old, "u", "Т", "А", 20, "h1"))
        assertEquals("другое содержимое, даже с тем же названием", BookEntry("u", "Т", "А", 0, 20, emptyList(), null, false, emptyList(), 0, "h2"),
            PlayerRules.entry(old, "u", "Т", "А", 20, "h2"))
        assertEquals(0, PlayerRules.entry(null, "u", "Т", "А", 20, "h1").position)
        assertEquals("файл пачки заменили - он в ней остался", "q" to 3, PlayerRules.entry(old.copy(queue = "q", order = 3), "u", "Т", "А", 20, "h2").let { it.queue to it.order })
    }

    @Test fun naturalOrder() {
        fun sorted(vararg s: String) = assertEquals(s.toList(), s.toList().shuffled(java.util.Random(1)).sortedWith(PlayerRules.naturalOrder))
        sorted("1.txt", "2.txt", "10.txt"); sorted("Глава 2.fb2", "глава 3.fb2", "Глава 10.fb2")
        sorted("Том 1 часть 2.fb2.zip", "Том 1 часть 10.epub", "Том 2 часть 1.fb2"); sorted("Книга.txt", "Книга 2.txt", "Книга 02 вторая.txt")
        sorted("Ёлка 1", "Елка 2", "Жук"); sorted("7", "99999999999999999999", "100000000000000000000")
        sorted("Book.Part2.txt", "Book.Part10.txt"); sorted("Book.Part2.fb2.zip", "Book.Part10.fb2.zip"); sorted("Book.Part2", "Book.Part10")
        assertEquals(listOf("Глава 2", "Том 1. Мост", "Т. 5", ".txt", "Harry.Potter", "Harry.Potter"),
            listOf("Глава 2.fb2.zip", "Том 1. Мост.txt", "Т. 5", ".txt", "Harry.Potter.txt", "Harry.Potter.FB2.ZIP").map(PlayerRules::stem))
    }

    private fun book(uri: String, position: Int = 0, queue: String = "", order: Int = 0, content: String = uri) =
        BookEntry(uri, uri, "", position, 5, emptyList(), null, false, emptyList(), content = content, length = 1000, queue = queue, order = order)

    @Test fun nextInQueue() {
        val all = listOf(book("d", 0, "q", 3), book("a", 990, "q", 0), book("b", 900, "q", 1), book("c", 400, "q", 2), book("x", 0, "r", 5), book("one"), book("two"))
        assertEquals("b дочитана", "c", PlayerRules.next(all, "a")!!.uri); assertEquals("d", PlayerRules.next(all, "c")!!.uri)
        assertNull("конец пачки", PlayerRules.next(all, "d")); assertNull("обычные книги друг за другом не идут", PlayerRules.next(all, "one"))
        assertNull(PlayerRules.next(all, "нет")); assertEquals("убранный из списка выпал", "d", PlayerRules.next(all.filter { it.uri != "c" }, "a")!!.uri)
    }

    /** Отмеченная дочитанной пропускается, где бы ни стояло ее место. */
    @Test fun nextSkipsMarked() {
        val all = listOf(book("a", 990, "q", 0), book("b", 100, "q", 1).copy(finishedAt = 5), book("c", 400, "q", 2))
        assertEquals("c", PlayerRules.next(all, "a")!!.uri)
    }

    /** Следующая в серии - ближайший больший номер из недочитанных; где порядок неясен, не предлагается ничего. */
    @Test fun nextBookInSeries() {
        fun b(id: String, number: Double?, series: String = "Дозоры") = LibBook("content://x/tree/B", id, "", id, 1, 1, id, series = series, number = number)
        fun next(at: LibBook, vararg all: LibBook, read: Set<String> = emptySet()) = PlayerRules.nextInSeries(at, all.toList() + at) { it.id in read }?.id
        val one = b("a", 1.0); val rest = arrayOf(b("j", 10.0), b("c", 3.0), b("b", 2.0), b("x", 2.0, "Другая"), b("n", null), b("z", 0.0))
        assertEquals("по величине, а не по буквам", "b", next(one, *rest)); assertEquals("дочитанная пропускается", "c", next(one, *rest, read = setOf("b")))
        assertEquals("дробный номер между", "h", next(one, *rest, b("h", 1.5))); assertEquals("регистр, пробелы и ё - та же серия", "y", next(b("e", 1.0, "Чёрный  Лед"), b("y", 2.0, "черный лед")))
        assertNull("последняя", next(b("k", 11.0), *rest)); assertNull("все дальше дочитано", next(one, *rest, read = setOf("b", "c", "j")))
        assertNull("без номера", next(b("m", null), *rest)); assertNull("без серии", next(b("s", 1.0, " "), b("t", 2.0, "")))
        assertNull("свой номер у двух книг", next(one, *rest, b("a2", 1.0))); assertNull("номер следующей у двух книг", next(one, *rest, b("b2", 2.0)))
        assertEquals("повтор дальше не мешает", "b", next(one, *rest, b("c2", 3.0)))
        assertNull("одна из двух дочитана, а которая раньше, все равно неясно", next(one, *rest, b("b2", 2.0), read = setOf("b2")))
    }

    /** Отметка "дочитана" у файла библиотеки, который здесь не открывали. */
    @Test fun markedTakesKnownBook() {
        val mark = Place(9, 90, "Он встал"); val other = book("z", 5)
        val fresh = book("lib", content = "h").copy(length = 0)
        fun marked(vararg all: BookEntry, open: String? = null, fresh: BookEntry? = book("lib", content = "h").copy(length = 0)) = PlayerRules.marked(all.toList(), "lib", fresh, 77, open)
        assertEquals("новая", listOf(other, fresh.copy(finishedAt = 77)), marked(other))
        val lost = book(PlayerRules.LOST + "h", 400, content = "h").copy(bookmarks = listOf(mark), edits = listOf(ParaEdit(1, 0, 2, "замок")))
        assertEquals("с другого телефона - со всем, что в ней есть", listOf(other, lost.copy(uri = "lib", finishedAt = 77)), marked(lost, other))
        val copy = book("file:///h.fb2", 400, content = "h").copy(bookmarks = listOf(mark))
        assertEquals("открывали другим путем", listOf(copy.copy(uri = "lib", finishedAt = 77)), marked(copy))
        assertEquals("ее держит плеер", listOf(copy, fresh.copy(finishedAt = 77)), marked(copy, open = copy.uri))
        assertEquals("в списке", listOf(book("lib", 5).copy(finishedAt = 77)), marked(book("lib", 5), fresh = null))
        assertEquals("из списка убрали", listOf(other), marked(other, fresh = null))
        assertEquals("без хеша не узнать", 2, marked(book("x", 5, content = ""), fresh = fresh.copy(content = "")).size)
    }

    /** Отметка и открытие одной книги сразу: что бы ни записалось первым, целы и закладки, и отметка. */
    @Test fun markWhileOpening() {
        val lost = book(PlayerRules.LOST + "h", 400, content = "h").copy(bookmarks = listOf(Place(9, 90, "Он встал"))); val fresh = book("lib", content = "h")
        val opening = lost.copy(uri = "lib", openedAt = 50)   // ее плеер собрал из прочитанного раньше
        val want = listOf(opening.copy(finishedAt = 77))
        assertEquals("отметка после открытия", want, PlayerRules.marked(PlayerRules.opened(listOf(lost), opening, lost.uri), "lib", fresh, 77, null))
        assertEquals("открытие после отметки", want, PlayerRules.opened(PlayerRules.marked(listOf(lost), "lib", fresh, 77, null), opening, lost.uri))
        assertEquals("отметку сняли, пока открывалась", listOf(opening), PlayerRules.opened(listOf(opening), opening.copy(finishedAt = 77), null))
        assertEquals("и когда сняли", 90L, PlayerRules.opened(listOf(opening.copy(unfinishedAt = 90)), opening.copy(finishedAt = 77), null).single().unfinishedAt)
        assertEquals("файл заменили - это другая книга", listOf(fresh), PlayerRules.opened(listOf(book("lib", content = "old").copy(finishedAt = 5)), fresh, null))
        assertEquals("прочие целы", setOf("z", "lib"), PlayerRules.opened(listOf(book("z"), lost), opening, lost.uri).mapTo(HashSet()) { it.uri })
    }

    /** "Начать сначала": место в начале, прежнее осталось в недавних, закладки, правки и темп целы. */
    @Test fun restartForgetsPlaceOnly() {
        val mark = Place(9, 90, "Он встал")
        val e = book("a", 700).copy(finishedAt = 5, view = 710, marks = listOf(AwakeMark(5, 1)), slept = 10..20, stoppedByTimer = true, sessionStart = mark, bookmarks = listOf(mark), tempo = 1.5f, places = listOf(mark))
        val r = PlayerRules.restart(e, 1000)
        assertEquals(book("a", 0).copy(bookmarks = listOf(mark), tempo = 1.5f, places = listOf(mark, Place(700, 1000, "")), pausedAt = 1000), r)
        assertEquals("нового места в недавних не появилось", listOf(mark), PlayerRules.restart(e.copy(position = 0), 1000).places)
        assertEquals("позже чужого места", 1000L, PlayerRules.readAt(r))
    }

    /** Знакомая книга входит в пачку со своим местом, под каким бы uri ни лежала; один и тот же файл - один раз. */
    @Test fun addQueueKeepsPlaces() {
        fun f(uri: String, content: String) = PlayerRules.Picked(uri, "$uri.txt", content)
        val old = listOf(book("other", 7), book("content://lost/h2", 300, content = "h2"), book("u3", 200, "old", 9, "прежний"), book("same", 100, content = "h4"))
        val got = PlayerRules.addQueue(old, listOf(f("u1", "h1"), f("u2", "h2"), f("u3", "h3"), f("same", "h4"), f("u5", "h1")), 1000)
        assertEquals(listOf("other", "u1", "u2", "u3", "same"), got.map { it.uri })
        assertEquals("другое содержимое - другая книга", listOf(0, 300, 0, 100), got.drop(1).map { it.position })
        assertEquals(listOf(0, 1, 2, 3), got.drop(1).map { it.order }); assertEquals(1, got.drop(1).map { it.queue }.toSet().size)
        assertEquals("первый файл сверху списка", "u1", got.maxBy { it.openedAt }.uri)
        assertEquals("u2", PlayerRules.next(got, "u1")!!.uri)
        assertEquals("голоса не было и не появился", setOf(""), got.map { it.voice }.toSet())
        val more = PlayerRules.addQueue(got.map { if (it.uri == "u2") it.copy(voice = "xenia") else it }, listOf(f("u1", "h1"), f("u2", "h2"), f("u9", "h9")), 2000)
        assertEquals("новая часть тем же голосом, чужие книги не тронуты", listOf("", "", "", "xenia", "xenia", "xenia"), more.map { it.voice })
    }

    /** Свой голос книги, голос книг, общий (null); удаленный пак - следующий по порядку. */
    @Test fun voiceOrder() {
        fun voice(own: String, books: String) = PlayerRules.voice(own, books) { it in setOf("xenia", "aidar") }
        assertEquals("xenia", voice("xenia", "aidar")); assertEquals("aidar", voice("", "aidar")); assertNull(voice("", ""))
        assertEquals("aidar", voice("net/paka", "aidar")); assertNull(voice("net/paka", "")); assertNull(voice("net/paka", "net/togo")); assertEquals("xenia", voice("xenia", "net/togo"))
    }

    @Test fun voiceForWholeQueue() {
        val all = listOf(book("a", queue = "q"), book("b", queue = "q", order = 1), book("c", queue = "r"), book("one"), book("two"))
        fun voices(l: List<BookEntry>) = l.map { it.voice }
        val q = PlayerRules.voiced(all, "b", "xenia")
        assertEquals(listOf("xenia", "xenia", "", "", ""), voices(q)); assertEquals(all, q.map { it.copy(voice = "") })
        assertEquals("книги без пачки друг с другом не связаны", listOf("xenia", "xenia", "", "aidar", ""), voices(PlayerRules.voiced(q, "one", "aidar")))
        assertEquals(all, PlayerRules.voiced(q, "a", "")); assertEquals(all, PlayerRules.voiced(all, "нет", "xenia"))
        assertSame("нечего писать на диск", q, PlayerRules.voiced(q, "a", "xenia"))
    }

    /** Минуту после остановки по таймеру встряхивание продолжает чтение. */
    @Test fun shakeResumesForAMinuteAfterTimerStop() {
        assertTrue(PlayerRules.shakeResumes(1_000, 1_000))
        assertTrue("0:59", PlayerRules.shakeResumes(1_000, 60_000))
        assertFalse("1:01", PlayerRules.shakeResumes(1_000, 62_000))
        assertFalse("пауза рукой, фокус, наушники, конец книги", PlayerRules.shakeResumes(null, 1_000))
    }

    /** Недавние места: не чаще одного в минуту, последние десять. */
    @Test fun placesOncePerMinuteLastTen() {
        fun p(i: Int, at: Long) = Place(i, at, "")
        val one = PlayerRules.addPlace(emptyList(), p(1, min))
        assertEquals("через 59 секунд", one, PlayerRules.addPlace(one, p(2, 2 * min - 1000)))
        assertEquals(listOf(p(1, min), p(3, 2 * min)), PlayerRules.addPlace(one, p(3, 2 * min)))
        assertEquals("остановка таймером всегда", 2, PlayerRules.addPlace(one, p(2, min + 1), always = true).size)
        val many = (1..12).fold(emptyList<Place>()) { a, i -> PlayerRules.addPlace(a, p(i, i * min)) }
        assertEquals((3..12).toList(), many.map { it.offset })
    }

    @Test fun firstWords() {
        assertEquals("Над рекой туман.", PlayerRules.words("Он встал. Над рекой туман.", 10))
        assertEquals("целыми словами", "раз два", PlayerRules.words("раз два тридцать", 0, 12))
        assertEquals("слово длиннее строки", "абвгд", PlayerRules.words("абвгдежз", 0, 5))
        assertEquals("", PlayerRules.words("раз", 3))
    }

    private fun chapters(vararg paras: List<String>): BookDoc {
        var at = 0
        return BookDoc("", "", "ru", paras.map { c -> Chapter("", c.map { t -> Para(ParaKind.TEXT, t, emptyList(), emptyList(), at).also { at += t.length + 1 } }) }, emptyMap(), null)
    }

    /** Обновление разбирает книгу иначе, перед текстом появилась строка: места идут за своими словами, остальное - за ними. */
    @Test fun placesFollowWordsAfterParserChange() {
        val text = listOf("Он встал.", "Над рекой туман.", "Он встал.", "Дальше пошел дождь.")   // начала: 0, 10, 27, 37
        val lost = Place(5, 1, "Таких слов нет"); val mute = Place(12, 1, "")
        val e = book("a", 40).copy(places = listOf(Place(10, 1, "Над рекой туман."), lost, mute), bookmarks = listOf(Place(27, 1, "Он встал.")), sessionStart = Place(37, 1, "Дальше пошел"),
            marks = listOf(AwakeMark(0, 1), AwakeMark(37, 1)), slept = 27..37, parser = 14, length = 57)
        val now = ru.kost.ruvoice.book.BookParser.VERSION
        assertEquals("текст тот же", e.copy(parser = now), PlayerRules.rebase(e, chapters(text)))
        val d = chapters(listOf("Ну.") + text)   // все на 4 дальше
        val got = PlayerRules.rebase(e, d)
        assertEquals(e.copy(position = 44, places = listOf(Place(14, 1, "Над рекой туман."), lost.copy(offset = 9), mute.copy(offset = 16)), bookmarks = listOf(Place(31, 1, "Он встал.")),
            sessionStart = Place(41, 1, "Дальше пошел"), marks = listOf(AwakeMark(0, 1), AwakeMark(41, 1)), slept = 31..41, parser = now), got)
        assertEquals("второй раз не двигать", got, PlayerRules.rebase(got, chapters(listOf("Еще.") + text)))
        val bare = book("a", 40).copy(places = listOf(lost), parser = 14)
        assertEquals("искать нечего", bare.copy(parser = now), PlayerRules.rebase(bare, d))
    }

    /** Короткая фраза из диалога и такие же слова в другой главе - не опора: соседние места они бы увели. */
    @Test fun ambiguousWordsMoveNothing() {
        val filler = List(60) { "Строка $it про дорогу, реку и туман над ней." }   // больше двух тысяч знаков
        val old = chapters(listOf("Да.", "Он ушел.", "Да.") + filler); val e = book("a", 5).copy(length = old.length, parser = 14)
        val now = ru.kost.ruvoice.book.BookParser.VERSION
        val twice = e.copy(bookmarks = listOf(Place(13, 1, "Да.")))
        assertEquals("рядом две такие", twice.copy(parser = now), PlayerRules.rebase(twice, chapters(listOf("Ну.", "Да.", "Он ушел.", "Да.") + filler)))
        val far = e.copy(bookmarks = listOf(Place(4, 1, "Он ушел.")))
        assertEquals("нашлась в другой главе", far.copy(parser = now), PlayerRules.rebase(far, chapters(listOf("Да.", "Она ушла", "Да.") + filler, listOf("Он ушел."))))
        val same = e.copy(bookmarks = listOf(Place(4, 1, "Он ушел."), Place(5, 2, "н ушел.")), places = listOf(Place(4, 1, "Он ушел."), Place(4, 2, "Он ушел.")))
        val got = PlayerRules.rebase(same, chapters(listOf("Да.", "Он ушел.", "Да.") + filler))
        assertEquals("закладки не склеились, у недавних поздняя", 2 to listOf(2L), got.bookmarks.size to got.places.map { it.at })
    }

    /** Разбор сменился, а слово у правки не записано (свой текст, старая запись): сверить нечем, правка молчит, но остается. */
    @Test fun editWithoutWordSilentAfterParserChange() {
        val e = book("a").copy(edits = listOf(ParaEdit(0, 0, 2, "", ""), ParaEdit(0, 3, 5, "х", "он")), parser = 14); val d = chapters(listOf("Да он ушел."))
        val text = d.chapters[0].paras[0].text
        assertEquals(listOf(true, true), e.edits.map { it.fits(text) })
        val got = PlayerRules.rebase(e, d)
        assertEquals(listOf(false, true), got.edits.map { it.fits(text) }); assertEquals(e.edits.map { it.replacement }, got.edits.map { it.replacement })
        assertEquals("и после записи", got, BookStore.fromJson(BookStore.toJson(got)))
        val fresh = e.copy(parser = ru.kost.ruvoice.book.BookParser.VERSION)
        assertEquals(fresh, PlayerRules.rebase(fresh, d))
    }

    /** Продолжение длинной главы не глава: номер, переход, остановка таймером, пауза и строка в оглавлении только у первого куска. */
    @Test fun chaptersSkipParts() {
        val all = chapters(listOf("аб"), listOf("вг"), listOf("де"), listOf("жз"), listOf("ик"))   // начала: 0, 3, 6, 9, 12
        val d = all.copy(chapters = all.chapters.mapIndexed { i, c -> c.copy(title = "$i", part = i in listOf(1, 2, 4)) })
        assertEquals(listOf(0, 0, 0, 3, 3), listOf(0, 4, 8, 9, 13).map { Chapters.at(d, it) })
        assertEquals("из любого куска - к следующей главе", listOf<Int?>(9, 9, 9, null), listOf(0, 3, 7, 12).map { Chapters.near(d, it, 1) })
        assertEquals(listOf<Int?>(null, 0), listOf(7, 12).map { Chapters.near(d, it, -1) })
        assertEquals(setOf(0, 9), Chapters.starts(d))
        val toc = ru.kost.ruvoice.reader.ReaderRules.toc(d)
        assertEquals("оглавление с теми же главами", Chapters.starts(d), toc.map { it.start }.toSet())
        for (at in 0 until d.length) assertEquals(d.chapters[Chapters.at(d, at)], toc[ru.kost.ruvoice.reader.ReaderRules.tocIndex(toc, at)])
    }

    /** Глава без текста не глава: ни номера, ни перехода, ни остановки перед ней. */
    @Test fun chaptersSkipEmpty() {
        val d = chapters(emptyList(), listOf("аб"), emptyList(), listOf("вг", "де"))   // начала: 1 - 0, 3 - 3
        assertEquals(listOf(1, 1, 3, 3), listOf(0, 2, 3, 8).map { Chapters.at(d, it) })
        assertEquals(listOf<Int?>(3, null), listOf(0, 3).map { Chapters.near(d, it, 1) })
        assertEquals(listOf<Int?>(null, 0), listOf(2, 7).map { Chapters.near(d, it, -1) })
        assertEquals(0, Chapters.at(chapters(), 0))
    }

    /** Скорость чтения: до минуты звука - из темпа, дальше по сыгранному; прыжки и повторы не в счет. */
    @Test fun readSpeedFromPlayedWords() {
        val s = ReadSpeed(1f)
        val guess = s.perMin
        assertTrue(guess > 0)
        s.tempo = 2f; assertEquals(guess * 2, s.perMin); s.tempo = 1f
        var t = 0L; var at = 0
        repeat(59) { s.word(at, t); at += 10; t += 1000 }
        assertEquals("минуты еще нет", guess, s.perMin)
        repeat(10) { s.word(at, t); at += 10; t += 1000 }
        assertEquals(600, s.perMin)
        s.jump(); s.word(90_000, t + 1); s.word(90_010, t + 1001)
        assertEquals("прыжок", 600, s.perMin)
        s.word(89_000, t + 500_000); s.word(89_010, t + 501_000)
        assertEquals("повтор", 600, s.perMin)
        s.tempo = 2f
        assertEquals("темп сменили", 1200, s.perMin)
    }

    /** Измеренная скорость хранится приведенной к темпу 1, следующая книга считает от нее. */
    @Test fun readSpeedAtTempoOne() {
        val s = ReadSpeed(2f)
        s.word(0, 0); assertNull("минуты звука нет", s.base)
        for (i in 1..61) s.word(i * 20, i * 1000L)
        assertEquals(1200, s.perMin); assertEquals(600, s.base)
        assertEquals(900, ReadSpeed(1.5f, s.base!!).perMin)
    }

    /** Сноска звучит на месте своей метки: ее время тоже идет в счет, иначе остаток книги занижен. */
    @Test fun readSpeedCountsNotes() {
        val s = ReadSpeed(1f)
        var t = 0L
        repeat(61) { s.word(it * 10, t); t += 1000 }
        assertEquals(600, s.perMin)
        repeat(60) { s.word(600, t); t += 1000 }
        s.word(610, t)
        assertEquals(610L * 60 / 121, s.perMin.toLong())
    }

    /** Полоса шторки: доля всегда равна доле прочитанного, какой бы ни была оценка скорости; идет сама, а поправляется, только
     * когда заметно разошлась. */
    @Test fun shadeBarKeepsShare() {
        val b = ShadeBar(); val n = 800_000
        fun share(at: Long) = at.toDouble() / b.durationMs
        assertEquals("середина", 0.5, share(b.place(n / 2, n, 800, 1f, false, 0)), 1e-6)
        assertEquals("800 знаков в минуту", 1000 * 60_000L, b.durationMs)
        assertEquals("скорость уточнили, доля та же", 0.5, share(b.place(n / 2, n, 1000, 1f, false, 1000)), 1e-6)
        assertEquals(800 * 60_000L, b.durationMs)
        b.place(n / 2, n, 1020, 1f, false, 2000); assertEquals("мелочь длительность не дергает", 800 * 60_000L, b.durationMs)
        val from = b.place(n / 2, n, 1000, 1f, true, 10_000)
        assertEquals(from + 10_000, b.place(n / 2 + 170, n, 1000, 1f, true, 20_000))   // слова чуть впереди - не трогать
        val exact = (n / 2 + 1000) * 60L
        assertEquals("разошлась больше 5 с", exact, b.place(n / 2 + 1000, n, 1000, 1f, true, 30_000))
        assertEquals("пауза - точно", (n / 2 + 1010) * 60L, b.place(n / 2 + 1010, n, 1000, 1f, false, 31_000))
        assertEquals("стоит", (n / 2 + 1010) * 60L, b.place(n / 2 + 1010, n, 1000, 1f, false, 91_000))
        assertEquals("конец", b.durationMs, b.place(n, n, 1000, 1f, false, 92_000))
        b.place(n - 5, n, 1000, 1f, true, 93_000); assertEquals("за край не уходит", b.durationMs, b.place(n - 1, n, 1000, 1f, true, 95_000))
    }

    /** Время на полосе - сколько слушать на самом деле: на темпе 2 вдвое меньше, а доля та же. И от малого шага темпа меняется сразу. */
    @Test fun shadeBarCountsTempo() {
        val b = ShadeBar(); val n = 480_000; val s = ReadSpeed(1f)
        fun at(moving: Boolean, now: Long) = b.place(n / 4, n, s.perMin, s.tempo, moving, now)
        assertEquals("четверть", 150 * 60_000L, at(true, 0)); assertEquals("10 часов", 600 * 60_000L, b.durationMs)
        s.tempo = 2f
        assertEquals("прошло", 75 * 60_000L, at(true, 1000)); assertEquals("5 часов", 300 * 60_000L, b.durationMs)
        assertEquals("идет по часам", 75 * 60_000L + 2000, at(true, 3000))
        s.tempo = 2.05f; at(true, 4000)
        assertEquals("шаг 0,05", n * 60_000L / s.perMin, b.durationMs)
    }

    @Test fun buttonWaitsForOtherReader() {
        assertTrue("говорит", PlayerRules.buttonOverSpeech(Long.MAX_VALUE, 50_000))
        assertTrue("только замолчала", PlayerRules.buttonOverSpeech(50_000, 52_999))
        assertFalse(PlayerRules.buttonOverSpeech(50_000, 53_000))
        assertFalse("никто не говорил", PlayerRules.buttonOverSpeech(0, 50_000))
    }

    /** Срок отодвигается, пока голова движется: медленный или поздно проснувшийся вывод не встал. */
    @Test fun stallOnlyWhenHeadStands() {
        val s = Stall(10_000)
        assertFalse("проснулся не сразу", (0..9L).any { s.stuck(0, 5_000 + it * 1000) })
        assertFalse("движется", (1..60L).any { s.stuck(it * 100, 14_000 + it * 1000) })
        assertFalse(s.stuck(6000, 84_000))
        assertTrue("стоит", s.stuck(6000, 84_001))
        assertFalse("пошел снова", s.stuck(6001, 90_000))
    }

    @Test fun pauseByParagraphKind() {
        assertEquals(listOf(1, 2, 2, 1), listOf(ParaKind.TEXT, ParaKind.TITLE, ParaKind.SUBTITLE, ParaKind.IMAGE).map { PlayerRules.pauseFactor(it, false) })
        assertEquals("перед главой", 4, PlayerRules.pauseFactor(ParaKind.TITLE, true))
        assertEquals("смена сцены", 3, PlayerRules.pauseFactor(ParaKind.SCENE, false))
    }

    @Test fun lastImageBeforePosition() {
        val at = intArrayOf(100, 500, 900)
        assertEquals(listOf(null, 100, 100, 500, 900), listOf(99, 100, 499, 500, 5000).map { PlayerRules.lastImage(at, it) })
        assertNull(PlayerRules.lastImage(intArrayOf(), 5))
    }
}
