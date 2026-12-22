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
        bookmarks = listOf(Place(9, 90, "Он \"встал\"")), sessionStart = Place(3, 30, "Да."), view = 50, tempo = 1.5f)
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

    @Test fun laterPlaceAndAllBookmarks() {
        val here = book("a", 1000, 100, "content://here").copy(title = "Свое имя", bookmarks = listOf(Place(9, 90, "мое"), Place(30, 300, "позже")),
            edits = listOf(ParaEdit(40, 1, 4, "мое"), ParaEdit(40, 8, 9, "и это")))
        val there = book("a", 2000, 700).copy(bookmarks = listOf(Place(9, 95, "их"), Place(20, 200, "их")), tempo = 2f, playing = true,
            edits = listOf(ParaEdit(40, 1, 4, "их"), ParaEdit(41, 1, 4, "их")))
        val s = store(); s.put(here)
        assertEquals(1, s.merge(books(there)))
        val e = s.all().single()
        assertEquals("content://here", e.uri); assertEquals("Свое имя", e.title)
        assertEquals(700, e.position); assertEquals(2000, e.openedAt); assertEquals(2f, e.tempo); assertFalse(e.playing)
        assertEquals("в порядке, как ставили; на одном месте - здешняя", listOf("мое", "их", "позже"), e.bookmarks.map { it.words })
        assertEquals(listOf("мое", "и это", "их"), e.edits.map { it.replacement })
        assertEquals(0, s.merge(books(there)))

        val t = store(); t.put(here.copy(openedAt = 3000, playing = true))
        t.merge(books(there))
        val mine = t.all().single()
        assertEquals("здесь читали позже", 100, mine.position); assertEquals(1.5f, mine.tempo); assertTrue(mine.playing)
        assertEquals(3, mine.bookmarks.size)
    }

    /** Запись без темпа и длины (старая версия на том телефоне) не стирает здешние. */
    @Test fun oldVersionKeepsLocalTempo() {
        val s = store(); s.put(book("a", 1000))
        s.merge(books(book("a", 2000).copy(tempo = 0f, length = 0)))
        assertEquals(1.5f, s.all().single().tempo); assertEquals(5000, s.all().single().length)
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
    }

    /** Новая настройка плеера или вида страницы должна попасть и в файл. */
    @Test fun allPrefsListed() {
        fun keys(src: String) = Regex("(?:edit\\(\\)\\.put\\w+|putF|putI|putB|enumOf)\\(\"(\\w+)\"")
            .findAll(File(TestData.root(), "app/src/main/java/ru/kost/ruvoice/$src").readText()).map { it.groupValues[1] }.toSet()
        assertEquals(keys("player/PlayerPrefs.kt"), BooksFile.PLAYER.keys)
        assertEquals(keys("reader/ReadingPrefs.kt") + setOf("dayTheme", "nightTheme"), BooksFile.READING.keys)
    }

    /** Копии книг отменили бы облачную копию целиком (больше 25 МБ), а при переносе с телефона на телефон нужны. */
    @Test fun bookCopiesNotInCloud() {
        fun excluded(xml: String, tag: String): Boolean {
            val root = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File(TestData.root(), "app/src/main/res/xml/$xml")).documentElement
            val at = if (root.tagName == tag) root else root.getElementsByTagName(tag).item(0) as org.w3c.dom.Element
            val all = at.getElementsByTagName("exclude").let { l -> List(l.length) { l.item(it) as org.w3c.dom.Element } }
            assertTrue(all.isNotEmpty())
            return all.any { it.getAttribute("domain") == "file" && it.getAttribute("path") == "books" }
        }
        assertTrue(excluded("backup_rules.xml", "full-backup-content"))
        assertTrue(excluded("data_extraction_rules.xml", "cloud-backup"))
        assertFalse(excluded("data_extraction_rules.xml", "device-transfer"))
    }
}
