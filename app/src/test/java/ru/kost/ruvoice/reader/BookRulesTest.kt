package ru.kost.ruvoice.reader

import org.junit.Assert.*
import org.junit.Test
import ru.kost.ruvoice.player.BookEntry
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

    @Test fun iconOpensUnfinishedBook() {
        assertTrue(BookRules.resumes(entry("a", 0, 1000)) { false })
        assertTrue("длина неизвестна", BookRules.resumes(entry("a", 10, 0)) { false })
        assertFalse("дочитана", BookRules.resumes(entry("a", 999_800, 1_000_000)) { false })
        assertFalse("файла нет", BookRules.resumes(entry("a", 10, 1000)) { it == "a" })
        assertFalse("книг нет", BookRules.resumes(null) { false })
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
