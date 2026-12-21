package ru.kost.ruvoice.player

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class BookStoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun entry(uri: String, opened: Long) = BookEntry(
        uri, "Название $uri", "Автор", 123, opened, listOf(AwakeMark(5, 100L), AwakeMark(9, 200L)), 10..20, true,
        listOf(ParaEdit(40, 1, 4, "ударение")))

    @Test fun roundTrip() {
        val f = tmp.newFile("books.json")
        val s = BookStore(f)
        val a = entry("content://a", 1000); val b = entry("file:///b", 2000).copy(slept = null, stoppedByTimer = false, edits = emptyList())
        s.put(a); s.put(b)
        val s2 = BookStore(f)
        assertEquals(listOf(b, a), s2.all())
        assertEquals(a, s2.get("content://a"))
        s2.remove("content://a")
        assertEquals(listOf(b), BookStore(f).all())
    }

    @Test fun corruptFileGivesEmpty() {
        val f = tmp.newFile("books.json"); f.writeText("\u0000{мусор[[")
        assertTrue(BookStore(f).all().isEmpty())
    }

    @Test fun corruptEntrySkippedOthersKept() {
        val f = tmp.newFile("books.json")
        val good = entry("content://a", 1)
        BookStore(f).put(good)
        f.writeText(f.readText().dropLast(1) + ",{\"uri\":\"x\"},5]")
        val s = BookStore(f)
        assertEquals(listOf(good), s.all())
        s.put(entry("content://b", 2))
        assertEquals(2, BookStore(f).all().size)
    }

    @Test fun unreadableFileBackedUp() {
        val f = tmp.newFile("books.json"); f.writeText("не json")
        val s = BookStore(f)
        assertTrue(s.all().isEmpty())
        s.put(entry("content://a", 1))
        assertEquals("не json", File(f.path + ".bak").readText())
        assertEquals(1, s.all().size)
    }

    @Test fun allEntriesUnreadableBackedUp() {
        val f = tmp.newFile("books.json"); val old = """[{"uri":"x","новое":1}]"""; f.writeText(old)
        val s = BookStore(f)
        assertTrue(s.all().isEmpty())
        s.put(entry("content://a", 1))
        assertEquals(old, File(f.path + ".bak").readText())
        assertEquals(1, s.all().size)
    }

    @Test fun concurrentPutsKeepAll() {
        val f = tmp.newFile("books.json")
        val ts = (0..1).map { t -> Thread { val s = BookStore(f); for (i in 0 until 50) s.put(entry("content://$t/$i", i.toLong())) } }
        ts.forEach { it.start() }; ts.forEach { it.join() }
        assertEquals(100, BookStore(f).all().size)
    }
}
