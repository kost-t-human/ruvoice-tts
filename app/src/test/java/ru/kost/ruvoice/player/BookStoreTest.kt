package ru.kost.ruvoice.player

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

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
}
