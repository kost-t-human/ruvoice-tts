package ru.kost.ruvoice.reader

import org.junit.Assert.*
import org.junit.Test
import ru.kost.ruvoice.book.*
import ru.kost.ruvoice.library.LibBook
import ru.kost.ruvoice.player.BookEntry
import ru.kost.ruvoice.player.OwnText
import ru.kost.ruvoice.player.ParaEdit

class TakeRulesTest {
    private fun doc(vararg t: String): BookDoc { var at = 0; return BookDoc("Мост 2", "Петров", "ru", listOf(Chapter("", t.map { Para(ParaKind.TEXT, it, emptyList(), emptyList(), at).also { p -> at += p.text.length + 1 } })), emptyMap(), null) }
    private fun whole(word: String, say: String) = ParaEdit(ParaEdit.BOOK, 0, 0, say, word)
    private fun book(uri: String, vararg e: ParaEdit) = BookEntry(uri, "Книга $uri", "Петров", 5, 1, emptyList(), null, false, e.toList(), content = uri)
    private fun lib(id: String, n: Double?, series: String = "Мосты") = LibBook("content://x/tree/B", id, "", id, 1, 1, id, series = series, number = n)
    private fun find(d: BookDoc, vararg all: BookEntry, books: List<LibBook> = emptyList(), uri: String = "c") =
        TakeRules.find(all.toList(), uri, d, { books }, { u -> books.firstOrNull { it.id == u }?.file })!!
    private fun TakeFrom.text() = picks.map { "${it.edit.word} ${it.n}" }

    /** Только правки на всю книгу и только слова, которые здесь есть; считаются места, где правка сработает. */
    @Test fun wordsMetHere() {
        val d = doc("Орм и Лисса. Орма не видно, ОРМ ушел.", "О\u00ADрм встал. Старый,  замок и замок.")
        val t = find(d, book("a", whole("орм", "+Орм"), whole("старый, замок", "ст+арый, зам+ок"), whole("лисса", "Лисс+а"), whole("марта", "М+арта"), ParaEdit(0, 0, 3, "место", "Орм")), book("c"))
        assertEquals(listOf("орм 3", "старый, замок 1", "лисса 1"), t.from.single().text()); assertNull("не серия", t.series); assertFalse(t.offered)
        assertTrue("нечего брать", find(d, book("a", whole("марта", "М+арта")), book("c")).from.isEmpty())
        assertTrue("сама у себя", find(d, book("c", whole("орм", "+Орм"))).from.isEmpty())
        assertNull("велели бросить", TakeRules.find(listOf(book("a", whole("орм", "+Орм"))), "c", d, { emptyList() }, { null }) { true })
    }

    /** Свое чтение слова сильнее: такая правка не предлагается вовсе, а место, где свое, не в счет. */
    @Test fun ownStays() {
        val d = doc("Старый замок. Замок у реки. Замок."); val from = book("a", whole("замок", "зам+ок"), whole("старый замок", "дворец"))
        assertTrue("и фраза, которая заглушила бы свое слово", find(d, from, book("c", whole("замок", "з+амок"))).from.isEmpty())
        assertEquals("места с правкой не в счет", listOf("замок 2", "старый замок 1"), find(d, from, book("c", ParaEdit(0, 14, 19, "з+амок", "Замок"))).from.single().text())
        val phrase = book("c", whole("старый замок", "крепость"))
        assertEquals("своя фраза цела, слово - в остальных местах", listOf("замок 2"), find(d, from, phrase).from.single().text())
        // записано - и свое читается, как раньше
        val para = d.chapters[0].paras[0]; val now = phrase.edits + TakeRules.fresh(phrase.edits, from.edits)
        assertEquals(listOf("крепость", "зам+ок", "зам+ок"), Pronounce.at(para, now).sortedBy { it.from }.map { it.replacement.lowercase() })
    }

    /** Отмена: прежний список как был, а правка, сделанная после взятия, на месте. */
    @Test fun takeAndUndo() {
        val was = listOf(ParaEdit(0, 0, 6, "х", "Старый"), whole("река", "р+ека")); val other = listOf(whole("замок", "зам+ок"), whole("река", "рек+а"), whole("орм", "+Орм"), ParaEdit(3, 0, 1, "y", "z"))
        val got = TakeRules.fresh(was, other); assertEquals(listOf("замок", "орм"), got.map { it.word })
        val taken = was + got; assertEquals("дважды не берется", emptyList<ParaEdit>(), TakeRules.fresh(taken, other))
        assertEquals(was, taken - got.toSet())
        val p = Para(ParaKind.TEXT, "Старый замок.", emptyList(), emptyList(), 0); val word = Pronounce(p, 7..11)
        val later = word.save(taken, "крепость", Pronounce.Scope.BOOK) + ParaEdit(50, 0, 2, "new", "он")
        assertEquals(was + whole("замок", "крепость") + ParaEdit(50, 0, 2, "new", "он"), later - got.toSet())
    }

    /** Свой текст: ни из него, ни в него. */
    @Test fun ownTextApart() {
        val d = doc("Орм ушел."); val mine = "file:///data/x/books/${OwnText.name("a".repeat(40))}"; val e = whole("орм", "+Орм")
        assertTrue(find(d, book(mine, e), book("c")).from.isEmpty()); assertTrue(find(d, book("a", e), book(mine), uri = mine).from.isEmpty())
        assertEquals(1, find(d, book("a", e), book("c")).from.size)
    }

    /** Предлагается ближайший прошлый том, где есть что взять: ни следующий, ни чужая серия. */
    @Test fun nearestVolume() {
        val d = doc("Орм и Лисса."); val e = whole("орм", "+Орм")
        val books = listOf(lib("z", 0.0), lib("a", 1.0), lib("b", 2.0), lib("c", 3.0), lib("e", 4.0), lib("x", 2.5, "Другая"), lib("n", null))
        fun series(vararg all: BookEntry) = find(d, *all, book("c"), books = books).series?.book?.uri
        assertEquals("a", series(book("z", e), book("a", e), book("b", whole("марта", "М+арта")), book("e", e), book("x", e), book("n", e)))
        assertEquals("b", series(book("a", e), book("b", e))); assertNull(series(book("e", e), book("x", e), book("n", e)))
        assertNull("нет в библиотеке", find(d, book("a", e), book("c"), books = books.filter { it.id != "c" }).series)
        assertTrue(find(d, book("a", e), book("c").copy(offered = true), books = books).offered)
        assertTrue("записи еще нет: запомнить, что сказали, некуда", find(d, book("a", e), books = books).offered)
    }
}
