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
        assertEquals("больше", listOf(1, 2, 4, 6), listOf(0, min, 10 * min, 60 * min).map { PlayerRules.rewind(it, PlayerRules.BACK_MORE) })
        for (n in listOf(0, 1, 5)) assertEquals("всегда $n", listOf(n, n), listOf(0, 9000 * min).map { PlayerRules.rewind(it, n) })
    }

    /** "После звонка продолжать самой" выключено: звонок - обычная пауза, а подсказка навигатора по-прежнему кончается чтением. */
    @Test fun callWaitsForPerson() {
        fun on(change: Int, firing: Boolean = false) = PlayerRules.onFocus(change, playing = true, firing = firing, focusPaused = false, duckPauses = true, resumes = false)
        assertEquals(PlayerRules.Focus.STOP, on(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)); assertEquals(PlayerRules.Focus.TIMER_STOP, on(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, firing = true))
        assertEquals(PlayerRules.Focus.PAUSE, on(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK))
    }

    /** Play, который машина шлет сама, едва подключившись, после долгой паузы не от человека. */
    @Test fun mediaButtonIgnoredRightAfterConnect() {
        assertFalse(PlayerRules.buttonMayStart(30 * min + 1, 0))
        assertFalse(PlayerRules.buttonMayStart(8 * 60 * min, 10_000))
        assertTrue("подключено давно", PlayerRules.buttonMayStart(8 * 60 * min, 10_001))
        assertTrue("пауза короткая", PlayerRules.buttonMayStart(30 * min, 0))
        assertTrue("сервис только поднялся", PlayerRules.buttonMayStart(8 * 60 * min, null))
    }

    /** Второе нажатие после подключения - человек; повтор за полторы секунды шлет сама машина. */
    @Test fun secondPressStarts() {
        fun may(connected: Long, pressed: Long?, guard: Long = 20_000) = PlayerRules.buttonMayStart(31 * min, connected, guard, pressed)
        assertFalse("первое", may(3000, null)); assertFalse("свой срок", may(20_000, null)); assertTrue(may(20_001, null)); assertTrue(may(5001, null, 5000))
        assertFalse("повтор от машины", may(3000, 1499)); assertTrue("второе", may(3000, 1500))
        assertTrue("второе до самого конца срока", may(20_000, 19_000))
        assertFalse("прошлое было до подключения", may(3000, 3001))
        assertTrue("пауза короткая", PlayerRules.buttonMayStart(30 * min, 0, 20_000, null))
    }

    @Test fun nightTimerHours() {
        fun hours(from: Int, to: Int) = (0..23).filter { PlayerRules.nightHour(it, from, to) }
        assertEquals("через полночь: 21 и 6 уже нет", listOf(0, 1, 2, 3, 4, 5, 22, 23), hours(22, 6))
        assertEquals("днем", listOf(13, 14), hours(13, 15))
        assertEquals("до полуночи", listOf(22, 23), hours(22, 0)); assertEquals("с полуночи", listOf(0, 1), hours(0, 2))
        assertEquals("одинаковые - весь день", (0..23).toList(), hours(7, 7))
    }

    /** Минуты слушателя: на темпе 2 за то же время проходит вдвое больше текста. */
    @Test fun minutesBackByTempo() {
        val s = ReadSpeed(1f, 1000)
        assertEquals(7000, PlayerRules.minutesBack(10_000, 3, s.perMin))
        s.tempo = 2f
        assertEquals(4000, PlayerRules.minutesBack(10_000, 3, s.perMin))
        assertEquals("не раньше начала книги", 0, PlayerRules.minutesBack(10_000, 10, s.perMin))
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

    /** "Пауза" на подсказках навигатора: все как у звонка, и сработавший таймер подсказка не отменяет. */
    @Test fun navigatorPauses() {
        val duck = AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK
        assertEquals(Focus.PAUSE, PlayerRules.onFocus(duck, playing = true, firing = false, focusPaused = false, duckPauses = true))
        assertEquals("подсказка на паузе", Focus.NONE, PlayerRules.onFocus(duck, playing = false, firing = false, focusPaused = false, duckPauses = true))
        assertEquals("подсказка посреди звонка", Focus.NONE, PlayerRules.onFocus(duck, playing = false, firing = false, focusPaused = true, duckPauses = true))
        assertEquals(Focus.TIMER_STOP, PlayerRules.onFocus(duck, playing = true, firing = true, focusPaused = false, duckPauses = true))
        assertEquals(Focus.RESUME, PlayerRules.onFocus(AudioManager.AUDIOFOCUS_GAIN, playing = false, firing = false, focusPaused = true, duckPauses = true))
    }

    /** Не продолжать после звонка, а на подсказках пауза: после одной подсказки читает дальше, а зазвонил на ней телефон - ждет. */
    @Test fun callDuringNavigatorPause() {
        fun on(change: Int, playing: Boolean, paused: Boolean) = PlayerRules.onFocus(change, playing, firing = false, focusPaused = paused, duckPauses = true, resumes = false)
        assertEquals(Focus.PAUSE, on(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK, playing = true, paused = false))
        assertEquals(Focus.RESUME, on(AudioManager.AUDIOFOCUS_GAIN, playing = false, paused = true))
        assertEquals("вторая подсказка", Focus.NONE, on(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK, playing = false, paused = true))
        assertEquals("звонок", Focus.STOP, on(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, playing = false, paused = true))
        assertEquals("на обычной паузе", Focus.NONE, on(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, playing = false, paused = false))
    }

    @Test fun callByAudioMode() {
        for (m in listOf(AudioManager.MODE_RINGTONE, AudioManager.MODE_IN_CALL, AudioManager.MODE_IN_COMMUNICATION)) assertTrue("$m", PlayerRules.inCall(m))
        // проверка звонка роботом и разговор на другом устройстве книге не мешают
        for (m in listOf(AudioManager.MODE_NORMAL, AudioManager.MODE_CALL_SCREENING, AudioManager.MODE_CALL_REDIRECT)) assertFalse("$m", PlayerRules.inCall(m))
    }

    /** Громкость книги поверх громкости RuVoice, вместе не выше x3. */
    @Test fun bookGainWithinLimit() {
        assertEquals(1f, PlayerRules.gain(1f, 1f)); assertEquals(3f, PlayerRules.gain(3f, 1f)); assertEquals(2f, PlayerRules.gain(2f, 0.5f))
        assertEquals("вместе не выше предела", 1.5f, PlayerRules.gain(3f, 2f)); assertEquals(1.25f, PlayerRules.gain(1.25f, 2f))
        assertEquals("там уже предел", 1f, PlayerRules.gain(3f, 3f)); assertEquals("тише не делает", 1f, PlayerRules.gain(1f, 3f))
    }

    @Test fun touchExtendsAsAsked() {
        assertEquals("всегда, перед остановкой, нет", listOf(true, false, false), (0..2).map { PlayerRules.touchExtends(it, ending = false) })
        assertEquals("остановка близко", listOf(true, true, false), (0..2).map { PlayerRules.touchExtends(it, ending = true) })
    }

    @Test fun fadeInLastMinute() {
        assertEquals(1f, PlayerRules.fade(min), 1e-4f)
        assertEquals(0.55f, PlayerRules.fade(min / 2), 1e-4f)
        assertEquals(0.1f, PlayerRules.fade(0), 1e-4f)
        assertEquals(1f, PlayerRules.fade(5 * min), 1e-4f)
        assertEquals("окно 15 с", 0.55f, PlayerRules.fade(7_500, 15_000), 1e-4f)
        assertEquals("окно 5 минут", 0.28f, PlayerRules.fade(min, 5 * min), 1e-4f)
    }

    /** "Ждать меня" - только при включенном экране; погас - обычные 10 секунд. */
    @Test fun imageStopWithoutScreen() {
        assertEquals(listOf(0, 5, 10, -1), listOf(0, 5, 10, -1).map { PlayerRules.imageStop(it, screenOn = true) })
        assertEquals(listOf(0, 5, 10, 10), listOf(0, 5, 10, -1).map { PlayerRules.imageStop(it, screenOn = false) })
    }

    /** Продлевает только нажатие, когда книга затихает: не раньше последней минуты, не на паузе, не при предупреждении голосом. */
    @Test fun pressExtendsWhileFading() {
        assertTrue(PlayerRules.pressExtends(on = true, playing = true, warning = 2, warned = true))
        assertFalse(PlayerRules.pressExtends(false, true, 2, true)); assertFalse(PlayerRules.pressExtends(true, false, 2, true))
        assertFalse(PlayerRules.pressExtends(true, true, 1, true)); assertFalse(PlayerRules.pressExtends(true, true, 2, false))
    }

    @Test fun shortChapterIsFinished() {
        assertEquals("ровно, чуть дольше, уже конец, выключено", listOf(true, false, false, false),
            listOf(10 * min to 10, 10 * min + 1 to 10, 0L to 10, 1L to 0).map { (left, max) -> PlayerRules.finishChapter(left, max) })
    }

    /** Свой список сроков таймера: что набрали пальцем, то и понятно, а негодное не берется целиком. */
    @Test fun ownTimerTerms() {
        assertEquals(listOf(5, 25, 40), PlayerRules.timerTerms("40, 5;25"))
        assertEquals("пробелы, строки, лишние знаки и повторы", listOf(1, 7, 1440), PlayerRules.timerTerms(" 7 1\n1440,, 7， 1; "))
        assertEquals((1..12).toList(), PlayerRules.timerTerms((12 downTo 1).joinToString(",") + ",12"))
        for (bad in listOf("", " , ;", "0", "1441", "-5", "10, пять", "10.5", "10мин", "99999999999", (1..13).joinToString())) assertNull(bad, PlayerRules.timerTerms(bad))
        assertEquals("обычный список сам годится", PlayerRules.TIMER_TERMS, PlayerRules.timerTerms(PlayerRules.TIMER_TERMS.joinToString(", ")))
    }

    /** Свой список темпов: запятая и дробная, и между числами, если дробная точка; к шагу ползунка. */
    @Test fun ownTempos() {
        for (t in listOf("0,75; 1; 1,5", "1.5 0.75\n1,0", "0.75,1.0,1.5", "0,75；1.5、1", "0.75;1.0;1.5;", "0,75, 1, 1,5", "0.75 1 1.5 1.51")) assertEquals(t, listOf(0.75f, 1f, 1.5f), PlayerRules.tempos(t))
        assertEquals(listOf(0.5f, 0.85f, 6f), PlayerRules.tempos("6 0,5 0,85"))
        for (bad in listOf("", " ; ,", "0,4", "6,1", "-1", "NaN", "1; два", "1x", "1,2,3", (10..18).joinToString(";") { "${it / 10f}" })) assertNull(bad, PlayerRules.tempos(bad))
        assertEquals("обычный список сам годится", PlayerRules.TEMPOS, PlayerRules.tempos(PlayerRules.TEMPOS.joinToString(";")))
    }

    @Test fun leadIn() {
        assertEquals(listOf(300, 600), listOf(false, true).map { PlayerRules.leadIn(-1, it) })
        assertEquals("свое и в Bluetooth", listOf(0, 0, 1000, 1000), listOf(0, 1000).flatMap { ms -> listOf(false, true).map { PlayerRules.leadIn(ms, it) } })
    }

    /** Проба на слух: самый короткий целый срок, но не тот, который короче съеденного. */
    @Test fun leadPick() {
        val terms = PlayerRules.LEAD_INS.filter { it >= 0 }
        fun pick(vararg whole: Boolean) = PlayerRules.leadPick(terms.zip(whole.toList()).shuffled().toMap())
        assertEquals(0, pick(true, true, true, true, true)); assertEquals(600, pick(false, false, true, true, true)); assertEquals(1500, pick(false, false, false, false, true))
        assertEquals("на 300 повезло", 1000, pick(false, true, false, true, true))
        assertNull(pick(false, false, false, false, false)); assertNull("долгий съел - короткому не верим", pick(true, true, true, true, false)); assertNull(PlayerRules.leadPick(emptyMap()))
        assertTrue("чисел хватает без повтора", PlayerRules.LEAD_NUMBERS.distinct().size >= terms.size)
    }

    @Test fun termStaysNearest() {
        val terms = listOf(10, 20, 60)
        assertEquals(listOf(10, 10, 10, 20, 20, 60, 60), listOf(1, 10, 15, 16, 40, 41, 500).map { PlayerRules.nearestTerm(it, terms) })
        assertEquals("главы и выключен", listOf(-1, -3, 0), listOf(-1, -3, 0).map { PlayerRules.nearestTerm(it, terms) })
    }

    @Test fun pausedForUnknownIsZero() {
        assertEquals(0, PlayerRules.pausedFor(0, 5_000_000))
        assertEquals(5 * min, PlayerRules.pausedFor(min, 6 * min))
        assertEquals(0, PlayerRules.pausedFor(6 * min, min))
    }

    private val story = listOf("Поздним вечером смотритель запер ворота.", "Над рекой поднимался туман.", "Хозяйка зажгла лампу на кухне.", "Сосед прошел мимо с ведром.", "Утром туман ушел.")
    private fun doc(vararg paras: List<String>, title: String = "Туман", author: String = "Петров") = chapters(*paras).copy(title = title, author = author)
    private fun open(all: List<BookEntry>, uri: String, d: BookDoc, content: String, now: Long = 1000, file: String = "a.fb2") = PlayerRules.open(all, uri, file, d, "Без названия", content, now)
    private fun BookDoc.at(words: String) = chapters.flatMap { it.paras }.first { words in it.text }.let { it.start + it.text.indexOf(words) }
    private fun BookDoc.place(words: String, at: Long = 1) = Place(at(words), at, words)
    /** Книга, которую читали: остановились на лампе, закладка на тумане, правка слова "Сосед". */
    private fun read(uri: String, d: BookDoc, content: String) = open(emptyList(), uri, d, content, 10).entry.copy(position = d.at("Хозяйка"), pausedAt = 20, tempo = 1.5f, voice = "aidar",
        sessionStart = d.place("Хозяйка зажгла"), bookmarks = listOf(d.place("Над рекой")), places = listOf(d.place("Поздним вечером")), marks = listOf(AwakeMark(d.at("Хозяйка"), 15)),
        edits = listOf(ParaEdit(d.at("Сосед"), 0, 5, "с+осед", "Сосед")), pages = 9, pagesFor = 3)
    private fun BookDoc.edited(e: BookEntry) = chapters.flatMap { it.paras }.filter { p -> e.edits.any { it.paraStart == p.start && it.fits(p.text) } }.map { it.text }

    /** Место, метки, проспанное и правки принадлежат содержимому, а не uri: тот же файл скачан еще раз или лежит в другом месте. */
    @Test fun sameFileKeepsAll() {
        val d = doc(story); val a = read("u", d, "h1").copy(playing = true)
        val o = open(listOf(a), "u", d, "h1")
        assertEquals(a.copy(openedAt = 1000).copy(readAt = o.entry.readAt), o.entry); assertFalse(o.updated); assertEquals(emptyList<String>(), o.gone); assertFalse("в списке не читается", o.all.single().playing)
        val m = open(listOf(a), "u2", d, "h1")
        assertEquals("u2" to a.position, m.all.single().run { uri to position }); assertEquals("прежний uri отпустить", listOf("u"), m.gone)
        assertEquals("новая", 0 to "Без названия", open(emptyList(), "u", doc(story, title = ""), "h1").entry.run { position to title })
    }

    /** Сменили обложку, название набрали иначе: книга та же, и все на месте. Число страниц сверстают заново. */
    @Test fun newCoverKeepsAll() {
        val d = doc(story); val a = read("u", d, "h1").copy(finishedAt = 30)
        val o = open(listOf(a), "u", doc(story, title = "ТУМАН ", author = "Пётров"), "h2")
        assertTrue(o.updated); assertEquals(1, o.all.size)
        assertEquals(a.copy(title = "ТУМАН ", author = "Пётров", content = "h2", openedAt = 1000, readAt = o.entry.readAt, pages = 0, pagesFor = 0), o.entry)
        assertFalse("ничего не было - и говорить не о чем", open(listOf(open(emptyList(), "u", d, "h1").entry), "u", d, "h2").updated)
    }

    /** Дописали главу: место не сдвинулось, дочитанная книга снова не дочитана. */
    @Test fun chapterAppended() {
        val more = List(12) { "Глава новая, строка $it про дорогу и дождь." }
        val d = doc(story); val a = read("u", d, "h1"); val n = doc(story, more)
        assertEquals(a.position to a.bookmarks, open(listOf(a), "u", n, "h2").entry.run { position to bookmarks })
        val done = a.copy(position = d.at("Утром"), sessionStart = d.place("Утром туман"), finishedAt = 30)
        val e = open(listOf(done), "u", n, "h2").entry
        assertEquals("продолжит с последней фразы", d.at("Утром"), e.position); assertEquals(0L, e.finishedAt); assertFalse(ru.kost.ruvoice.reader.BookRules.finished(e))
        assertEquals("обложка и тот же конец", 30L, open(listOf(done), "u", d, "h2").entry.finishedAt)
    }

    /** Вставили главу в начало: место, закладки, метки и правка идут за своими словами. Правка пропавшего слова молчит, но цела. */
    @Test fun chapterInsertedFirst() {
        val d = doc(story); val a = read("u", d, "h1"); val n = doc(List(12) { "Предисловие, строка $it про автора." }, story)
        val e = open(listOf(a), "u", n, "h2").entry
        assertEquals(n.at("Хозяйка"), e.position); assertEquals(listOf(n.at("Над рекой")), e.bookmarks.map { it.offset }); assertEquals(n.at("Хозяйка"), e.marks.single().offset)
        assertEquals(1.5f to "aidar", e.tempo to e.voice); assertEquals(listOf(story[3]), n.edited(e))
        val cut = open(listOf(a), "u", doc(story - story[3]), "h2").entry
        val whole = ParaEdit(ParaEdit.BOOK, 0, 0, "предисл+овие", "предисловие")
        assertEquals("правка всей книги ни к какому абзацу не привязана", whole, open(listOf(a.copy(edits = a.edits + whole)), "u", n, "h2").entry.edits.last())
        assertEquals("правка молчит", emptyList<String>(), doc(story - story[3]).edited(cut)); assertEquals(1, cut.edits.size)
    }

    /** Ни одного слова не нашлось: место и закладки - на той же доле книги. */
    @Test fun rewrittenKeepsShare() {
        val d = doc(story); val a = read("u", d, "h1"); val n = doc(List(20) { "Все написано иначе, строка $it." })
        val e = open(listOf(a), "u", n, "h2").entry
        fun share(o: Int, b: BookDoc) = o.toDouble() / b.length
        assertEquals(share(a.position, d), share(e.position, n), 0.01); assertEquals(share(a.bookmarks[0].offset, d), share(e.bookmarks[0].offset, n), 0.01)
    }

    /** Копирование поверх книги оборвали: место за концом обрезка ждет целого файла, а не прижимается к последней уцелевшей фразе. */
    @Test fun cutCopyKeepsPlace() {
        val whole = doc((1..40).map { "Абзац номер $it про старую мельницу и реку." }); val cut = doc((1..10).map { "Абзац номер $it про старую мельницу и реку." })
        val read = open(emptyList(), "u", whole, "h1").entry.copy(position = whole.length * 7 / 10, readAt = 900, bookmarks = listOf(Place(6, 800, "номер 1 про")))
        fun opened(all: List<BookEntry>, d: BookDoc, content: String, damaged: Boolean) = open(all, "u", d.also { it.torn = damaged }, content, 2000)
        fun short(e: BookEntry, d: BookDoc = cut, damaged: Boolean = true, content: String = "h2") = PlayerRules.shortCopy(listOf(e), "u", "книга.fb2", d.also { it.torn = damaged }, content)
        assertTrue(short(read)); assertTrue("дочитана глазами", short(read.copy(position = 0, view = read.position)))
        assertTrue("закладка за концом", short(read.copy(position = 0, bookmarks = listOf(Place(whole.length * 8 / 10, 800, "номер 32 про")))))
        assertFalse("цел", short(read, damaged = false)); assertFalse("тот же файл", short(read, content = "h1")); assertFalse("под другим адресом", short(read.copy(uri = "u2")))
        assertFalse("другая книга", short(read.copy(title = "Гроза")))
        val most = doc((1..39).map { "Абзац номер $it про старую мельницу и реку." })
        assertTrue("и конец оборван самый последний", short(read.copy(position = whole.length - 1), most)); assertTrue("длина неизвестна, место ровно на обрыве", short(read.copy(length = 0, position = most.length), most))
        assertFalse("битая, но не короче", short(read.copy(position = whole.length), whole))
        assertFalse(short(read.copy(position = 100))); assertEquals("место уцелело - читают дальше", 100, opened(listOf(read.copy(position = 100)), cut, "h2", true).entry.position)
        val back = opened(listOf(read), whole, "h3", false)
        assertEquals("целый файл, хоть и новый", read.position to 1, back.entry.run { position to bookmarks.size })
    }

    @Test fun updatedTwice() {
        val d = doc(story); val a = read("u", d, "h1")
        val n = doc(listOf("Предисловие к книге."), story); val m = doc(listOf("Предисловие к книге."), listOf("Еще одно, подлиннее прежнего."), story)
        val e = open(open(listOf(a), "u", n, "h2").all, "u", m, "h3", 2000)
        assertTrue(e.updated); assertEquals(1, e.all.size); assertEquals(m.at("Хозяйка"), e.entry.position); assertEquals(listOf(story[3]), m.edited(e.entry)); assertEquals(m.at("Над рекой"), e.entry.bookmarks.single().offset)
    }

    /** По тому же адресу другая книга: она с начала, а прежняя ждет своего файла невидимкой и возвращается со всем, что было. */
    @Test fun otherBookKeepsPrevious() {
        val d = doc(story); val a = read("u", d, "h1").copy(queue = "q", order = 3, playing = true); val n = doc(story, title = "Гроза")
        val o = open(listOf(a), "u", n, "h2")
        assertFalse(o.updated); assertEquals(0 to emptyList<Place>(), o.entry.run { position to bookmarks }); assertEquals("файл пачки заменили - он в ней остался", "q" to 3, o.entry.queue to o.entry.order)
        val lost = o.all.single { it.content == "h1" }
        assertEquals(PlayerRules.LOST + "h1", lost.uri); assertEquals("ни в последних, ни следующей в пачке", 0L to "", lost.openedAt to lost.queue); assertFalse(lost.playing)
        assertNull(PlayerRules.next(o.all, "u"))
        val back = open(o.all, "u", d, "h1", 2000)
        assertEquals(a.copy(openedAt = 2000, playing = false, readAt = back.entry.readAt), back.entry); assertEquals("пустую Грозу хранить незачем", 1, back.all.size)
        assertEquals("и под другим именем", a.position, open(o.all, "u9", d, "h1").entry.position)
        // название взято из имени файла: о книге оно не говорит, а слова у мест тут коротки
        val t = doc(story, title = "1", author = ""); val txt = read("u", t, "h1")
        assertFalse(open(listOf(txt), "u", t, "h2", file = "1.txt").updated); assertTrue(open(listOf(txt), "u", t, "h2", file = "book.epub").updated)
        assertEquals("без названия - тоже", 0, open(listOf(read("u", doc(story, title = ""), "h1")), "u", doc(story, title = ""), "h2").entry.position)
    }

    /** "1.txt" без автора: дописанный узнается по словам места, другая книга и общая короткая фраза ("Глава первая") - нет. */
    @Test fun namelessKnownByText() {
        fun txt(vararg p: List<String>) = doc(listOf("Глава первая"), *p, title = "1", author = "")
        val d = txt(story); val short = read("u", d, "h1").copy(places = listOf(d.place("Глава первая"))); val a = short.copy(sessionStart = d.place("Хозяйка зажгла лампу на кухне."))
        fun open(a: BookEntry, n: BookDoc) = open(listOf(a), "u", n, "h2", file = "1.txt")
        val more = List(12) { "Глава новая, строка $it про дорогу и дождь." }
        val o = open(a, txt(story, more))
        assertTrue(o.updated); assertEquals(a.position to a.bookmarks, o.entry.run { position to bookmarks }); assertEquals(listOf("h2"), o.all.map { it.content })
        val n = txt(more, story)
        assertEquals("главу вставили раньше", n.at("Хозяйка"), open(a, n).entry.position)
        for ((why, e, new) in listOf(Triple("другая книга", a, txt(more)), Triple("нашлась только короткая", short, txt(story, more)), Triple("опор нет", a.copy(sessionStart = null, places = emptyList(), bookmarks = emptyList()), txt(story, more)))) {
            val x = open(e, new)
            assertFalse(why, x.updated); assertEquals(why, 0, x.entry.position); assertEquals(why, setOf("u" to "h2", PlayerRules.LOST + "h1" to "h1"), x.all.map { it.uri to it.content }.toSet())
        }
    }

    /** "1.txt" без автора читали только глазами и без закладок: дописали главу - страница та же. Начали слушать с короткого
     * заголовка - тоже. Другую книгу за нее не примут. */
    @Test fun namelessReadByEye() {
        fun txt(vararg p: List<String>) = doc(*p, title = "1", author = "")
        fun open(a: BookEntry, n: BookDoc) = open(listOf(a), "u", n, "h2", file = "1.txt")
        val d = txt(listOf("Глава первая") + story, listOf("Глава вторая", "- Да."), listOf("Утро вышло ясным, и дорога быстро просохла."))
        val new = open(emptyList(), "u", d, "h1", file = "1.txt").entry; val more = List(12) { "Глава новая, строка $it про дорогу и дождь." }
        val page = d.at("Глава вторая"); val seen = PlayerRules.viewed(new, page, 5, PlayerRules.anchor(d, page, 5))
        assertEquals("короткое пропущено, взято следующее", d.at("Утро вышло"), seen.anchor!!.offset)
        val was = d.chapters.map { c -> c.paras.map { it.text } }.toTypedArray()
        val o = open(seen, txt(*was, more)); assertTrue(o.updated); assertEquals(page, o.entry.view); assertEquals(seen.anchor, o.entry.anchor)
        val n = txt(more, *was); assertEquals("главу вставили раньше", n.at("Глава вторая"), open(seen, n).entry.view)
        assertEquals("слушали с заголовка", page, open(new.copy(position = page, sessionStart = d.place("Глава вторая"), anchor = PlayerRules.anchor(d, page, 5)), txt(*was, more)).entry.position)
        assertFalse("другая книга", open(seen, txt(more)).updated)
        assertEquals("впереди одни короткие - берется прошлое", d.at("Утро вышло"), PlayerRules.anchor(txt(*was, listOf("Конец")), txt(*was, listOf("Конец")).at("Конец"), 5)!!.offset)
        assertNull(PlayerRules.anchor(txt(listOf("Да.", "Нет.")), 0, 5))
        assertEquals("запись прошлой версии: страница та же, примета появилась", seen.anchor, PlayerRules.viewed(seen.copy(anchor = null), page, 9, seen.anchor).run { assertEquals(5L, readAt); anchor })
    }

    /** Книгу Б читали под своим адресом, и ее копия легла на место А: Б приходит со своим местом, А ждет. Двух записей одной книги нет. */
    @Test fun knownBookOverOther() {
        val d = doc(story); val n = doc(story, title = "Гроза"); val a = read("a", d, "h1"); val b = read("b", n, "h2").copy(position = n.at("Утром"))
        val o = open(listOf(a, b), "a", n, "h2")
        assertEquals(n.at("Утром"), o.entry.position); assertEquals(listOf("b"), o.gone); assertEquals(setOf("a" to "h2", PlayerRules.LOST + "h1" to "h1"), o.all.map { it.uri to it.content }.toSet())
        val twice = open(listOf(a, b, a.copy(uri = "c", position = 0, pausedAt = 0, bookmarks = listOf(d.place("Утром туман", 5)))), "c", d, "h1")
        assertEquals("обе записи одной книги слились", listOf("h1", "h2"), twice.all.map { it.content }.sorted()); assertEquals(a.position, twice.entry.position); assertEquals(2, twice.entry.bookmarks.size)
    }

    /** Книгу дописали. Новую версию раньше открыл другой телефон, и папка принесла его запись, а здесь прежнюю дочитали дальше: место здешнее,
     * закладки обоих, снятая там не возвращается. */
    @Test fun newVersionKnownFromOtherPhone() {
        val more = List(12) { "Глава новая, строка $it про дорогу и дождь." }; val d = doc(story); val n = doc(more, story)
        val mark = d.place("Утром туман", 30); val here = read("u", d, "h1").run { copy(position = d.at("Утром"), readAt = 500, bookmarks = bookmarks + mark) }
        val there = read("x", n, "h2").copy(uri = PlayerRules.LOST + "h2", position = n.at("Поздним"), readAt = 400, bookmarks = listOf(n.place("Сосед прошел", 40)), removed = listOf(n.place("Над рекой", 60)))
        val o = open(listOf(there, here), "u", n, "h2")
        assertTrue("сказано", o.updated); assertSame(here, o.moved); assertEquals("u" to "h2", o.all.single().run { uri to content })
        assertEquals(n.at("Утром"), o.entry.position); assertEquals(setOf(n.at("Утром"), n.at("Сосед")), o.entry.bookmarks.map { it.offset }.toSet())
        assertEquals("там читали позже", n.at("Поздним"), open(listOf(there.copy(readAt = 600), here), "u", n, "h2").entry.position)
        assertNull("файл тот же", open(listOf(here), "u", d, "h1").moved)
    }

    /** Другой телефон еще на прежней версии: его запись второй книгой не становится, пока он не читал дальше. */
    @Test fun previousVersionDoesNotComeBack() {
        val dir = java.nio.file.Files.createTempDirectory("books").toFile()
        try {
            val d = doc(story); val now = System.currentTimeMillis(); val s = BookStore(java.io.File(dir, "books.json")); val hour = 3_600_000L
            fun auto(e: BookEntry) = s.merge(BooksFile.parse(BooksFile.build(listOf(e), emptyMap<String, Any>(), emptyMap<String, Any>())).books, auto = true)
            val a = read("u", d, "h1").copy(readAt = now + hour); s.put(a)   // место с телефона, чьи часы спешат
            s.opened(now) { open(it, "u", doc(story, story.map { p -> "И еще: $p" }), "h2", now) }
            assertEquals(0, auto(a)); assertEquals("h2", s.all().single().content)
            assertEquals("читали там и потом", 1, auto(a.copy(readAt = now + hour + 1)))
        } finally { dir.deleteRecursively() }
    }

    /** Место открытой книги пишется в ее запись, даже если по ее uri легла другая книга, а записи нет - заводится. Чужую не трогает никогда. */
    @Test fun changeFindsOwnRecord() {
        val a = book("u", 5, content = "h1"); val b = book("u", 7, content = "h2")
        fun put(all: List<BookEntry>) = PlayerRules.change(all, a) { it.copy(position = 50) }
        assertEquals(listOf(a.copy(position = 50), book("x")), put(listOf(a, book("x"))))
        assertEquals("ждет файла", listOf(PlayerRules.LOST + "h1" to 50, "u" to 7), put(listOf(a.copy(uri = PlayerRules.LOST + "h1"), b)).map { it.uri to it.position })
        assertEquals("не записалась при открытии", listOf(a.copy(position = 50)), put(emptyList()))
        assertEquals("а место занято", setOf(PlayerRules.LOST + "h1" to 50, "u" to 7), put(listOf(b)).map { it.uri to it.position }.toSet())
        val all = listOf(a); assertSame("писать нечего", all, PlayerRules.change(all, a) { it })
    }

    /** Открытие время места не трогает, и у старой записи без него тоже. */
    @Test fun openingKeepsReadAt() {
        val d = doc(story); val a = read("u", d, "h1")
        assertEquals(20L, PlayerRules.readAt(open(listOf(a), "u", d, "h1").entry)); assertEquals(70L, open(listOf(a.copy(readAt = 70)), "u", d, "h1").entry.readAt)
        assertEquals("читали глазами", 10L, PlayerRules.readAt(open(listOf(a.copy(pausedAt = 0, view = 60)), "u", d, "h1").entry))
        assertEquals("не начинали", 0L, PlayerRules.readAt(open(open(emptyList(), "u", d, "h1").all, "u", d, "h1", 2000).entry))
    }

    /** Срок таймера, остановившего чтение, живет, пока книгу могут слушать дальше: у ждущей файла, приехавшей с другого телефона и начатой сначала его нет. */
    @Test fun timerOnlyWhileBookGoesOn() {
        val d = doc(story); val a = read("u", d, "h1").copy(stoppedByTimer = true, timer = 30)
        assertEquals("тот же файл", 30, open(listOf(a), "u", d, "h1").entry.timer); assertEquals("новая версия", 30, open(listOf(a), "u", doc(story, story.map { "И еще: $it" }), "h2").entry.timer)
        val o = open(listOf(a), "u", doc(story, title = "Гроза"), "h2")
        assertEquals("другая книга, прежняя ждет", listOf(0, 0), listOf(o.entry.timer, o.all.single { it.content == "h1" }.timer))
        assertEquals("с другого телефона", listOf(0, 0), PlayerRules.merge(listOf(a.copy(uri = "u2", readAt = 1, timer = 15)), listOf(a.copy(readAt = 900), a.copy(content = "h3"))).map { it.timer })
        assertEquals("здесь слушали позже", 15, PlayerRules.merge(listOf(a.copy(readAt = 900, timer = 15)), listOf(a)).single().timer)
        assertEquals("сначала", 0, PlayerRules.restart(a, 1000).timer)
    }

    /** Спрятанных не больше ста; закладки и правки не выбрасываются. */
    @Test fun lostAreLimited() {
        val d = doc(story); var all = listOf(book("content://lost/чужая", 5, content = "чужая"))
        for (i in 1..104) all = open(all, "u", doc(story, title = "Книга $i"), "h$i", 1000L + i).all.map { if (it.uri != "u") it else it.copy(position = d.at("Хозяйка"), pausedAt = 1000L + i, bookmarks = if (i == 1) listOf(d.place("Утром")) else emptyList()) }
        assertEquals("h104", all.single { it.uri == "u" }.content); assertEquals(100, all.count { it.openedAt == 0L })
        assertEquals("первая с закладкой, старые без нее ушли; загруженная с другого телефона не в счет", listOf(true, false, false, false, true, true), listOf("h1", "h2", "h3", "h4", "h5", "чужая").map { c -> all.any { it.content == c } })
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
        fun part(uri: String) = PlayerRules.part(all, uri)?.run { listOf(n, of, ahead) }
        assertEquals("b дочитана, впереди c и d", listOf(1, 4, 2), part("a")); assertEquals(listOf(4, 4, 0), part("d"))
        assertNull("пачка из одного", part("x")); assertNull(part("one")); assertNull(part("нет"))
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

    /** Конец книги: таймер важнее настроек, а "сама" начинает книгу серии, только пока человек хочет слушать. */
    @Test fun atEndBySettings() {
        fun at(file: Boolean = false, series: Boolean = false, sleep: Boolean = false, stopped: Boolean = false, go: Boolean = true, nextFile: Boolean = true, nextSeries: Int = PlayerRules.SERIES_OFFER) =
            PlayerRules.atEnd(file, series, sleep, stopped, go, nextFile, nextSeries)
        val self = PlayerRules.SERIES_SELF
        assertEquals(PlayerRules.AtEnd.STOP, at()); assertEquals("как всегда: пачка идет сама", PlayerRules.AtEnd.GO, at(file = true)); assertEquals("а серию предлагают", PlayerRules.AtEnd.OFFER, at(series = true))
        assertEquals(PlayerRules.AtEnd.OFFER, at(file = true, nextFile = false)); assertEquals(PlayerRules.AtEnd.GO, at(series = true, nextSeries = self))
        assertEquals("поставили паузу", PlayerRules.AtEnd.WAIT, at(file = true, go = false)); assertEquals(PlayerRules.AtEnd.OFFER, at(series = true, go = false, nextSeries = self))
        for (n in listOf(true, false)) assertEquals(PlayerRules.AtEnd.SLEEP, at(file = true, sleep = true, nextFile = n))
        for (s in 0..2) assertEquals("уснувшему серию не читают", PlayerRules.AtEnd.STOP, at(series = true, sleep = true, nextSeries = s))
        assertEquals(PlayerRules.AtEnd.STOP, at(file = true, stopped = true)); assertEquals(PlayerRules.AtEnd.STOP, at(series = true, stopped = true, nextSeries = self))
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

    /** Отметка и открытие одной книги, в любом порядке: целы и закладки, и отметка. Открытие берет запись под замком списка. */
    @Test fun markWhileOpening() {
        val d = doc(story); val mark = d.place("Утром туман", 90)
        val lost = read(PlayerRules.LOST + "h", d, "h").copy(bookmarks = listOf(mark)); val fresh = book("lib", content = "h")
        fun mark(l: List<BookEntry>) = PlayerRules.marked(l, "lib", fresh, 77, null)
        for ((why, l) in listOf("отметка после открытия" to mark(open(listOf(lost), "lib", d, "h").all), "открытие после отметки" to open(mark(listOf(lost)), "lib", d, "h").all)) {
            val e = l.single(); assertEquals(why, listOf("lib", 77L, listOf(mark), lost.position), listOf(e.uri, e.finishedAt, e.bookmarks, e.position))
        }
    }

    /** Таймер завели заново. Уснули по прежнему - его место остается в недавних, по времени; просто сменили срок - нет. */
    @Test fun timerStartKeepsSleptOne() {
        val set = Place(100, 10, "Он лег"); val stop = Place(400, 40, "Утро"); val e = book("a", 400).copy(timerAt = set, places = listOf(Place(9, 5, "Сад"), stop))
        val now = Place(400, 90, "Утро")
        assertEquals(e.copy(timerAt = now), PlayerRules.timed(e, now))
        val slept = e.copy(stoppedByTimer = true)
        assertEquals(slept.copy(timerAt = now, places = listOf(Place(9, 5, "Сад"), set, stop)), PlayerRules.timed(slept, now))
        val woke = e.copy(slept = 200..400)   // утром нажали "играть", и только потом таймер
        assertEquals(woke.copy(timerAt = now, places = listOf(Place(9, 5, "Сад"), set, stop)), PlayerRules.timed(woke, now))
        assertEquals("завели на том же месте", slept.places, PlayerRules.timed(slept, set.copy(at = 90)).places)
        val full = slept.copy(places = List(PlayerRules.PLACES) { Place(it, 20L + it, "м") })
        assertEquals("недавних не больше, чем было", PlayerRules.PLACES, PlayerRules.timed(full, now).places.size)
    }

    /** "Начать сначала": место в начале, прежнее осталось в недавних, закладки, правки и темп целы. */
    @Test fun restartForgetsPlaceOnly() {
        val mark = Place(9, 90, "Он встал")
        val e = book("a", 700).copy(finishedAt = 5, readAt = 6, view = 710, marks = listOf(AwakeMark(5, 1)), slept = 10..20, stoppedByTimer = true, sessionStart = mark, timerAt = mark, bookmarks = listOf(mark), tempo = 1.5f, places = listOf(mark))
        val r = PlayerRules.restart(e, 1000)
        assertEquals(book("a", 0).copy(bookmarks = listOf(mark), tempo = 1.5f, places = listOf(mark, Place(700, 1000, "")), pausedAt = 1000, readAt = 1000), r)
        assertEquals("нового места в недавних не появилось", listOf(mark), PlayerRules.restart(e.copy(position = 0), 1000).places)
        assertEquals("позже чужого места", 1000L, PlayerRules.readAt(r))
        val ahead = e.copy(finishedAt = 5000); val again = PlayerRules.restart(ahead, 1000)
        for ((a, b) in listOf(again to ahead, ahead to again)) assertEquals("отметку с телефона, чьи часы спешат, обмен не возвращает", 0L to 0,
            PlayerRules.merge(listOf(a), listOf(b), 1000, PlayerRules.Auto(emptyMap(), null)).single().run { finishedAt to position })
    }

    /** Знакомая книга входит в пачку со своим местом, под каким бы uri ни лежала; один и тот же файл - один раз. */
    @Test fun addQueueKeepsPlaces() {
        fun f(uri: String, content: String) = PlayerRules.Picked(uri, "$uri.txt", content)
        val old = listOf(book("other", 7), book("content://lost/h2", 300, content = "h2"), book("u3", 200, "old", 9, "прежний"), book("same", 100, content = "h4"))
        val got = PlayerRules.addQueue(old, listOf(f("u1", "h1"), f("u2", "h2"), f("u3", "h3"), f("same", "h4"), f("u5", "h1")), 1000)
        assertEquals(listOf("other", "u1", "u2", "u3", "same"), got.map { it.uri })
        assertEquals("та же ли книга под u3, скажет открытие: по одному файлу не узнать", listOf(0 to "h1", 300 to "h2", 200 to "прежний", 100 to "h4"), got.drop(1).map { it.position to it.content })
        assertEquals(listOf(0, 1, 2, 3), got.drop(1).map { it.order }); assertEquals(1, got.drop(1).map { it.queue }.toSet().size)
        assertEquals("первый файл сверху списка", "u1", got.maxBy { it.openedAt }.uri)
        assertEquals("u2", PlayerRules.next(got, "u1")!!.uri)
        assertEquals("голоса не было и не появился", setOf(""), got.map { it.voice }.toSet())
        val more = PlayerRules.addQueue(got.map { if (it.uri == "u2") it.copy(voice = "xenia") else it }, listOf(f("u1", "h1"), f("u2", "h2"), f("u9", "h9")), 2000)
        assertEquals("новая часть тем же голосом, чужие книги не тронуты", listOf("", "", "", "xenia", "xenia", "xenia"), more.map { it.voice })
    }

    /** В пачке файл сменился: знакомая книга приходит со своим местом, а прежняя ждет; незнакомый не пропускается, как дочитанный. */
    @Test fun queueWithReplacedFiles() {
        fun f(uri: String, content: String) = PlayerRules.Picked(uri, "$uri.txt", content)
        val old = listOf(book("u1", 200, content = "h1"), book("u2", 300, content = "h2"), book("u3", 990, content = "h3").copy(finishedAt = 7))
        val got = PlayerRules.addQueue(old, listOf(f("u1", "h2"), f("u3", "новый")), 1000)
        assertEquals(setOf("u1" to 300, "u3" to 990, PlayerRules.LOST + "h1" to 200), got.map { it.uri to it.position }.toSet())
        assertEquals("u3", PlayerRules.next(got, "u1")!!.uri)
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
        assertTrue(PlayerRules.shakeResumes(1_000, 1_000, min))
        assertTrue("0:59", PlayerRules.shakeResumes(1_000, 60_000, min))
        assertFalse("1:01", PlayerRules.shakeResumes(1_000, 62_000, min))
        assertTrue("ждать 5 минут", PlayerRules.shakeResumes(1_000, 4 * min, 5 * min)); assertFalse("ждать 30 с", PlayerRules.shakeResumes(1_000, 32_000, 30_000))
        assertFalse("пауза рукой, фокус, наушники, конец книги", PlayerRules.shakeResumes(null, 1_000, min))
    }

    /** Ползунок плеера умножается на ползунок RuVoice, вместе не дальше ×6. */
    @Test fun paceMultiplies() {
        assertEquals(1.5f, PlayerRules.pace(1.5f, 1f)); assertEquals(3f, PlayerRules.pace(1.5f, 2f))
        assertEquals(6f, PlayerRules.pace(3f, 4f)); assertEquals(0.5f, PlayerRules.pace(0.5f, 0.5f))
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
        val e = book("a", 40).copy(places = listOf(Place(10, 1, "Над рекой туман."), lost, mute), bookmarks = listOf(Place(27, 1, "Он встал.")), sessionStart = Place(37, 1, "Дальше пошел"), timerAt = Place(12, 2, ""),
            marks = listOf(AwakeMark(0, 1), AwakeMark(37, 1)), slept = 27..37, parser = 14, length = 57)
        val now = ru.kost.ruvoice.book.BookParser.VERSION
        assertEquals("текст тот же", e.copy(parser = now), PlayerRules.rebase(e, chapters(text)))
        val d = chapters(listOf("Ну.") + text)   // все на 4 дальше
        val got = PlayerRules.rebase(e, d)
        assertEquals(e.copy(position = 44, places = listOf(Place(14, 1, "Над рекой туман."), lost.copy(offset = 9), mute.copy(offset = 16)), bookmarks = listOf(Place(31, 1, "Он встал.")),
            sessionStart = Place(41, 1, "Дальше пошел"), timerAt = Place(16, 2, ""), marks = listOf(AwakeMark(0, 1), AwakeMark(41, 1)), slept = 31..41, parser = now), got)
        assertEquals("второй раз не двигать", got, PlayerRules.rebase(got, chapters(listOf("Еще.") + text)))
        val bare = book("a", 40).copy(places = listOf(lost), parser = 14)
        assertEquals("искать нечего", bare.copy(parser = now), PlayerRules.rebase(bare, d))
    }

    /** Заметка: пишется к своей закладке, переживает постановку заново и сдвиг разбора; у своего текста слов в закладке нет, а заметка есть. */
    @Test fun markNoteStaysWithMark() {
        val m = Place(27, 1, "Он встал."); val e = book("a", 40).copy(bookmarks = listOf(Place(10, 1, "Над рекой"), m), parser = 14, length = 57)
        val got = PlayerRules.noted(e, m, "  ${"ы".repeat(600)} ", 90)
        assertEquals(listOf(e.bookmarks[0], m.copy(note = "ы".repeat(Place.MAX_NOTE), noteAt = 90)), got.bookmarks)
        assertSame("то же самое не пишется", got, PlayerRules.noted(got, m, got.bookmarks[1].note, 95)); assertSame("и пустая у чистой", e, PlayerRules.noted(e, m, " ", 95))
        assertEquals("стерли", m.copy(noteAt = 95), PlayerRules.noted(got, m, "", 95).bookmarks[1])
        val free = e.copy(bookmarks = emptyList()); assertEquals("закладку сняли, пока писали", listOf(m.copy(note = "да", noteAt = 90)), PlayerRules.noted(free, m, "да", 90).bookmarks)
        assertSame(free, PlayerRules.noted(free, m, "", 90))

        val again = PlayerRules.marked(got, Place(27, 200, "Он встал."))!!.bookmarks.last(); assertEquals(200L to got.bookmarks[1].note, again.at to again.note)
        val moved = PlayerRules.rebase(PlayerRules.noted(e, m, "Важно", 90), chapters(listOf("Ну.", "Он", "Над рекой туман.", "Он встал.", "Дальше пошел дождь.")))
        assertEquals("Важно", moved.bookmarks.single { it.words == "Он встал." }.note); assertNotEquals(27, moved.bookmarks.single { it.words == "Он встал." }.offset)

        val own = Place(5, 1, ""); val o = PlayerRules.noted(e.copy(bookmarks = listOf(own)), own, "Мое", 90)
        assertEquals(own.copy(note = "Мое", noteAt = 90), o.bookmarks.single()); assertEquals(emptyList<Place>(), PlayerRules.unmark(o, o.bookmarks[0], 99).bookmarks)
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
        assertEquals("звук перед главой: ее начало пройдено, а не кусок и не она сама", listOf(true, true, false, false, false), listOf(0 to 9, 7 to 12, 0 to 4, 9 to 12, 12 to 9).map { (a, b) -> Chapters.crossed(Chapters.starts(d), a, b) })
        assertEquals("глава целиком, со всеми кусками", listOf(0 to 9, 0 to 9, 9 to d.length), listOf(0, 7, 12).map { Chapters.span(d, it) })
        assertEquals("конец второй главы - конец книги, третьей нет", listOf(9, d.length, null, d.length, null), listOf(0 to 1, 7 to 2, 0 to 3, 12 to 1, 12 to 2).map { (at, n) -> Chapters.end(d, at, n) })
        assertEquals("куски не в счет", listOf(0, 1, -1), listOf(0 to 0, 0 to 3, 3 to 0).map { (a, b) -> Chapters.between(d, a, b) })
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
        assertEquals("пустая между ними не в счет", 1, Chapters.between(d, 1, 3))
    }

    @Test fun volumeKeyIsOneStep() {
        assertEquals(listOf(true, true, false, false, false), listOf(6, 4, 5, 7, 0).map { PlayerRules.volumeKey(5, it, null) })
        assertFalse("громкость наушников", PlayerRules.volumeKey(5, 6, 10_000)); assertTrue(PlayerRules.volumeKey(5, 6, 10_001))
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

    /** Закладка на звучащем предложении - не впереди, даже если границы предложений сменились; порядок закладок любой. */
    @Test fun nextMarkIsAhead() {
        val start = { at: Int -> at / 10 * 10 }
        assertEquals(30, PlayerRules.nextMark(listOf(70, 30, 10), 10, start))
        assertEquals("в том же предложении", 70, PlayerRules.nextMark(listOf(15, 70), 12, start))
        assertNull(PlayerRules.nextMark(listOf(10, 15), 12, start)); assertNull(PlayerRules.nextMark(emptyList(), 0, start))
    }

    /** Без настройки кнопки наушников делают то же, что делали; из настройки берется только понятное. */
    @Test fun headsetKeysAndActs() {
        val usual = HeadsetKey.acts("")
        assertEquals(listOf(HeadsetAct.FORWARD, HeadsetAct.BACK, HeadsetAct.PAUSE, HeadsetAct.LONG_FORWARD, HeadsetAct.LONG_BACK),
            listOf(87, 88, 86, 90, 89).map { usual.getValue(HeadsetKey.of(it)!!) })
        assertEquals(HeadsetKey.NEXT, HeadsetKey.of(272)); assertEquals(HeadsetKey.PREVIOUS, HeadsetKey.of(273))
        assertEquals("пуск и пауза не выбираются", listOf(null, null, null, null), listOf(79, 85, 126, 127).map(HeadsetKey::of))
        assertEquals(listOf(null, HeadsetKey.NEXT, HeadsetKey.PREVIOUS), (1..3).map(HeadsetKey::taps))
        val own = usual + (HeadsetKey.PREVIOUS to HeadsetAct.MARK) + (HeadsetKey.STOP to HeadsetAct.NOTHING)
        assertEquals(own, HeadsetKey.acts(HeadsetKey.save(own))); assertEquals("", HeadsetKey.save(usual))
        assertEquals(usual + (HeadsetKey.STOP to HeadsetAct.TIMER), HeadsetKey.acts("NEXT=ЧТО,=,STOP=TIMER,ДРУГАЯ=MARK"))
        assertEquals(usual + (HeadsetKey.STOP to HeadsetAct.WHERE), HeadsetKey.acts("STOP=WHERE"))
        assertEquals("\"Где я\" выключили: кнопка снова обычная", usual, HeadsetKey.acts("STOP=WHERE", where = false))
    }

    /** Уведомление с текстом: короткое целиком, от длинного прошлого виден конец, от звучащего начало, слова не рвутся. */
    @Test fun saidTextCutsByWords() {
        assertEquals("Да.", SaidText.before("Да.")); assertEquals("Да.", SaidText.now("Да."))
        assertEquals("…три четыре", SaidText.before("один два три четыре", 12))
        assertEquals("один два…", SaidText.now("один два три четыре", 11))
        assertEquals("а".repeat(5) + "…", SaidText.now("а".repeat(9), 5))
    }

    /** Строка шторки: порядок свой, пустая - тоже выбор, от незнакомого остается знакомое. */
    @Test fun shadeLineParts() {
        assertEquals("SLEEP,PERCENT,AUTHOR,CHAPTER", ShadePart.save(ShadePart.USUAL))
        assertEquals(emptySet<ShadePart>(), ShadePart.of(ShadePart.save(emptySet())))
        assertEquals(listOf(ShadePart.LEFT, ShadePart.CHAPTER), ShadePart.of("CHAPTER,ПОГОДА,LEFT").toList())
        assertEquals(ShadePart.USUAL, ShadePart.of("ПОГОДА"))
    }

    /** Шаг по абзацам: из середины назад - к началу своего, с начала - к прежнему; через главу, мимо картинок. */
    @Test fun paragraphSteps() {
        var at = 0
        fun p(t: String, kind: ParaKind = ParaKind.TEXT) = Para(kind, t, emptyList(), emptyList(), at).also { at += maxOf(t.length, 1) + 1 }
        val doc = BookDoc("", "", "ru", listOf(Chapter("", listOf(p("Раз. Два."), p("", ParaKind.IMAGE), p("Три."))), Chapter("", listOf(p("Четыре.")))), emptyMap(), null)
        val (one, pic, three) = doc.chapters[0].paras.map { it.start }; val four = doc.chapters[1].start
        assertEquals(listOf(three, three, three, four, null), listOf(one, one + 5, pic, three, four).map { PlayerRules.para(doc, it, back = false) })
        assertEquals(listOf(null, one, one, one, three, four), listOf(one, one + 5, pic, three, four, doc.length).map { PlayerRules.para(doc, it, back = true) })
        assertEquals(HeadsetAct.SIDES.size, HeadsetAct.SIDES.map { it.backward }.minus(HeadsetAct.SIDES.toSet()).distinct().size)
    }

    @Test fun tempoButtonGoesRound() {
        val all = listOf(0.75f, 1f, 1.5f)
        assertEquals(listOf(0.75f, 1f, 1f, 1.5f, 0.75f, 0.75f), listOf(0.5f, 0.75f, 0.8f, 1f, 1.5f, 3f).map { PlayerRules.nextTempo(it, all) })
        assertEquals("записано не ровно", 1.5f, PlayerRules.nextTempo(1.00001f, all)); assertEquals(1.5f, PlayerRules.nextTempo(0.99999f, all))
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
        fun all(breaks: Int) = listOf(ParaKind.TEXT, ParaKind.TITLE, ParaKind.SCENE).map { PlayerRules.pauseFactor(it, false, breaks) } + PlayerRules.pauseFactor(ParaKind.TEXT, true, breaks)
        assertEquals("как между абзацами", listOf(1, 1, 1, 1), all(0)); assertEquals("длинные, а обычные абзацы прежние", listOf(1, 4, 6, 8), all(2))
        assertEquals("молчащая смена сцены своей паузы не добавляет", 0, PlayerRules.pauseAfter(ParaKind.SCENE, read = false, muted = false, beforeChapter = false, breaks = 0))
    }

    /** Обычные паузы в прежнее число раз; двадцать секунд перед главой не становятся парой минут, а выбранное не укорачивается. */
    @Test fun longPauseIsCapped() {
        for (f in 1..8) assertEquals(300 * f, PlayerRules.pauseMs(300, f, false))
        assertEquals("прежний предел", 24_000, PlayerRules.pauseMs(3000, 8, false))
        assertEquals(20_000, PlayerRules.pauseMs(20_000, 1, false)); assertEquals(24_000, PlayerRules.pauseMs(20_000, 4, false)); assertEquals(60_000, PlayerRules.pauseMs(60_000, 2, false))
        assertEquals("конец книги ждать нечего", 3000, PlayerRules.pauseMs(20_000, 1, true)); assertEquals(300, PlayerRules.pauseMs(300, 1, true))
    }

    /** Деления ползунка: все прежние значения на месте, дальше по секунде до 20; старое не по шагу - к ближайшему. */
    @Test fun pauseSlider() {
        val all = (0..PlayerRules.PAUSE_STEPS).map(PlayerRules::pauseAt)
        assertEquals((0..3000 step 50).toList() + (4000..20_000 step 1000), all)
        assertEquals(all.indices.toList(), all.map(PlayerRules::pauseStep))
        assertEquals(150, PlayerRules.pauseAt(PlayerRules.pauseStep(170))); assertEquals(5000, PlayerRules.pauseAt(PlayerRules.pauseStep(5400)))
    }

    @Test fun lastImageBeforePosition() {
        val at = intArrayOf(100, 500, 900)
        assertEquals(listOf(null, 100, 100, 500, 900), listOf(99, 100, 499, 500, 5000).map { PlayerRules.lastImage(at, it) })
        assertNull(PlayerRules.lastImage(intArrayOf(), 5))
    }

    /** Знакомая книга прочлась не вся, а файл тот же: открывать обрезок нельзя, место и закладки ушли бы в его конец. */
    @Test fun tornIsNotOpened() {
        val book = BookEntry("content://a", "Дом", "", 9000, 1, emptyList(), null, false, emptyList(), content = "h", length = 10_000)
        fun torn(length: Int, damaged: Boolean = true, cut: Boolean = false, content: String = "h", e: BookEntry = book) = PlayerRules.torn(listOf(book.copy(uri = "content://b", content = "y"), e), content, length, damaged, cut)
        assertTrue(torn(1000)); assertFalse("файл другой", torn(1000, content = "x")); assertFalse("цела", torn(1000, damaged = false))
        assertFalse("обрезана и раньше", torn(1000, e = book.copy(position = 100, length = 1000))); assertFalse("новая", PlayerRules.torn(emptyList(), "h", 1000, true, true))
        assertTrue("место за концом обрезка", torn(9000, cut = true)); assertFalse("потерян непрочитанный конец", torn(9500, cut = true)); assertFalse("битая, но не оборвалась", torn(9000))
        assertTrue("закладка за концом", torn(9500, cut = true, e = book.copy(bookmarks = listOf(Place(9900, 1, "слова"))))); assertTrue("дочитана глазами", torn(9500, cut = true, e = book.copy(view = 9999)))
    }

    /** Заметка о книге - поздняя, снятая тоже; начата - раньше из двух; звучала - больший счет. Место на это не влияет, и у открытой книги то же. */
    @Test fun bookNoteAndTimeMerge() {
        val a = book("u", 500, content = "h").copy(readAt = 900, note = "старая", noteAt = 10, startedAt = 50, heardMs = 7000); val b = a.copy(position = 100, readAt = 100, note = "новая", noteAt = 20, startedAt = 40, heardMs = 9000)
        for (auto in listOf(null, PlayerRules.Auto(emptyMap(), null), PlayerRules.Auto(emptyMap(), "u"))) {
            PlayerRules.merge(listOf(a), listOf(b), 1000, auto).single().run { assertEquals(500, position); assertEquals("новая", note); assertEquals(20, noteAt); assertEquals(40, startedAt); assertEquals(9000, heardMs) }
            PlayerRules.merge(listOf(b), listOf(a.copy(startedAt = 0)), 1000, auto).single().run { assertEquals("новая", note); assertEquals(40, startedAt); assertEquals(9000, heardMs) }
        }
        assertEquals("стерта позже", "", PlayerRules.merge(listOf(a), listOf(b.copy(note = "")), 1000).single().note)
    }

    /** Начата - когда впервые прочли, а не открыли; у книги, которую читали раньше, дата неизвестна и такой остается. */
    @Test fun startedWhenFirstRead() {
        val new = book("u"); assertEquals(0, PlayerRules.timed(new, new.copy(openedAt = 5), 70).startedAt)
        val on = PlayerRules.timed(new, new.copy(readAt = 60), 70); assertEquals(70, on.startedAt); assertEquals(70, PlayerRules.timed(on, on.copy(readAt = 90), 95).startedAt)
        val old = new.copy(position = 300, readAt = 10); assertEquals(0, PlayerRules.timed(old, old.copy(readAt = 60), 70).startedAt)
    }
}
