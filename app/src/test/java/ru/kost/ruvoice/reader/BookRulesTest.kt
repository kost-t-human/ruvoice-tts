package ru.kost.ruvoice.reader

import org.junit.Assert.*
import org.junit.Test
import ru.kost.ruvoice.library.LibStage
import ru.kost.ruvoice.library.LibState
import ru.kost.ruvoice.player.BookEntry
import ru.kost.ruvoice.player.ParaEdit
import ru.kost.ruvoice.player.Place
import ru.kost.ruvoice.reader.BookRules.Day
import java.util.TimeZone

class BookRulesTest {
    private fun entry(uri: String, position: Int = 0, length: Int = 0) =
        BookEntry(uri, "К", "", position, 0, emptyList(), null, false, emptyList(), length = length)

    @Test fun percentAndFinished() {
        assertEquals(37, BookRules.percent(entry("a", 370_500, 1_000_000)))
        assertEquals("начата, но меньше процента", 1, BookRules.percent(entry("a", 10, 1_000_000)))
        assertEquals("не дочитана - не 100", 99, BookRules.percent(entry("a", 999_000, 1_000_000)))
        assertEquals(0, BookRules.percent(entry("a", 0, 1000)))
        assertNull("длина неизвестна: запись старой версии", BookRules.percent(entry("a", 10, 0)))
        assertTrue(BookRules.finished(entry("a", 999_800, 1_000_000)))
        assertFalse(BookRules.finished(entry("a", 999_000, 1_000_000)))
        assertFalse("короткая книга, еще не начата", BookRules.finished(entry("a", 0, 100)))
        assertFalse(BookRules.finished(entry("a", 10, 0)))
    }

    /** Дочитана - дошла до конца или отмечена рукой, где бы ни стояло место. */
    @Test fun stages() {
        assertEquals(LibStage.NEW, BookRules.stage(entry("a", 0, 1000))); assertEquals(LibStage.STARTED, BookRules.stage(entry("a", 10, 1_000_000)))
        assertEquals("запись старой версии", LibStage.STARTED, BookRules.stage(entry("a", 10, 0)))
        assertEquals(LibStage.FINISHED, BookRules.stage(entry("a", 999_800, 1_000_000)))
        for (e in listOf(entry("a", 430_000, 1_000_000), entry("a"))) assertEquals(LibStage.FINISHED, BookRules.stage(e.copy(finishedAt = 5)))
        assertFalse("отметка рукой", BookRules.atEnd(entry("a", 430_000, 1_000_000).copy(finishedAt = 5)))
    }

    /** Остаток в минутах, до десяти: по скорости на темпе 1 и темпу книги. */
    @Test fun timeLeft() {
        fun left(position: Int, tempo: Float, length: Int = 1_000_000) = BookRules.left(entry("a", position, length).copy(tempo = tempo), 1000)
        assertEquals(570, left(430_000, 1f)); assertEquals(290, left(430_000, 2f)); assertEquals("5 ч 26 мин", 330, left(674_000, 1f))
        assertEquals("меньше десяти минут", 10, left(998_000, 1f))
        assertEquals("не слушали", 0, left(430_000, 0f)); assertEquals("не начинали", 0, left(0, 1f)); assertEquals("длины нет", 0, left(10, 1f, 0)); assertEquals("дочитана", 0, left(999_900, 1f))
        assertEquals(LibState(LibStage.STARTED, 43, 570), BookRules.state(entry("a", 430_000, 1_000_000).copy(tempo = 1f), 1000))
        assertEquals("у дочитанной только это", LibState(LibStage.FINISHED), BookRules.state(entry("a", 430_000, 1_000_000).copy(tempo = 1f, finishedAt = 5), 1000))
        assertEquals(LibState(), BookRules.state(entry("a", 0, 1000), 1000))
        // темп общий: остаток на нем, а не на своем; не слушали - по-прежнему неизвестно
        fun shared(own: Float, all: Float?) = BookRules.left(BookRules.paced(entry("a", 430_000, 1_000_000).copy(tempo = own), all), 1000)
        assertEquals(listOf(570, 290, 0), listOf(shared(1f, null), shared(1f, 2f), shared(0f, 2f)))
    }

