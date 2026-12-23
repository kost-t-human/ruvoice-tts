package ru.kost.ruvoice.reader

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import ru.kost.ruvoice.player.BookEntry
import ru.kost.ruvoice.player.BookStore
import ru.kost.ruvoice.player.ParaEdit
import ru.kost.ruvoice.player.Place
import java.io.File

/** Выбор нескольких книг и отмена удаления. */
class BookBinTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun book(c: String, at: Long) = BookEntry("content://b/$c", "Книга $c", "Лем", 123, at, emptyList(), null, false,
        listOf(ParaEdit(40, 1, 4, "зам+ок", "замок")), content = c, length = 5000, bookmarks = listOf(Place(9, 90, "Он встал", "заметка", 95)))
    private fun uris(vararg c: String) = c.mapTo(HashSet()) { "content://b/$it" }

    @Test fun pickAllTakesVisible() {
        val a = BookRules.pick(emptySet(), "a"); assertEquals(setOf("a"), a); assertEquals(emptySet<String>(), BookRules.pick(a, "a"))
        // выбранная до поиска остается, хоть ее и не видно
        val all = BookRules.pickAll(a, listOf("b", "c")); assertEquals(setOf("a", "b", "c"), all)
        assertEquals("видимые сняты, невидимая нет", a, BookRules.pickAll(all, listOf("b", "c")))
        assertEquals("одной не хватало - выбраны все", all, BookRules.pickAll(setOf("a", "b"), listOf("b", "c")))
        assertFalse("ничего не видно", BookRules.allPicked(a, emptyList())); assertEquals(a, BookRules.pickAll(a, emptyList()))
    }

    /** Пока можно отменить, в файле списка не тронуто ничего; вышел срок - уходят все разом, и общая папка их не вернет. */
    @Test fun undoReturnsEverything() {
        val f = File(tmp.newFolder(), "books.json"); val s = BookStore(f); val l = listOf(book("c", 3), book("b", 2), book("a", 1)); s.edit { l }
        val was = f.readText(); val bin = BookBin(); fun shown() = s.all().filter { it.uri !in bin.hidden }
        bin.put(uris("a", "c")); assertEquals(listOf(l[1]), shown()); assertEquals("процесс умер - книги на месте", was, f.readText())
        bin.undo(); assertEquals(l, shown()); assertEquals(emptySet<String>(), bin.take())
        bin.put(uris("a", "c")); val out = bin.take(); assertEquals(uris("a", "c"), out)
        bin.undo(); assertEquals("поздно", listOf(l[1]), shown())
        bin.put(uris("b")); assertEquals("прежние еще уходят", emptyList<BookEntry>(), shown()); bin.undo()
        s.remove(out); bin.done(out); assertEquals(listOf(l[1]), shown()); assertEquals(listOf(l[1]), BookStore(f).all())
        assertEquals("из общей папки не вернулись", 0, s.merge(l, auto = true))
        assertEquals(emptySet<String>(), bin.hidden)
    }

    /** Список не записался: не пропала ни одна из нескольких. */
    @Test fun fullDiskKeepsAll() {
        val dir = tmp.newFolder(); val f = File(dir, "books.json"); val s = BookStore(f); val l = listOf(book("b", 2), book("a", 1)); s.edit { l }
        val was = f.readText(); assertTrue(dir.setWritable(false))
        try { s.remove(uris("a", "b")); org.junit.Assume.assumeTrue("права root", false) } catch (e: java.io.IOException) { } finally { dir.setWritable(true) }
        assertEquals(was, f.readText()); assertEquals(l, s.all())
    }
}
