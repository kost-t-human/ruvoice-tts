package ru.kost.ruvoice.player

import android.content.ContextWrapper
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import ru.kost.ruvoice.R
import ru.kost.ruvoice.TestData
import ru.kost.ruvoice.UserError
import ru.kost.ruvoice.library.LibBy
import ru.kost.ruvoice.library.LibSort
import ru.kost.ruvoice.reader.FakePrefs
import ru.kost.ruvoice.reader.ReadingPrefs
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class BooksFileTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun book(content: String, at: Long, position: Int = 100, uri: String = "content://old/$content") = BookEntry(
        uri, "Туман $content", "Петров", position, at, listOf(AwakeMark(5, 100)), 10..20, true, listOf(ParaEdit(40, 1, 4, "ударение")),
        pausedAt = at + 5, content = content, length = 5000, places = listOf(Place(7, 70, "Над рекой")),
        bookmarks = listOf(Place(9, 90, "Он \"встал\"")), sessionStart = Place(3, 30, "Да."), anchor = Place(5, 50, "Утро вышло ясным"), timerAt = Place(6, 60, "Он лег"), view = 50, tempo = 1.5f, voice = "xenia")
    private fun store() = BookStore(File(tmp.newFolder(), "books.json"))
    private fun file(vararg b: BookEntry, player: Map<String, *> = emptyMap<String, Any>()) = BooksFile.build(b.toList(), player, emptyMap<String, Any>())
    private fun books(vararg b: BookEntry) = BooksFile.parse(file(*b)).books
    private fun refused(text: String) = try { BooksFile.parse(text); fail(text); 0 } catch (e: UserError) { e.res }

    @Test fun newPhoneGetsEverythingOnce() {
        val a = book("a", 1000).copy(playing = true); val b = book("b", 2000)
        val s = store()
        assertEquals(2, s.merge(books(a, b)))
        val got = s.all()
        // uri чужого телефона здесь ничего не значит, а "играло" показало бы "Телефон остановил чтение"
        assertEquals(listOf(b, a.copy(playing = false)), got.map { e -> e.copy(uri = "content://old/${e.content}") })
        assertEquals("повторная загрузка", 0, s.merge(books(a, b)))
        assertEquals(got, s.all())
        assertNull("файлов этих книг здесь нет: кнопке гарнитуры продолжать нечего", s.last())
        s.put(book("c", 500))
        assertEquals("c", s.last()!!.content)
    }

    /** Отметка "дочитана" приходит с другого телефона, если здесь книгу после нее не читали и не начинали сначала. */
    @Test fun finishedFromOtherPhone() {
        fun merged(here: BookEntry, there: BookEntry) = store().run { put(here); merge(books(there)); all().single() }
        val here = book("a", 1000); val done = book("a", 500, 4900).copy(finishedAt = 3000)
        merged(here, done).let { assertEquals("место здешнее, отметка оттуда", 100 to 3000L, it.position to it.finishedAt) }
        assertEquals("здесь читали позже", 0L, merged(book("a", 4000), done).finishedAt)
        assertEquals("здесь начали сначала", 0L, merged(PlayerRules.restart(done, 5000), done).finishedAt)
        assertEquals("здешняя отметка цела", 3000L, merged(done, here).finishedAt)
        // отмечена там, не открывалась: у нас записи не было
        val s = store(); s.merge(books(book("a", 0, 0).copy(pausedAt = 0, view = -1, finishedAt = 3000)))
        assertEquals(3000L, s.all().single().finishedAt); assertNull(s.last())
        val t = store(); t.put(here); assertEquals("открытая книга от этого не закроется", emptySet<String>(), t.touched(books(done)))
    }

    /** Правки прошлого тома: приходят и сами, и отметка, что о них сказано; из общей папки с выключенными правками - ни того, ни другого. */
    @Test fun takenFixesTravel() {
        val taken = ParaEdit(ParaEdit.BOOK, 0, 0, "+Орм", "орм"); val here = book("a", 1000, uri = "content://here"); val there = book("a", 2000, 700).let { it.copy(edits = it.edits + taken, offered = true) }
        val s = store(); s.put(here); s.merge(books(there)); s.all().single().let { assertEquals(here.edits + taken, it.edits); assertTrue(it.offered) }
        val t = store(); t.put(here); t.merge(books(there), auto = true); t.all().single().let { assertEquals(700, it.position); assertEquals(here.edits + taken, it.edits); assertTrue(it.offered) }
        val w = store(); w.put(here); w.merge(books(there).map(BooksFile::bare), auto = true); w.all().single().let { assertEquals(700, it.position); assertEquals(here.edits, it.edits); assertFalse(it.offered) }
        val n = store(); n.merge(books(there), auto = true); n.all().single().let { assertEquals("новой книге - все", there.edits, it.edits); assertTrue(it.offered) }
        val u = store(); u.put(here); assertEquals("из за одной отметки открытая не закроется", emptySet<String>(), u.touched(books(here.copy(offered = true))))
    }

    @Test fun laterPlaceAndAllBookmarks() {
        val here = book("a", 1000, 100, "content://here").copy(title = "Свое имя", bookmarks = listOf(Place(9, 90, "мое"), Place(30, 300, "позже")),
            edits = listOf(ParaEdit(40, 1, 4, "мое"), ParaEdit(40, 8, 9, "и это")))
        val there = book("a", 2000, 700).copy(bookmarks = listOf(Place(9, 95, "мое"), Place(20, 200, "их")), tempo = 2f, voice = "pak/golos", playing = true,
            edits = listOf(ParaEdit(40, 1, 4, "их"), ParaEdit(41, 1, 4, "их")))
        val s = store(); s.put(here)
        assertEquals(1, s.merge(books(there)))
        val e = s.all().single()
        assertEquals("content://here", e.uri); assertEquals("Свое имя", e.title)
        assertEquals(700, e.position); assertEquals(2000, e.openedAt); assertEquals(2f, e.tempo); assertEquals("pak/golos", e.voice); assertFalse(e.playing)
        assertEquals("в порядке, как ставили; на одном месте - здешняя", listOf(90L to "мое", 200L to "их", 300L to "позже"), e.bookmarks.map { it.at to it.words })
        assertEquals(listOf("мое", "и это", "их"), e.edits.map { it.replacement })
        assertEquals(0, s.merge(books(there)))

        val t = store(); t.put(here.copy(openedAt = 3000, pausedAt = 3000, playing = true))
        t.merge(books(there))
        val mine = t.all().single()
        assertEquals("здесь читали позже", 100, mine.position); assertEquals(1.5f, mine.tempo); assertEquals("xenia", mine.voice); assertTrue(mine.playing)
        assertEquals(3, mine.bookmarks.size)
    }

    /** Открыл в понедельник, слушал до среды; на другом телефоне открыл во вторник. Место среды, с какой стороны ни влей. */
    @Test fun placeByLastReading() {
        val wed = book("a", 1000, 900).copy(pausedAt = 3000); val tue = book("a", 2000, 200).copy(pausedAt = 2100)
        val s = store(); s.put(wed); s.merge(books(tue))
        assertEquals(900, s.all().single().position)
        val t = store(); t.put(tue); t.merge(books(wed))
        val e = t.all().single()
        assertEquals(900, e.position); assertEquals(3000, e.pausedAt); assertEquals("в списке книг не проваливается", 2000, e.openedAt)
        assertEquals(200, e.places.last().offset)
        assertEquals(0, t.merge(books(wed)))
        // файл на новом телефоне выбрали раньше, чем загрузили места: здесь ее еще не начинали
        val n = store(); n.put(book("a", 9000, 0).copy(pausedAt = 0, view = -1, places = emptyList())); n.merge(books(wed))
        assertEquals(900, n.all().single().position)
    }

    /** Здесь 12 % в понедельник, там 68 % во вторник, а в среду здесь книгу только открыли: место вторника. Отмотали в среду - место среды. */
    @Test fun openingIsNotReading() {
        val mon = book("a", 1000, 600).copy(pausedAt = 1500, readAt = 1500); val tue = book("a", 2000, 3400).copy(pausedAt = 2500, readAt = 2500)
        fun merged(here: BookEntry) = store().run { put(here); merge(books(tue)); all().single() }
        val e = merged(mon.copy(openedAt = 3000))
        assertEquals(3400, e.position); assertEquals("в списке не проваливается", 3000L, e.openedAt); assertEquals(2500L, e.readAt)
        assertEquals("переход на паузе", 400, merged(mon.copy(openedAt = 3000, position = 400, readAt = 3100)).position)
        assertEquals("листали глазами", 900, merged(PlayerRules.viewed(mon.copy(openedAt = 3000), 900, 3100)).view)
        assertEquals("страница та же - не чтение", 3400, merged(PlayerRules.viewed(mon.copy(openedAt = 3000), mon.view, 3100)).position)
        assertEquals("старая запись без времени места", 3400, merged(mon.copy(openedAt = 3000, readAt = 0)).position)
    }

    /** Предел закладок один: сколько можно поставить, столько и дойдет до другого телефона. Тысяча первая не ставится и первую не вытесняет. */
    @Test fun bookmarkLimit() {
        var e = book("a", 1000).copy(bookmarks = emptyList())
        for (i in 1..1000) e = PlayerRules.marked(e, Place(i, i.toLong(), "м"))!!
        assertNull(PlayerRules.marked(e, Place(1001, 1, "м"))); assertEquals("на том же месте - можно", 1000, PlayerRules.marked(e, Place(5, 7, "м"))!!.bookmarks.size)
        assertEquals(e.bookmarks, books(e).single().bookmarks)
        val s = store(); s.put(e); s.merge(books(book("a", 900).copy(bookmarks = listOf(Place(5000, 1, "м")))))
        assertEquals("и слияние здешних не вытесняет", e.bookmarks, s.all().single().bookmarks)
    }

    /** Пачка - выбор файлов на своем телефоне: в файл не идет, из чужого не берется, здешнюю не портит. */
    @Test fun queueStaysHere() {
        val there = book("a", 2000, 700).copy(queue = "9", order = 5)
        assertEquals("" to 0, books(there).single().let { it.queue to it.order })
        val alien = JSONObject(file(there)).apply { getJSONArray("books").getJSONObject(0).put("queue", "9").put("order", 5) }
        assertEquals("" to 0, BooksFile.parse(alien.toString()).books.single().let { it.queue to it.order })
        val s = store(); s.put(book("a", 1000).copy(queue = "1", order = 2)); s.merge(books(there))
        assertEquals(Triple(700, "1", 2), s.all().single().let { Triple(it.position, it.queue, it.order) })
    }

    /** Число страниц верно только для вида страницы на своем телефоне. */
    @Test fun pagesStayHere() {
        val there = book("a", 2000, 700).copy(pages = 900, pagesFor = 5)
        assertFalse(""""pages":900""" in file(there)); assertEquals(0 to 0, books(there).single().let { it.pages to it.pagesFor })
        val alien = JSONObject(file(there)).apply { getJSONArray("books").getJSONObject(0).put("pages", 900).put("pagesFor", 5) }
        assertEquals(0 to 0, BooksFile.parse(alien.toString()).books.single().let { it.pages to it.pagesFor })
        val s = store(); s.put(book("a", 1000).copy(pages = 1222, pagesFor = 3)); s.merge(books(there))
        assertEquals(Triple(700, 1222, 3), s.all().single().let { Triple(it.position, it.pages, it.pagesFor) })
    }

    @Test fun oneRecordPerBook() {
        val got = books(book("a", 1000, 10), book("b", 1), book("a", 1000, 900).copy(pausedAt = 5000), book("a", 2000, 20))
        assertEquals(listOf("a" to 900, "b" to 100), got.map { it.content to it.position })
    }

    /** Файл читали позже, но слушали и здесь: здешнее место остается в недавних, их списки складываются. */
    @Test fun hereGoesToPlaces() {
        val s = store()
        s.put(book("a", 1000, 100).copy(places = (1..9).map { Place(it * 10, it * 100L, "мое $it") }))
        val there = books(book("a", 2000, 700).copy(places = listOf(Place(10, 850, "их"), Place(20, 1, "их"), Place(300, 550, "их"))))
        assertEquals(1, s.merge(there))
        val e = s.all().single()
        assertEquals(700, e.position)
        assertEquals("по времени, не больше десяти, на одном месте позднее", listOf(30, 40, 50, 300, 60, 70, 80, 10, 90, 100), e.places.map { it.offset })
        assertEquals("их", e.places.single { it.offset == 10 }.words)
        assertEquals("повторная загрузка", 0, s.merge(there))

        val t = store(); t.put(book("a", 1000, 100))
        val late = books(book("a", 2000, 700).copy(places = (1..10).map { Place(it * 1000, 1500L + it, "их") }))
        t.merge(late)
        assertEquals("десять более поздних чужих здешнее место не вытеснили", (2..10).map { it * 1000 } + 100, t.all().single().places.map { it.offset })
        assertEquals(0, t.merge(late))

        // здесь читали позже: в недавние уходит чужое место, и тоже остается при полном списке
        val u = store(); u.put(book("a", 3000, 100).copy(places = (1..10).map { Place(it * 10, 2500L + it, "мое") })); val early = books(book("a", 2000, 700))
        assertEquals("место не сменилось, читать можно дальше", emptySet<String>(), u.touched(early))
        assertEquals(1, u.merge(early))
        assertEquals(100, u.all().single().position); assertEquals((2..10).map { it * 10 } + 700, u.all().single().places.map { it.offset })
        assertEquals(0, u.merge(early))
        assertEquals(setOf("content://old/a"), u.touched(books(book("a", 5000, 800))))

        // уступившее место уже было в недавних, но давно: десять свежих его не вытесняют, и второй раз менять нечего
        val v = store(); v.put(book("a", 3000, 100).copy(places = listOf(Place(700, 1, "мое")))); val ten = books(book("a", 2000, 700).copy(places = (1..10).map { Place(it * 1000, 1500L + it, "их") }))
        assertEquals(1, v.merge(ten))
        val once = v.all().single()
        assertEquals((2..10).map { it * 1000 } + 700, once.places.map { it.offset })
        assertEquals(0, v.merge(ten)); assertEquals(once, v.all().single())
    }

    // --- общая папка: файл другого телефона вливается сам, снова и снова ---

    private fun BookStore.auto(vararg b: BookEntry, open: String? = null) = merge(books(*b), auto = true, open = open)

    /** Снятую закладку чужой файл не возвращает, а о снятии узнает и другой телефон; поставленная после этого снова остается. */
    @Test fun removedMarkStaysRemoved() {
        val now = System.currentTimeMillis(); val m = Place(9, now - 5000, "Он встал"); val other = Place(40, now - 5000, "Дождь")
        val there = book("a", 1000).copy(bookmarks = listOf(m, other))
        val s = store(); s.put(there.copy(uri = "content://here"))
        s.update("content://here") { PlayerRules.unmark(it, m, now - 3000) }
        assertEquals(0, s.auto(there)); assertEquals(listOf(other), s.all().single().bookmarks)
        val t = store(); t.put(there); assertEquals("на другом телефоне снялась тоже", 1, t.auto(s.all().single())); assertEquals(listOf(other), t.all().single().bookmarks)
        assertEquals(0, t.auto(s.all().single()))

        val again = m.copy(at = now - 1000); s.update("content://here") { it.copy(bookmarks = it.bookmarks + again) }
        assertEquals(0, s.auto(there)); assertEquals(setOf(again, other), s.all().single().bookmarks.toSet())
        t.auto(s.all().single()); assertEquals("вернулась и там", setOf(again, other), t.all().single().bookmarks.toSet())
        // у третьего еще старая закладка: сменить ее должна новая, а не снятие
        val u = store(); u.put(there); u.auto(s.all().single()); assertEquals(setOf(again, other), u.all().single().bookmarks.toSet())
    }

    /** Заметка едет вместе с закладкой, из двух - та, что правили позже, и стертая тоже; второй раз менять нечего. */
    @Test fun markNoteTravels() {
        val now = System.currentTimeMillis(); val m = Place(9, now - 9000, "Он встал")
        fun with(note: String, at: Long) = book("a", 1000).copy(bookmarks = listOf(m.copy(note = note, noteAt = at)))
        fun BookStore.mark() = all().single().bookmarks.single().run { note to noteAt }
        val s = store(); s.put(with("", 0)); val early = with("рано", now - 5000); val late = with("поздно", now - 3000)
        assertEquals(1, s.auto(early)); assertEquals("рано" to now - 5000, s.mark()); assertEquals(0, s.auto(early))
        assertEquals(1, s.auto(late)); assertEquals(0, s.auto(early)); assertEquals("поздно" to now - 3000, s.mark())
        assertEquals("файл прежней версии, без заметок", 0, s.auto(with("", 0))); assertEquals("поздно", s.mark().first)
        assertEquals("рукой то же", 0, s.merge(books(with("", 0)))); assertEquals("поздно", s.mark().first)
        assertEquals("стерли там", 1, s.auto(with("", now - 1000))); assertEquals("" to now - 1000, s.mark()); assertEquals(0, s.auto(late))
        // открытой в плеере книге заметка достается тоже
        val open = store(); open.put(with("", 0)); assertEquals(1, open.auto(late, open = "content://old/a")); assertEquals("поздно", open.mark().first)
    }

    /** Закладку сняли на одном телефоне, а на другом потом написали к ней заметку: слова остаются на обоих. Наоборот - снята. */
    @Test fun noteOutlivesEarlierRemoval() {
        val now = System.currentTimeMillis(); val m = Place(9, now - 9000, "Он встал"); val base = book("a", 1000).copy(bookmarks = listOf(m))
        val gone = PlayerRules.unmark(base, m, now - 5000); val noted = PlayerRules.noted(base, m, "Важно", now - 3000)
        val a = store(); a.put(gone); a.auto(noted); val b = store(); b.put(noted); b.auto(gone)
        for (s in listOf(a, b)) assertEquals("Важно", s.all().single().bookmarks.single().note)
        assertEquals(0, a.auto(b.all().single())); assertEquals(0, b.auto(a.all().single()))
        val later = PlayerRules.unmark(noted, noted.bookmarks[0], now - 1000); assertEquals("слов в снятой нет", "", later.removed.single().note)
        b.auto(later); assertEquals(emptyList<Place>(), b.all().single().bookmarks)
    }

    /** Закладку с заметкой сняли и поставили заново, без слов: прежняя запись с другого телефона стертое не возвращает. */
    @Test fun removedNoteStaysRemoved() {
        val now = System.currentTimeMillis(); val m = Place(9, now - 9000, "Он встал")
        val old = book("a", 1000).copy(bookmarks = listOf(m.copy(note = "Старое", noteAt = now - 8000)))
        val new = PlayerRules.marked(PlayerRules.unmark(old, old.bookmarks[0], now - 5000), m.copy(at = now - 3000))!!
        val a = store(); a.put(new); a.auto(old); val b = store(); b.put(old); b.auto(new)
        for (s in listOf(a, b)) assertEquals(listOf(m.copy(at = now - 3000)), s.all().single().bookmarks)
        assertEquals(0, a.auto(b.all().single())); assertEquals(0, b.auto(a.all().single()))
    }

    /** Файл загрузили рукой: снятая закладка и убранная книга возвращаются, и сама папка их потом не снимет. */
    @Test fun loadedByHandComesBack() {
        val now = System.currentTimeMillis(); val m = Place(9, now - 5000, "Он встал"); val there = book("a", 1000).copy(bookmarks = listOf(m)); val gone = book("b", 1000)
        val s = store(); s.put(there); s.update(there.uri) { PlayerRules.unmark(it, m, now - 3000) }; val marks = s.all().single(); s.put(gone); s.remove(gone.uri)
        assertEquals(2, s.merge(books(there, gone)))
        assertEquals(setOf("a", "b"), s.all().map { it.content }.toSet()); assertEquals(listOf(9), s.all().single { it.content == "a" }.bookmarks.map { it.offset })
        s.auto(marks, gone); assertEquals(listOf(9), s.all().single { it.content == "a" }.bookmarks.map { it.offset }); assertEquals(2, s.all().size)
    }

    /** Убранная книга сама не возвращается, пока ее не открыли снова здесь или не читали там позже. */
    @Test fun removedBookStaysRemoved() {
        val now = System.currentTimeMillis(); val a = book("a", now - 9000).copy(pausedAt = now - 8000)
        val f = File(tmp.newFolder(), "books.json"); val s = BookStore(f); s.put(a); s.put(book("c", 5)); s.remove(a.uri)
        assertEquals(0, s.auto(a)); assertEquals(listOf("c"), BookStore(f).all().map { it.content })
        s.put(a.copy(openedAt = now - 3000)); assertEquals(0, s.auto(a)); assertEquals("открыли снова", 2, s.all().size)
        s.remove(a.uri, now - 2000); assertEquals("там читали позже", 1, s.auto(a.copy(pausedAt = now - 1000)))
        // метка живет, и когда книг не осталось, и файл с ней одной - не битый
        s.all().forEach { s.remove(it.uri) }; s.put(book("d", 5)); assertFalse(File(f.path + ".bak").exists()); assertEquals(0, s.auto(book("c", 5)))
    }

    /** Полгода спустя метки забываются. */
    @Test fun oldRemovalsForgotten() {
        val now = System.currentTimeMillis(); val m = Place(9, 90, "Он встал"); val long = now - PlayerRules.GONE_MS - 1000
        val e = PlayerRules.unmark(book("a", 1000).copy(bookmarks = listOf(m, Place(1, 1, "Да"))), m, long); assertEquals(1, e.removed.size)
        assertEquals("новая вытесняет старую", listOf(1), PlayerRules.unmark(e, Place(1, 1, "Да"), now).removed.map { it.offset })
        val s = store(); s.put(book("x", 1)); s.remove("content://old/x", long); s.put(book("y", 1)); s.remove("content://old/y", now)
        assertEquals("в файле другого телефона книга лежит и через год", 0, s.auto(book("x", 1), book("y", 1))); assertEquals(emptyList<BookEntry>(), s.all())
        assertEquals("там ее читают", 1, s.auto(book("x", now + 1)))
    }

    /** Часы другого телефона спешат на час: прочитанное здесь потом все равно позже, и повторное чтение его файла ничего не возвращает. */
    @Test fun clocksDiffer() {
        val now = System.currentTimeMillis(); val hour = 3_600_000L; val m = Place(333, now + hour, "Дождь")
        val there = book("a", now, 700).copy(readAt = now + hour, bookmarks = listOf(m), finishedAt = now + hour + 5); val s = store(); s.put(book("a", 1000, 100, "content://here")); assertEquals(1, s.auto(there))
        assertEquals(700, s.all().single().position)
        fun change(f: (BookEntry) -> BookEntry) = s.update("content://here") { f(it) }
        change { PlayerRules.viewed(it, 900, now).copy(position = 900) }; change { PlayerRules.unmark(it, m, now) }; change { it.copy(finishedAt = 0, unfinishedAt = maxOf(now, it.finishedAt)) }
        s.auto(there)   // их место ушло в недавние
        repeat(3) { Thread.sleep(3); assertEquals(0, s.auto(there)) }; s.all().single().run { assertEquals(900, position); assertTrue(bookmarks.none { it.offset == 333 }); assertEquals(0, finishedAt) }
        // закладку поставили заново, а файл с ее удалением пришел снова
        val gone = books(s.all().single()).single(); change { PlayerRules.marked(it, m.copy(at = now))!! }; s.auto(gone); assertEquals(1, s.all().single().bookmarks.count { it.offset == 333 })
        assertEquals("и там место отсюда", 900, store().run { put(there.copy(uri = "content://b")); auto(books(s.all().single()).single()); all().single().position })
        s.remove("content://here", now); assertEquals("убранная не возвращается", 0, s.auto(there))
    }

    /** То же с закладкой, снятой там: заметка к ней здесь и файл, загруженный рукой, ставят ее заново. А убранную книгу там только открыли. */
    @Test fun clocksDifferAfterRemoval() {
        val now = System.currentTimeMillis(); val hour = 3_600_000L; val m = Place(333, now - 5000, "Дождь")
        val had = book("a", 1000).copy(bookmarks = listOf(m)); val off = PlayerRules.unmark(had, m, now + hour)
        val s = store(); s.put(off); s.update(off.uri) { PlayerRules.noted(it, m, "Важно", now) }
        s.auto(off); assertEquals("Важно", s.all().single().bookmarks.single().note)
        val t = store(); t.put(off); assertEquals(1, t.merge(books(had))); t.auto(off); assertEquals(listOf(333), t.all().single().bookmarks.map { it.offset })
        assertEquals("повторная загрузка", 0, t.merge(books(had)))

        val u = store(); val read = book("b", 1000).copy(readAt = 2000); u.put(read); u.remove(read.uri, now - 1000)
        for (e in listOf(read, book("b", 1000, 0).copy(pausedAt = 0, view = -1))) assertEquals(0, u.auto(e.copy(openedAt = now + hour)))

        // запись прежней версии, без readAt: встала и только открыта
        for (e in listOf(read.copy(readAt = 0, pausedAt = now + hour), read.copy(readAt = 0, pausedAt = 0, openedAt = now + hour))) {
            val v = store(); v.merge(books(e)); v.remove(v.all().single().uri, now + 60_000)
            assertEquals("убранная вернулась", 0, v.merge(listOf(BookStore.fromJson(BookStore.toJson(e), now + 120_000)), auto = true))
        }
    }

    /** Книга открыта в плеере: место и темп держит он, из папки ей достаются закладки и правки. Закрыли - место прежнее, пока
     * там не прочли дальше. */
    @Test fun openBookKeepsPlace() {
        val here = book("a", 1000, 100, "content://here"); val there = book("a", 2000, 700).copy(bookmarks = listOf(Place(20, 200, "их")), tempo = 2f)
        val s = store(); s.put(here); assertEquals(1, s.auto(there, open = here.uri))
        s.all().single().run { assertEquals(100, position); assertEquals(1000, openedAt); assertEquals(1.5f, tempo); assertEquals(listOf(9, 20), bookmarks.map { it.offset }) }
        assertEquals(0, s.auto(there, open = here.uri))
        assertEquals("смещения по другому разбору открытой книге не годятся", 0, store().run { put(here.copy(parser = 15)); auto(there.copy(parser = 14), open = here.uri) })
        assertEquals("открыта другая", 1, s.auto(there, open = "content://other")); assertEquals(700, s.all().single().position)
    }

    /** Файл читается при каждом открытии списка: менять второй раз нечего, старые места из недавних он не вытесняет. */
    @Test fun repeatedAutoChangesNothing() {
        val here = book("a", 3000, 100).copy(places = (1..10).map { Place(it * 10, 2500L + it, "мое") }, edits = emptyList()); val there = book("a", 2000, 700)
        val s = store(); s.put(here); assertEquals(1, s.auto(there.copy(bookmarks = listOf(Place(1, 1, "Да")))))
        s.all().single().run { assertEquals(here.places, places); assertEquals(there.edits, edits); assertEquals(2, bookmarks.size) }
        repeat(3) { assertEquals(0, s.auto(there)) }
        val t = store(); t.put(there); t.auto(here); assertEquals("свое место ушло в недавние", 700, t.all().single().places.last().offset); assertEquals(0, t.auto(here))
    }

    /** Отметку "дочитана" сняли: файл, записанный раньше, ее не вернет, а поставленная позже придет. */
    @Test fun unfinishedStays() {
        val here = book("a", 1000); val done = here.copy(finishedAt = 3000)
        val s = store(); s.put(here.copy(unfinishedAt = 4000)); s.auto(done); assertEquals(0L, s.all().single().finishedAt)
        val t = store(); t.put(done); t.auto(here.copy(unfinishedAt = 4000)); assertEquals("сняли там", 0L, t.all().single().finishedAt)
        s.auto(here.copy(finishedAt = 5000)); assertEquals(5000L, s.all().single().finishedAt)
    }

    /** Программа синхронизации оставила половину файла: это отказ, а не полкниги. Прежняя версия новые поля пропускает. */
    @Test fun halfFileAndFields() {
        val text = file(book("a", 1), book("b", 2)); for (n in listOf(0, 1, text.length / 2, text.length - 1)) assertEquals(R.string.books_load_bad, refused(text.take(n)))
        val e = book("a", 1).copy(removed = listOf(Place(7, 70, "Нет")), unfinishedAt = 50); assertEquals(e.removed to 50L, books(e).single().let { it.removed to it.unfinishedAt })
        val old = JSONObject(file(e)).apply { getJSONArray("books").getJSONObject(0).run { remove("removed"); remove("unfinishedAt") } }
        assertEquals(e.copy(removed = emptyList(), unfinishedAt = 0, uri = ""), BooksFile.parse(old.toString()).books.single())
    }

    @Test fun whoseFile() {
        assertTrue(PlacesFolder.foreign("ruvoice-0a1b2c3d.json", "ruvoice-11111111.json")); assertFalse("свой", PlacesFolder.foreign("ruvoice-11111111.json", "ruvoice-11111111.json"))
        for (n in listOf("ruvoice-0a1b2c3d.json.tmp", "ruvoice-books.json", "ruvoice-0a1b2c3d (1).json", "ruvoice-0a1b2c3d.sync-conflict-20261223-101010-ABCDEFG.json", ".ruvoice-0a1b2c3d.json", "книга.fb2"))
            assertFalse(n, PlacesFolder.foreign(n, "ruvoice-11111111.json"))
    }

    /** После смены разбора две закладки могут встать на одно смещение: загрузка не теряет ни их, ни новую. */
    @Test fun marksOnOneOffsetSurvive() {
        val pair = listOf(Place(9, 90, "Он встал"), Place(9, 95, "Она села"))
        val s = store(); s.put(book("a", 1000).copy(bookmarks = emptyList()))
        assertEquals(1, s.merge(books(book("a", 1000).copy(bookmarks = pair)))); assertEquals(pair, s.all().single().bookmarks)
        val third = Place(40, 99, "Дождь")
        assertEquals(1, s.merge(books(book("a", 1000).copy(bookmarks = listOf(third))))); assertEquals(pair + third, s.all().single().bookmarks)
        assertEquals("повторная загрузка", 0, s.merge(books(book("a", 1000).copy(bookmarks = pair + third))))
    }

    /** Версия разбора, по которой записаны места, едет с записью; у файла без нее в записях - общая. Места по разным версиям
     * сложились - какая у записи версия, неизвестно, и открытие их сверит. */
    @Test fun parserVersionGoesWithPlaces() {
        val there = book("a", 2000, 700).copy(parser = 14)
        assertEquals(14, books(there).single().parser)
        val o = JSONObject(file(there)).put("parser", 13).apply { getJSONArray("books").getJSONObject(0).remove("parser") }
        assertEquals(13, BooksFile.parse(o.toString()).books.single().parser)
        val s = store(); s.put(book("a", 1000).copy(parser = 15)); s.put(book("b", 3000).copy(parser = 15))
        assertEquals(1, s.merge(books(there, book("b", 3000).copy(parser = 14))))
        assertEquals("в b брать нечего", listOf(15, 0), s.all().map { it.parser })
        assertEquals(0, s.merge(books(there)))
    }

    /** Больше предела чтения файл не пишется: загрузить его было бы нельзя. */
    @Test fun tooBigNotWritten() {
        val ok = " ".repeat(4 shl 20)
        assertEquals(4 shl 20, BooksFile.bytes(ok).size)
        try { BooksFile.bytes("$ok "); fail() } catch (e: UserError) { assertEquals(R.string.books_save_big, e.res) }
        try { BooksFile.read("$ok ".byteInputStream()); fail() } catch (e: UserError) { assertEquals(R.string.books_load_bad, e.res) }
    }

    /** Чужой файл из тысяч записей с местами до начала книги и временем из будущего: разбирается и вливается быстро. */
    @Test fun hugeAndNegative() {
        val now = System.currentTimeMillis(); val bad = Place(-5, 1, "до начала")
        val e = book("x", now + 1_000_000, -7).copy(title = "Т".repeat(5000), marks = listOf(AwakeMark(-1, 1)), slept = -9..-3, sessionStart = bad, anchor = bad, timerAt = bad, view = -50,
            edits = listOf(ParaEdit(-1, 0, 1, "а"), ParaEdit(1, -2, 1, "а"), ParaEdit(1, 5, 2, "а"), ParaEdit(1, 0, 2, "а".repeat(5000)), ParaEdit(1, 0, 2, "да")),
            places = List(50) { Place(it, it.toLong(), "м") } + bad, bookmarks = List(3000) { Place(it, it.toLong(), "м") } + bad)
        val got = books(e).single()
        assertEquals(0, got.position); assertTrue(got.openedAt in now..System.currentTimeMillis()); assertTrue(got.pausedAt <= System.currentTimeMillis())
        assertTrue(got.marks.isEmpty()); assertNull(got.slept); assertNull(got.sessionStart); assertNull(got.anchor); assertNull(got.timerAt); assertEquals(-1, got.view)
        assertEquals(listOf("да"), got.edits.map { it.replacement }); assertEquals(500, got.title.length)
        assertEquals((40..49).toList(), got.places.map { it.offset }); assertEquals(1000, got.bookmarks.size); assertTrue(got.bookmarks.all { it.offset >= 0 })

        val many = BooksFile.parse(file(*Array(6000) { book("k$it", 1000L + it) })).books
        assertEquals(5000, many.size)
        val t = System.nanoTime()
        assertEquals(5000, PlayerRules.merge(many.reversed(), many).size)
        assertTrue("слияние по таблице", System.nanoTime() - t < 1_000_000_000)
    }

    /** Список книг не записался: ошибка наружу, прежний список цел. Настройки плеер меняет только после записи. */
    @Test fun writeFails() {
        val dir = tmp.newFolder(); val s = BookStore(File(dir, "books.json")); s.put(book("a", 1000)); val before = s.all()
        assertTrue(dir.setWritable(false))
        try { s.merge(books(book("b", 2000))); fail() } catch (e: java.io.IOException) { } finally { dir.setWritable(true) }
        assertEquals(before, s.all())
    }

    /** В uri папки и имена файлов человека: в файл они не идут. */
    @Test fun noPathsInFile() = assertFalse("Моя папка" in file(book("a", 1, uri = "content://docs/Моя папка/57")))

    /** Запись без темпа, голоса и длины (старая версия на том телефоне) не стирает здешние. */
    @Test fun oldVersionKeepsLocalTempo() {
        val s = store(); s.put(book("a", 1000))
        s.merge(books(book("a", 2000).copy(tempo = 0f, voice = "", length = 0)))
        assertEquals(1.5f, s.all().single().tempo); assertEquals("xenia", s.all().single().voice); assertEquals(5000, s.all().single().length)
    }

    /** На другом телефоне под таким же uri лежит другая книга: ее запись не затирается. */
    @Test fun sameUriOtherBook() {
        val s = store(); val here = book("a", 1000, uri = "content://docs/57"); s.put(here)
        s.merge(books(book("b", 2000, uri = "content://docs/57")))
        assertEquals(setOf("a", "b"), s.all().map { it.content }.toSet())
        assertEquals(here, s.get("content://docs/57"))
    }

    @Test fun notExported() {
        val text = book("t", 1, uri = "file:///data/user/0/ru.kost.ruvoice/files/books/text-${"0a".repeat(20)}.txt")
        assertEquals(listOf("a"), books(book("", 1), text, book("a", 1)).map { it.content })
    }

    @Test fun alienAndBroken() {
        val good = JSONObject(file(book("a", 1)))
        for (t in listOf("", "не json", "[]", "{}", """{"app":"ruvoice","prefs":{}}""", """{"app":"ruvoice-books","version":1}""",
            """{"app":"ruvoice-books","version":1,"books":[{"uri":"x"}]}""", file(book("a", 1)).dropLast(20)))
            assertEquals(t, R.string.books_load_bad, refused(t))
        assertEquals(R.string.books_load_newer, refused(good.put("version", 2).toString()))
        good.put("version", 1).getJSONArray("books").put(JSONObject("""{"uri":"x"}""")).put(5).put(BookStore.toJson(book("b", 2)))
        assertEquals("битые записи пропущены", listOf("a", "b"), BooksFile.parse(good.toString()).books.map { it.content })
        assertTrue(BooksFile.parse(file()).books.isEmpty())
        val movie = object : java.io.InputStream() { override fun read() = 0; override fun read(b: ByteArray, off: Int, len: Int) = len }
        try { BooksFile.read(movie); fail() } catch (e: UserError) { assertEquals(R.string.books_load_bad, e.res) }
    }

    /** Типы настроек после json те же: целый темп остается дробным, чужой тип не проходит, числа в границах. */
    @Test fun prefsTyped() {
        fun player(m: Map<String, *>) = JSONObject(file(player = m)).getJSONObject("player").toMap()
        assertEquals(setOf("tempo", "motion"), player(mapOf("tempo" to 1f, "motion" to true, "skipLong" to "десять", "чужое" to 1)).keys)
        assertEquals(1f, BooksFile.PLAYER["tempo"]!!(1)); assertEquals(6f, BooksFile.PLAYER["tempo"]!!(1e300)); assertNull(BooksFile.PLAYER["tempo"]!!("1"))
        assertFalse(BooksFile.parse(file()).hasPrefs)
        assertTrue(BooksFile.parse(file(player = mapOf("tempo" to 1f))).hasPrefs)
        // своего голоса реплик у книги больше нет: старая копия читается, а он в настройки не попадает
        val old = JSONObject(file(book("a", 1))).put("player", JSONObject("""{"quoteVoice":"aidar"}""")).toString()
        assertEquals(1, BooksFile.parse(old).books.size); assertFalse(BooksFile.parse(old).hasPrefs)
    }

    /** Список сроков таймера из чужого файла - только годный, иначе здешний остается. */
    @Test fun timerTermsChecked() {
        val take = BooksFile.PLAYER["timerTerms"]!!
        assertEquals("5,25", take("25, 5, 5")); assertNull(take("0,5")); assertNull(take("")); assertNull(take(15))
        assertEquals("5,25", JSONObject(file(player = mapOf("timerTerms" to "5,25"))).getJSONObject("player").getString("timerTerms"))
    }

    /** Голос и таймер: значение, которого строка настроек не покажет, пропадает, и действует обычное. */
    @Test fun voiceKeysChecked() {
        fun take(k: String, v: Any) = BooksFile.PLAYER[k]!!(v)
        assertEquals("0.75;1.5", take("tempos", "1,5 0,75")); assertNull(take("tempos", "9")); assertNull(take("tempos", 1.5))
        assertEquals("из json шаг приходит Double", 0.1f, take("tempoStep", 0.1)); assertNull(take("tempoStep", 0.3)); assertNull(take("tempoStep", "0.1"))
        assertNull(take("tempoShared", 1))
        assertEquals(2, take("noteWords", 2.0)); assertNull(take("noteWords", 3)); assertEquals(3, take("imageWords", 3)); assertNull(take("imageWords", 4)); for (k in listOf("noteWords", "imageWords")) assertNull(take(k, "1"))
        assertEquals(3, take("skipBrackets", 3)); assertNull(take("skipBrackets", -1))
        assertEquals(4, take("signPairs", 4)); assertNull(take("signPairs", 5)); assertEquals(3, take("signMath", 3)); assertNull(take("signMath", 4)); assertEquals(2, take("signChess", 2)); assertNull(take("signChess", 3))
        assertEquals(0, take("breakPauses", 0)); assertNull(take("breakPauses", 7)); assertEquals(-1, take("leadIn", -1)); assertNull(take("leadIn", 60_000))
        assertEquals(15, take("timerWarnSec", 15.0)); assertNull(take("timerWarnSec", 0)); assertEquals(5, take("timerMoreMin", 5)); assertNull(take("timerMoreMin", -5)); assertNull(take("timerMoreMin", "5"))
        assertEquals(2, take("timerTouch", 2)); assertNull(take("timerTouch", true)); assertNull(take("timerTouch", 9)); assertNull(take("timerVolume", 0))
        assertEquals(300, take("shakeSec", 300)); assertEquals("свое число", 45, take("shakeSec", 45)); assertEquals(150, take("leadIn", 150)); assertEquals(0, take("leadIn", 0)); assertNull(take("leadIn", -2)); assertNull(take("shakeSec", 86_400)); assertNull(take("timerAgain", "true"))
    }

    /** Общий экспорт настроек несет и плеер: новое - из файла, измененное здесь и не названное там - исходное; отбор списков (авторы) в
     * файл не идет и не сбрасывается, а чужого шрифта не берет. */
    @Test fun settingsTravelWithCommonExport() {
        class Phone { val player = FakePrefs(); val reading = FakePrefs(); val dir = java.nio.file.Files.createTempDirectory("phone").toFile()
            val ctx = object : ContextWrapper(null) { override fun getSharedPreferences(name: String, mode: Int) = if (name == "player") player else reading; override fun getFilesDir() = dir; override fun getApplicationContext() = this } }
        val a = Phone(); val b = Phone()
        PlayerPrefs(a.ctx).run { skipLong = 20; tempo = 1.5f; libraryFilter = ru.kost.ruvoice.library.LibFilter.parse("x") }; a.player.edit().putString("libraryFilter", "автор").apply()
        ReadingPrefs(a.ctx).run { scroll = true; fontSizeSp = 30f; typeface = "/чужой/font.ttf" }
        val text = ru.kost.ruvoice.SettingsJson.build(emptyMap(), emptyMap(), emptyMap(), emptySet(), emptySet(), books = BooksFile.settings(a.ctx))
        assertFalse(text, "автор" in text)
        PlayerPrefs(b.ctx).skipShort = 7; b.player.edit().putString("libraryFilter", "свой").apply(); ReadingPrefs(b.ctx).bold = true
        BooksFile.restore(b.ctx, ru.kost.ruvoice.SettingsJson.parse(text).books!!)
        PlayerPrefs(b.ctx).run { assertEquals(20, skipLong); assertEquals(1.5f, tempo); assertEquals(1, skipShort) }; assertEquals("свой", b.player.getString("libraryFilter", ""))
        ReadingPrefs(b.ctx).run { assertTrue(scroll); assertEquals(30f, fontSizeSp); assertFalse(bold); assertEquals("serif", typeface) }
        assertNull("файл прошлой версии плеера не трогает", ru.kost.ruvoice.SettingsJson.parse("{\"app\":\"ruvoice\",\"prefs\":{}}").books)
        a.dir.deleteRecursively(); b.dir.deleteRecursively()
    }

    /** Новая настройка плеера или вида страницы должна попасть и в файл. */
    @Test fun allPrefsListed() {
        fun keys(src: String) = Regex("(?:edit\\(\\)\\.put\\w+|putF|putI|putB|enumOf)\\(\"(\\w+)\"")
            .findAll(File(TestData.root(), "app/src/main/java/ru/kost/ruvoice/$src").readText()).map { it.groupValues[1] }.toSet()
        assertEquals(keys("player/PlayerPrefs.kt"), BooksFile.PLAYER.keys)
        // panelTold: на другом телефоне, как вернуть кнопки, еще не говорили; helpTold - и про справку; textOnly - что на экране сейчас
        assertEquals(keys("reader/ReadingPrefs.kt") + setOf("dayTheme", "nightTheme") - setOf("panelTold", "headerTold", "helpTold", "tapAsked", "textOnly", "fixLast"), BooksFile.READING.keys)
    }

    /** Умолчание есть у каждого ключа, того же типа, какой берет файл, и в его границах. */
    @Test fun everyKeyHasDefault() {
        assertEquals(BooksFile.PLAYER.keys, BooksFile.PLAYER_DEFAULTS.keys)
        assertEquals(BooksFile.READING.keys + setOf("panelTold", "headerTold", "helpTold", "tapAsked", "textOnly"), BooksFile.READING_DEFAULTS.keys)
        for ((k, take) in BooksFile.PLAYER) assertEquals(k, BooksFile.PLAYER_DEFAULTS[k], take(BooksFile.PLAYER_DEFAULTS.getValue(k)))
        for ((k, take) in BooksFile.READING) assertEquals(k, BooksFile.READING_DEFAULTS[k], take(BooksFile.READING_DEFAULTS.getValue(k)))
        assertTrue("один ключ в двух файлах", (BooksFile.PLAYER_DEFAULTS.keys intersect BooksFile.READING_DEFAULTS.keys).isEmpty())
    }

    /** Сменил ли человек настройку: не записано или записано умолчание - нет, и шаг ползунка мимо сотой доли тоже. */
    @Test fun changedAgainstDefault() {
        assertFalse(BooksFile.changed("loudness", null)); assertFalse(BooksFile.changed("loudness", 1f)); assertTrue(BooksFile.changed("loudness", 1.25f))
        assertFalse(BooksFile.changed("lineSpacing", 0.9f + 5 * 0.05f)); assertTrue(BooksFile.changed("lineSpacing", 1.2f))
        assertTrue(BooksFile.changed("footnotes", false)); assertFalse(BooksFile.changed("theme", "PAPER")); assertTrue(BooksFile.changed("timerTerms", "5,25"))
        val sp = FakePrefs(); BooksFile.put(sp, mapOf("tempo" to 2f, "motion" to false)); assertEquals(mapOf<String, Any?>("tempo" to 2f, "motion" to false), sp.all)
        BooksFile.put(sp, mapOf("tempo" to null, "motion" to true)); assertEquals(mapOf<String, Any?>("motion" to true), sp.all)
    }

    /** Пустые настройки: значения те же, что были до таблицы умолчаний. Вид страницы - ReadingPrefsTest. */
    @Test fun emptyPlayerPrefs() {
        val p = PlayerPrefs(object : ContextWrapper(null) { override fun getSharedPreferences(name: String, mode: Int) = FakePrefs() })
        assertEquals("", p.voice); assertEquals(1f, p.tempo); assertEquals(1f, p.loudness); assertFalse(p.clearVoice); assertEquals(0, p.room); assertEquals(0, p.softVoice); assertFalse(p.withMusic); assertFalse(p.navigatorPause)
        assertEquals(HeadsetKey.entries.associateWith { it.act }, p.headset); assertTrue(p.headsetMarkSound)
        assertEquals(1, p.skipShort); assertEquals(10, p.skipLong); assertTrue(p.footnotes); assertFalse(p.highlightWord)
        assertEquals(30, p.timerMinutes); assertEquals(listOf(10, 15, 20, 30, 45, 60, 90, 120), p.timerTerms); assertFalse(p.timerEveryStart)
        assertFalse(p.timerNight); assertEquals(22, p.timerNightFrom); assertEquals(6, p.timerNightTo); assertTrue(p.timerSeconds); assertEquals(2, p.timerWarning); assertFalse(p.timerPause)
        assertTrue(p.motion); assertEquals(2.5f, p.motionThreshold); assertEquals(0.4f, p.stirThreshold); assertEquals(0, p.motionMode); assertTrue(p.motionVibrate)
        assertTrue(p.resumeFromAsleep); assertEquals(2, p.asleepBack); assertEquals(0, p.asleepBackMin); assertTrue(p.illustrationArtwork)
        assertTrue(p.keepBooks); assertEquals(0, p.aheadMinutes); assertEquals(500_000_000L, p.aheadLimit); assertEquals(7, p.aheadDays); assertFalse(p.secondPress); assertEquals(10, p.secondPressSec)
        assertTrue(p.engineTone); assertEquals(0, p.timerChapterMin); assertTrue(p.pressExtends); assertFalse(p.whereAloud); assertEquals(0, p.imageStop); assertFalse(p.barChapter); assertFalse(p.sayNote); assertFalse(p.faceDownPause)
        assertEquals(listOf(0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f), p.tempos); assertEquals(0.05f, p.tempoStep); assertFalse(p.tempoShared); assertNull(p.sharedTempo)
        assertEquals(0, p.noteWords); assertNull(p.noteSound); assertEquals(0, p.imageWords); assertFalse(p.imagesSilent); assertEquals(emptyList<SkipRule>(), p.brackets); assertEquals(1, p.breakPauses); assertEquals(-1, p.leadIn); assertEquals(ru.kost.ruvoice.text.Signs(), p.signs)
        assertEquals(60, p.timerWarnSec); assertEquals(10, p.timerMoreMin); assertEquals(0, p.timerTouch); assertTrue(p.timerVolume); assertEquals(60, p.shakeSec); assertFalse(p.timerAgain)
        assertEquals(800, p.charsPerMin); assertEquals(LibBy.FOLDERS, p.libraryBy); assertEquals(LibSort.NAME, p.librarySort.by); assertEquals(LibSort.OPENED, p.recentSort.by); assertFalse(p.keepFilter); assertFalse(p.readShared)
    }

    /** Управление плеером: в пустых и старых настройках все как раньше, а чужой файл дает умолчание или край, но не падение. */
    @Test fun controlKeysFromAnyFile() {
        val sp = FakePrefs(); val p = PlayerPrefs(object : ContextWrapper(null) { override fun getSharedPreferences(name: String, mode: Int) = sp })
        fun usual() { assertEquals(PlayerRules.BACK_AUTO, p.pauseBack); assertTrue(p.callResume); assertEquals(20, p.duckPercent)
            assertEquals(0, p.markBack); assertTrue(p.markVibrate); assertEquals(10, p.holdMinutes); assertEquals(10, p.backSeconds); assertEquals(5, p.returnMin); assertEquals(1, p.backOver); assertEquals(-1, p.readingSeconds)
            assertEquals(HeadsetAct.MARK, p.shadeFirst); assertEquals(HeadsetAct.TIMER, p.shadeSecond); assertEquals(ShadePart.USUAL, p.shadeLine); assertEquals(0, p.noteOpens)
            assertEquals(HeadsetAct.FORWARD, p.sideShort); assertEquals(HeadsetAct.LONG_FORWARD, p.sideLong); assertFalse(p.panelTimer) }
        usual()
        fun take(vararg v: Pair<String, Any>) = BooksFile.put(sp, v.associate { (k, x) -> k to BooksFile.PLAYER.getValue(k)(x) })
        take("pauseBack" to "три", "callResume" to 1, "duckPercent" to "тихо", "markBack" to true, "markVibrate" to "нет", "backSeconds" to "всегда", "backOver" to 3, "readingSeconds" to 0, "shadeFirst" to "PAUSE", "shadeSecond" to 5, "noteOpens" to 3, "shadeLine" to "ЧТО,ТО", "sideShort" to "BACK", "sideLong" to "", "panelTimer" to 1); usual()
        take("pauseBack" to -9, "duckPercent" to 0); assertEquals(PlayerRules.BACK_MORE, p.pauseBack); assertEquals(5, p.duckPercent)
        take("holdMinutes" to -5); assertEquals("без срока чтение закрылось бы сразу", 1, p.holdMinutes); take("holdMinutes" to 1e12); assertEquals(720, p.holdMinutes)
        take("pauseBack" to 99, "duckPercent" to 900, "markBack" to 77, "backSeconds" to -7); assertEquals(-1, p.backSeconds); assertEquals(50, p.pauseBack); assertEquals(100, p.duckPercent); assertEquals(20, p.markBack)
    }

    /** Паузы: прежние значения читаются как были, предложение и абзац до 20 с, запятая и тире до 3; медленное чтение с ними запоминается. */
    @Test fun pausesFromAnyFile() {
        val sp = FakePrefs(); val p = PlayerPrefs(object : ContextWrapper(null) { override fun getSharedPreferences(name: String, mode: Int) = sp })
        fun take(vararg v: Pair<String, Any>) = BooksFile.put(sp, v.associate { (k, x) -> k to BooksFile.PLAYER.getValue(k)(x) })
        take("engineTone" to false, "pauseSentence" to 175, "pauseParagraph" to 3000, "pauseComma" to 3000, "pauseDash" to 0)
        assertEquals(listOf(175, 3000, 3000, 0), p.tone.run { listOf(sentenceMs, paragraphMs, commaMs, dashMs) })
        val far = 99_000; take("pauseSentence" to far, "pauseParagraph" to 15_000, "pauseComma" to far, "pauseDash" to far)
        assertEquals(listOf(20_000, 15_000, 3000, 3000), p.tone.run { listOf(sentenceMs, paragraphMs, commaMs, dashMs) })
        p.pauseSentence = far; p.pauseComma = far; assertEquals(20_000, p.pauseSentence); assertEquals(3000, p.pauseComma)
        p.charsPerMin = 60; assertEquals(60, p.charsPerMin); p.charsPerMin = 1; assertEquals(20, p.charsPerMin)
    }

    /** Звук между главами: по умолчанию нет; имя из файла берется, только если сам звук на этом телефоне есть. */
    @Test fun chapterSoundOnlyIfHere() {
        val p = PlayerPrefs(object : ContextWrapper(null) { override fun getSharedPreferences(name: String, mode: Int) = FakePrefs() }); assertEquals("", p.chapterSound)
        val dir = tmp.newFolder("sounds"); File(dir, "гонг.wav").writeText("x")
        fun taken(v: String) = BooksFile.parse(BooksFile.build(emptyList(), mapOf("chapterSound" to v, "skipLong" to 5), emptyMap<String, Any>())).sound(dir)
        assertEquals("гонг.wav", taken("гонг.wav")["chapterSound"]); assertEquals("", taken("")["chapterSound"]); assertEquals("*", taken("*")["chapterSound"])
        File(dir, "гонг.wav").delete()
        for (v in listOf("*", "гонг.wav", "нет.wav", "../books.json", "/etc/hosts")) { assertFalse(v, "chapterSound" in taken(v)); assertEquals(5, taken(v)["skipLong"]) }
    }

    /** Картинка под страницей в файле только именем: нет ее на этом телефоне - остается здешняя. */
    @Test fun paperOnlyIfHere() {
        val dir = tmp.newFolder("papers"); val here = "101010-000000-202020-1.jpg"; File(dir, here).writeText("x"); File(dir, "чужое.jpg").writeText("x")
        fun taken(v: String) = BooksFile.parse(BooksFile.build(emptyList(), emptyMap<String, Any>(), mapOf("paperDay" to v, "paperVeil" to 50))).look(dir, dir)
        assertEquals(here, taken(here)["paperDay"]); assertEquals("", taken("")["paperDay"])
        for (v in listOf("101010-000000-202020-2.jpg", "чужое.jpg", "../papers/$here")) { assertFalse(v, "paperDay" in taken(v)); assertEquals(50, taken(v)["paperVeil"]) }
    }

    /** Копии книг отменили бы облачную копию целиком (больше 25 МБ), а при переносе с телефона на телефон нужны. */
    @Test fun backupRules() {
        fun excluded(xml: String, tag: String, domain: String = "file", path: String = "books"): Boolean {
            val root = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File(TestData.root(), "app/src/main/res/xml/$xml")).documentElement
            val at = if (root.tagName == tag) root else root.getElementsByTagName(tag).item(0) as org.w3c.dom.Element
            val all = at.getElementsByTagName("exclude").let { l -> List(l.length) { l.item(it) as org.w3c.dom.Element } }
            assertTrue(all.isNotEmpty())
            return all.any { it.getAttribute("domain") == domain && it.getAttribute("path") == path }
        }
        assertTrue(excluded("backup_rules.xml", "full-backup-content"))
        assertTrue(excluded("data_extraction_rules.xml", "cloud-backup"))
        assertFalse(excluded("data_extraction_rules.xml", "device-transfer"))
        // об уведомлениях на новом телефоне спросить заново
        for ((xml, tag) in listOf("backup_rules.xml" to "full-backup-content", "data_extraction_rules.xml" to "cloud-backup", "data_extraction_rules.xml" to "device-transfer"))
            assertTrue(tag, excluded(xml, tag, "sharedpref", "device.xml"))
    }
}