    /** Читали молча: начата, и процент по странице; голос потом страницу стирает. */
    @Test fun readByEyes() {
        val e = entry("a", 0, 1_000_000).copy(view = 300_000)
        assertEquals(LibState(LibStage.STARTED, 30), BookRules.state(e, 1000)); assertEquals(60, BookRules.percent(e.copy(position = 100_000, view = 600_000)))
        assertEquals("открыли и не листали", LibStage.NEW, BookRules.stage(e.copy(view = 0)))
    }

    /** Для порядка и фильтра: точная доля и остаток на темпе книги, а не слушали - на темпе плеера; дочитанную слушать нечего. */
    @Test fun seenForShelf() {
        fun seen(e: BookEntry) = BookRules.seen(e, 1000, 2f)
        seen(entry("a", 250, 1000).copy(tempo = 1.5f, openedAt = 7, bookmarks = listOf(Place(1, 1, "м")))).run { assertEquals(0.25, part!!, 1e-9); assertEquals(500.0, rest!!, 1e-9); assertEquals(7L, opened); assertEquals(1000, length); assertTrue(marks); assertFalse(edits) }
        seen(entry("a", 0, 1000).copy(edits = listOf(ParaEdit(-1, 0, 1, "а", "б")))).run { assertEquals(0.0, part!!, 1e-9); assertEquals(500.0, rest!!, 1e-9); assertTrue(edits); assertFalse(marks) }
        seen(entry("a", 0, 0).copy(finishedAt = 5)).run { assertEquals("отмечена не открывая", 1.0, part!!, 1e-9); assertNull(rest) }
        seen(entry("a", 10, 0)).run { assertNull(part); assertNull(rest) }
    }

    @Test fun iconOpensUnfinishedBook() {
        assertTrue(BookRules.resumes(entry("a", 0, 1000)) { false })
        assertTrue("длина неизвестна", BookRules.resumes(entry("a", 10, 0)) { false })
        assertFalse("дочитана", BookRules.resumes(entry("a", 999_800, 1_000_000)) { false })
        assertFalse("отмечена рукой", BookRules.resumes(entry("a", 10, 1000).copy(finishedAt = 5)) { false })
        assertFalse("файла нет", BookRules.resumes(entry("a", 10, 1000)) { it == "a" })
        assertFalse("книг нет", BookRules.resumes(null) { false })
    }

    /** Одноименные книги отличает самое короткое, что у всех разное; книга без пары ничего не получает. */
    @Test fun twinsToldApart() {
        fun book(uri: String, title: String = "Мост", author: String = "Петров") = entry(uri).copy(title = title, author = author)
        fun twins(vararg about: List<String>) = BookRules.twins(about.indices.map { book("$it", if (it % 2 == 0) "Мост" else "мост ") } + book("один", "Сад") + book("чужой", author = "Иванов")) { about[it.uri.toInt()] }
        assertEquals("формата хватает", mapOf("0" to "FB2", "1" to "EPUB"), twins(listOf("FB2", "Дом", "вчера"), listOf("EPUB", "Дом", "вчера")))
        assertEquals("формат один - папка", mapOf("0" to "Дом", "1" to "Лем"), twins(listOf("FB2", "Дом", "вчера"), listOf("FB2", "Лем", "вчера")))
        assertEquals("порознь мало", mapOf("0" to "FB2, Дом", "1" to "FB2, Лем", "2" to "TXT, Дом"), twins(listOf("FB2", "Дом", "1"), listOf("FB2", "Лем", "2"), listOf("TXT", "Дом", "3")))
        assertEquals("совпали и они", mapOf("0" to "FB2, вчера", "1" to "FB2, сегодня"), twins(listOf("FB2", "", "вчера"), listOf("FB2", "", "сегодня")))
        assertEquals("у одной папка неизвестна", mapOf("0" to "FB2, Дом", "1" to "FB2"), twins(listOf("FB2", "Дом", "1"), listOf("FB2", "", "2")))
        assertTrue(BookRules.twins(listOf(book("a"), book("b", "Сад"))) { error("без пары не спрашивают") }.isEmpty())
    }

