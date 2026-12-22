package ru.kost.ruvoice.player

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import ru.kost.ruvoice.R
import ru.kost.ruvoice.TestData
import ru.kost.ruvoice.UserError
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class BooksFileTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun book(content: String, at: Long, position: Int = 100, uri: String = "content://old/$content") = BookEntry(
        uri, "Туман $content", "Петров", position, at, listOf(AwakeMark(5, 100)), 10..20, true, listOf(ParaEdit(40, 1, 4, "ударение")),
        pausedAt = at + 5, content = content, length = 5000, places = listOf(Place(7, 70, "Над рекой")),
        bookmarks = listOf(Place(9, 90, "Он \"встал\"")), sessionStart = Place(3, 30, "Да."), view = 50, tempo = 1.5f, voice = "xenia")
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
        val e = book("x", now + 1_000_000, -7).copy(title = "Т".repeat(5000), marks = listOf(AwakeMark(-1, 1)), slept = -9..-3, sessionStart = bad, view = -50,
            edits = listOf(ParaEdit(-1, 0, 1, "а"), ParaEdit(1, -2, 1, "а"), ParaEdit(1, 5, 2, "а"), ParaEdit(1, 0, 2, "а".repeat(5000)), ParaEdit(1, 0, 2, "да")),
            places = List(50) { Place(it, it.toLong(), "м") } + bad, bookmarks = List(3000) { Place(it, it.toLong(), "м") } + bad)
        val got = books(e).single()
        assertEquals(0, got.position); assertTrue(got.openedAt in now..System.currentTimeMillis()); assertTrue(got.pausedAt <= System.currentTimeMillis())
        assertTrue(got.marks.isEmpty()); assertNull(got.slept); assertNull(got.sessionStart); assertEquals(-1, got.view)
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
        assertEquals(1f, BooksFile.PLAYER["tempo"]!!(1)); assertEquals(3f, BooksFile.PLAYER["tempo"]!!(1e300)); assertNull(BooksFile.PLAYER["tempo"]!!("1"))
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

    /** Новая настройка плеера или вида страницы должна попасть и в файл. */
    @Test fun allPrefsListed() {
        fun keys(src: String) = Regex("(?:edit\\(\\)\\.put\\w+|putF|putI|putB|enumOf)\\(\"(\\w+)\"")
            .findAll(File(TestData.root(), "app/src/main/java/ru/kost/ruvoice/$src").readText()).map { it.groupValues[1] }.toSet()
        assertEquals(keys("player/PlayerPrefs.kt"), BooksFile.PLAYER.keys)
        // panelTold: на другом телефоне, как вернуть кнопки, еще не говорили
        assertEquals(keys("reader/ReadingPrefs.kt") + setOf("dayTheme", "nightTheme") - "panelTold", BooksFile.READING.keys)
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