    @Test fun formatAndFolder() {
        assertEquals(listOf("FB2", "FB2", "EPUB", "", "", "TXT"), listOf("Мост.fb2", "Мост.fb2.zip", "a.b.EPUB", "Мост", "Глава 1. Начало", "dir/1.txt").map(BookRules::format))
        assertEquals("хвост названия - не формат", listOf("ZIP", "ZIP", "PDF", "TXT", ""), listOf("Книга.zip", "Книга.Лем.zip", "Дом.pdf", "a.txt.gz", "Книга.Лем").map(BookRules::format))
        assertEquals(listOf("Лем", "", "", "Download"), listOf("primary:Books/Лем/a.fb2", "primary:a.fb2", "msf:123", "raw:/storage/emulated/0/Download/a.fb2").map(BookRules::folder))
    }

    @Test fun dayNames() {
        val z = TimeZone.getTimeZone("Europe/Moscow"); val h = 3_600_000L
        val now = 1_797_900_000_000L.let { it - (it + 3 * h) % (24 * h) + h }   // час ночи по Москве
        assertEquals(Day.TODAY, BookRules.day(now - h / 2, now, z))
        assertEquals("два часа назад, но до полуночи", Day.YESTERDAY, BookRules.day(now - 2 * h, now, z))
        assertEquals(Day.EARLIER, BookRules.day(now - 26 * h, now, z))
        assertEquals("часы перевели назад", Day.TODAY, BookRules.day(now + 5 * h, now, z))
    }

    @Test fun archiveNames() {
        assertEquals(listOf("a.fb2", "Том 1/книга.txt", "вложенный.zip!/книга.txt"), BookRules.names(listOf("Том 1/a.fb2", "Том 1/книга.txt", "вложенный.zip!/книга.txt")))
    }

    @Test fun lostAccess() {
        val granted = setOf("content://docs/1")
        fun lost(uri: String) = BookRules.lost(uri, granted) { it == "/data/books/a.fb2" }
        assertFalse(lost("content://docs/1"))
        assertTrue("права на uri нет", lost("content://docs/2"))
        assertFalse(lost("file:///data/books/a.fb2"))
        assertTrue("копии больше нет", lost("file:///data/books/b.fb2"))
        val folder = setOf("content://docs/tree/mem%3ABooks")
        fun inFolder(uri: String) = !BookRules.lost(uri, folder) { false }
        assertTrue("по праву на папку", inFolder("content://docs/tree/mem%3ABooks/document/mem%3ABooks%2Fa.fb2"))
        assertFalse("папку убрали", inFolder("content://docs/tree/mem%3AOld/document/mem%3AOld%2Fa.fb2")); assertFalse("тот же файл без папки", inFolder("content://docs/document/mem%3ABooks%2Fa.fb2"))
    }

    /** Чужая ссылка на внутренний файл приложения не открывается, копии книг и файлы на карте - да. */
    @Test fun insideFilesRefused() {
        val books = "/data/data/ru.kost.ruvoice/files/books"
        fun inside(p: String) = BookRules.inside(p, "ru.kost.ruvoice", books)
        assertTrue(inside("/data/data/ru.kost.ruvoice/shared_prefs/ruvoice.xml")); assertTrue(inside("/data/user/0/ru.kost.ruvoice/files/books.json"))
        assertTrue(inside("/data/user_de/0/ru.kost.ruvoice/files/x.txt")); assertTrue(inside("$books-other/a.fb2"))
        assertFalse(inside("$books/a.fb2")); assertFalse(inside("/storage/emulated/0/Android/data/ru.kost.ruvoice/files/a.fb2")); assertFalse(inside("/storage/emulated/0/Books/a.fb2"))
    }
}
