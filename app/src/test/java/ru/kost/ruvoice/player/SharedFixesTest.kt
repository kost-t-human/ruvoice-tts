package ru.kost.ruvoice.player

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import ru.kost.ruvoice.Dicts
import ru.kost.ruvoice.Dicts.Kind
import ru.kost.ruvoice.UserError
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.book.BookParser
import ru.kost.ruvoice.book.Chapter
import ru.kost.ruvoice.book.Para
import ru.kost.ruvoice.book.ParaKind
import java.io.File

/** Правки произношения и "не читать" через общую папку: у каждого телефона свои книги и словари, между ними ходят только файлы. */
class SharedFixesTest {
    @get:Rule val tmp = TemporaryFolder()
    private val now = System.currentTimeMillis()
    private val uri = "content://here"

    private inner class Phone(private val on: Boolean = true) {
        val root: File = tmp.newFolder(); val store = BookStore(File(root, "books.json"))
        var into = Dicts.MAIN; var ahead = 0L; var off = ""
        private fun sync(k: Kind, there: Fixes<String, String>? = null) = OwnLines.sync(root, k, into, there, { it != off }, System.currentTimeMillis() + ahead)
        fun file(): String { val l = if (on) Kind.values().associateWith { sync(it).first } else emptyMap()
            return BooksFile.build(store.all().let { b -> if (on) b else b.map(BooksFile::bare) }, emptyMap<String, Any>(), emptyMap<String, Any>(), l) }
        /** Сменилось ли что нибудь. */
        fun take(file: String, open: String? = null): Boolean = BooksFile.parse(file).let { f ->
            val books = store.merge(if (on) f.books else f.books.map(BooksFile::bare), auto = true, open = open) > 0
            if (on) f.lines.map { (k, l) -> sync(k, l).second }.any { it } || books else books
        }
        fun edits(at: Long, change: (List<ParaEdit>) -> List<ParaEdit>) = store.update(uri, at) { it.copy(edits = change(it.edits)) }
        fun skips(at: Long, change: (List<SkipRule>) -> List<SkipRule>) = store.update(uri, at) { it.copy(skips = change(it.skips)) }
        val book get() = store.all().single()
        val said get() = book.edits.map { it.replacement }.toSet()
        fun dict(name: String = Dicts.MAIN, kind: Kind = Kind.STRESS) = Dicts.file(root, kind, name)
        /** Список сменил человек во время [at]. */
        fun write(text: String, at: Long, name: String = Dicts.MAIN, kind: Kind = Kind.STRESS) = dict(name, kind).run { parentFile!!.mkdirs(); writeText(text); setLastModified(at) }
        fun lines(name: String = Dicts.MAIN, kind: Kind = Kind.STRESS) = dict(name, kind).readLines().filter { it.isNotEmpty() }
    }
    private fun entry(vararg e: ParaEdit) = BookEntry(uri, "Туман", "Петров", 100, 1000, emptyList(), null, false, e.toList(), content = "a", length = 5000, parser = BookParser.VERSION)
    private fun phone(vararg e: ParaEdit, on: Boolean = true) = Phone(on).apply { store.put(entry(*e)) }
    private val castle = ParaEdit(ParaEdit.BOOK, 0, 0, "з+амок", "замок"); private val river = ParaEdit(40, 1, 5, "рек+а", "река")
    /** Обменялись оба, и второй раз менять нечего. */
    private fun swap(a: Phone, b: Phone) { a.take(b.file()); b.take(a.file()); a.take(b.file()); assertFalse(b.take(a.file())); assertFalse(a.take(b.file())) }

    @Test fun addedAndRemoved() {
        val a = phone(); val b = phone()
        a.edits(now - 9000) { it + castle + river }; a.skips(now - 9000) { it + SkipRule.Line("Сайт") + SkipRule.Brackets(true) }; swap(a, b)
        assertEquals(listOf(castle, river), b.book.edits); assertEquals(listOf(SkipRule.Line("Сайт"), SkipRule.Brackets(true)), b.book.skips)
        val old = a.file()
        b.edits(now - 5000) { it - castle }; b.skips(now - 5000) { it - SkipRule.Line("Сайт") }
        assertFalse("прежний файл удаленное не возвращает", b.take(old)); swap(a, b)
        for (p in listOf(a, b)) { assertEquals(listOf(river), p.book.edits); assertEquals(listOf(SkipRule.Brackets(true)), p.book.skips) }
        // "Отменить" и новый телефон с прежним файлом
        a.edits(now - 3000) { it + castle }; swap(a, b); assertEquals(setOf("рек+а", "з+амок"), b.said)
        assertEquals("запись цела на диске", b.store.all(), BookStore(File(b.root, "books.json")).all())
        assertEquals("открытой книге достается тоже", listOf(river, castle), phone().apply { take(a.file(), open = uri) }.book.edits)
    }

    @Test fun laterWins() {
        val a = phone(); val b = phone()
        a.edits(now - 5000) { it + castle }; b.edits(now - 4000) { it + castle.copy(replacement = "зам+ок") }; swap(a, b)
        assertEquals(setOf("зам+ок"), a.said); assertEquals(setOf("зам+ок"), b.said)
        a.edits(now - 3000) { emptyList() }; b.edits(now - 2000) { listOf(castle) }; swap(a, b); assertEquals("поправили после удаления", setOf("з+амок") to setOf("з+амок"), a.said to b.said)
        // часы отстают: новая правка все равно позже той, которую сменила
        a.edits(now - 8000) { listOf(castle.copy(replacement = "зам+ок")) }; swap(a, b); assertEquals(setOf("зам+ок"), b.said)
    }

    /** Без времени - сделано в прежней версии: чужому со временем уступает, свое без спора остается. */
    @Test fun untimedIsOldButKept() {
        val a = phone(castle, river); val b = phone(castle.copy(replacement = "зам+ок"), ParaEdit(90, 0, 3, "д+ом", "дом")); swap(a, b)
        assertEquals("у каждого своя", setOf("з+амок", "рек+а", "д+ом"), a.said); assertEquals(setOf("зам+ок", "рек+а", "д+ом"), b.said)
        b.edits(now - 5000) { l -> l.map { if (it.key == castle.key) it.copy(replacement = "+замок") else it } }; swap(a, b); assertEquals(setOf("+замок", "рек+а", "д+ом"), a.said)
        a.edits(now - 4000) { it - river }; swap(a, b); assertEquals(setOf("+замок", "д+ом"), b.said)
        assertEquals("третий с прежней правкой", setOf("+замок", "д+ом"), phone(castle, river).apply { take(a.file()) }.said)
    }

    /** На одном поправили слово, на другом позже фразу с ним. */
    @Test fun phraseOverWord() {
        val a = phone(); val b = phone(); val phrase = ParaEdit(40, 0, 12, "у рек+и", "у река блест")
        a.edits(now - 5000) { it + river }; b.edits(now - 4000) { it + phrase }; swap(a, b)
        assertEquals(listOf(phrase), a.book.edits); assertEquals(listOf(phrase), b.book.edits)
    }

    /** Файл загрузили рукой: удаленная правка возвращается, и папка ее потом не снимет. */
    @Test fun loadedByHandComesBack() {
        val a = phone(); val b = phone(); a.edits(now - 9000) { it + castle }; swap(a, b); val old = a.file()
        a.edits(now - 5000) { emptyList() }; val removed = a.file()
        assertEquals(1, a.store.merge(BooksFile.parse(old).books)); assertEquals(setOf("з+амок"), a.said); assertEquals(0, a.store.merge(BooksFile.parse(old).books))
        assertFalse(a.take(removed)); swap(a, b); assertEquals(setOf("з+амок"), b.said)
        assertTrue("из за одного времени открытая не закроется", a.store.touched(BooksFile.parse(b.file()).books).isEmpty())
    }

    /** То же, когда сняли на телефоне, чьи часы спешат: возвращенное рукой он не снимет. */
    @Test fun loadedByHandClocksDiffer() {
        val there = Fixes(emptyMap<String, String>(), mapOf("замок" to now + 9000)); val file = Fixes(mapOf("замок" to "з+амок"), mapOf("замок" to now - 9000))
        val back = Fixes(emptyMap<String, String>(), there.at).merge(file, now, byHand = true)
        assertEquals(file.set, back.set); assertEquals(back, back.merge(there, now))
        val kept = file.merge(there, now, byHand = true); assertEquals(file.set, kept.set); assertEquals(kept, kept.merge(there, now))
    }

    @Test fun switchedOff() {
        val a = phone(castle, on = false); a.skips(now - 5000) { listOf(SkipRule.Line("Сайт")) }; a.edits(now - 5000) { it + river - castle }; a.write("замок з+амок\n", now - 5000)
        val f = a.file(); for (w in listOf("амок", "ек", "Сайт", "lines", "editsAt", "skipsAt")) assertFalse(w, w in f)
        val b = phone(ParaEdit(90, 0, 3, "д+ом", "дом")); b.edits(now - 3000) { it + castle }; b.write("берег б+ерег\n", now - 5000); b.store.put(entry(castle).copy(uri = "content://b", content = "b"))
        a.take(b.file()); assertEquals(listOf(river), a.store.get(uri)!!.edits); assertEquals("книга оттуда без правок", emptyList<ParaEdit>(), a.store.all().single { it.content == "b" }.edits)
        assertEquals(listOf("замок з+амок"), a.lines())
        b.take(f); assertEquals("выключенный ничего не снимает", setOf("д+ом", "з+амок"), b.store.get(uri)!!.edits.map { it.replacement }.toSet())
    }

    /** Файл 1.2.0: правки есть, времени и строк словарей нет. */
    @Test fun oldVersionFile() {
        fun old(p: Phone) = JSONObject(p.file()).apply { remove("lines"); getJSONArray("books").let { l -> for (i in 0 until l.length()) l.getJSONObject(i).run { remove("editsAt"); remove("skipsAt") } } }.toString()
        val a = phone(); a.write("замок з+амок\n", now - 5000); val b = phone(river, castle); assertTrue(a.take(old(b))); assertEquals(b.book.edits, a.book.edits); assertEquals(listOf("замок з+амок"), a.lines())
        a.edits(now - 5000) { it - river }; assertFalse("удаленное не возвращает", a.take(old(b))); assertEquals(setOf("з+амок"), a.said)
    }

    @Test fun brokenFile() {
        val a = phone(castle); a.edits(now - 5000) { it + river }; a.write("замок з+амок\nдом д+ом\n", now - 5000); a.file(); a.write("замок зам+ок\n", now - 4000); val f = a.file()
        assertThrows(UserError::class.java) { BooksFile.parse(f.take(f.length / 2)) }
        val o = JSONObject(f); val e = o.getJSONArray("books").getJSONObject(0)
        e.put("editsAt", JSONArray("[5, [1], [40,1,5,\"река\",\"вчера\"], [-1,0,0,\"замок\",9e30]]")).put("skipsAt", "нет")
        o.getJSONObject("lines").put("stress", JSONArray("[null, [1], [0,\"две строки\\nсразу\"], [0,\"#\"], [\"вчера\",\"а б\"], [7,\"берег б+ерег\"], [7,\"\"], [7,\"\",\"замок\"]]")).put("replace", 5)
        val b = phone(); b.write("дом дом+а\n", now - 9000); assertTrue(b.take("$o")); assertEquals("книга и правки целы", setOf("з+амок", "рек+а"), b.said); assertEquals(listOf("дом дом+а", "берег б+ерег"), b.lines())
        // слишком длинная правка отброшена, но это не удаление
        val c = phone(); c.edits(now - 3000) { listOf(castle.copy(replacement = "а".repeat(600))) }; a.take(c.file()); assertEquals(setOf("з+амок", "рек+а"), a.said)
        b.dict().parentFile!!.listFiles()!!.single { it.name.endsWith(".sync") }.writeText("{"); assertFalse(b.take(b.file()))
    }

    /** Смещения по другому разбору сюда не годятся, правка на всю книгу годится. */
    @Test fun otherParser() {
        val a = phone(river); val b = Phone().apply { store.put(entry().copy(parser = BookParser.VERSION - 1)); edits(now) { listOf(ParaEdit(41, 1, 5, "р+ека", "река"), castle) } }
        a.take(b.file()); assertEquals(setOf("рек+а", "з+амок"), a.said)
    }
    /** Главу перед правкой дописали: удаленная помнится на новом месте. */
    @Test fun removedMovesWithText() {
        val text = "Она река, которую здесь не забыли"; val word = ParaEdit(40, 4, 8, "рек+а", "река")
        val e = BookStore(File(tmp.newFolder(), "b.json")).run { put(entry(word).copy(places = listOf(Place(40, 1, text)), parser = 1)); update(uri, now) { it.copy(edits = emptyList()) }; all().single() }
        val doc = BookDoc("Туман", "Петров", "ru", listOf(Chapter("1", listOf(Para(ParaKind.TEXT, "Новое.", emptyList(), emptyList(), 0), Para(ParaKind.TEXT, text, emptyList(), emptyList(), 50)))), emptyMap(), null)
        assertEquals(mapOf(word.key.copy(paraStart = 50) to now), PlayerRules.rebase(e, doc).editsAt)
    }

    @Test fun ownDictionaryTravels() {
        val a = phone(); val b = phone()
        a.write("# мои\nзамок з+амок\nдом д+ом\n", now - 9000); b.write("берег б+ерег\nдом дом+а\n", now - 9000)
        a.write("~кот = кит\n", now - 9000, kind = Kind.REPLACE); swap(a, b)
        assertEquals("первый обмен: свое цело", listOf("# мои", "замок з+амок", "дом д+ом", "берег б+ерег"), a.lines()); assertEquals(listOf("берег б+ерег", "дом дом+а", "замок з+амок"), b.lines())
        assertEquals(listOf("~кот = кит"), b.lines(kind = Kind.REPLACE))
        a.write("# мои\nзамок зам+ок\nдом д+ом\nберег б+ерег\n", now - 5000); swap(a, b); assertEquals(listOf("берег б+ерег", "дом дом+а", "замок зам+ок"), b.lines())
        val old = a.file(); b.write("дом дом+а\nзамок зам+ок\n", now - 4000); assertFalse(b.take(old)); swap(a, b); assertEquals(listOf("# мои", "замок зам+ок", "дом д+ом"), a.lines())
        b.write("дом дом+а\n#off замок зам+ок\n", now - 3000); swap(a, b); assertEquals("выключили", listOf("# мои", "#off замок зам+ок", "дом д+ом"), a.lines())
        a.write("дом +дом\n", now - 1000); b.write("дом до+м\n#off замок зам+ок\n", now - 2000); swap(a, b); for (p in listOf(a, b)) assertEquals(listOf("дом +дом"), p.lines())
    }

    /** Строка на месте, хоть и не в том списке: с других телефонов ее не снимать. А из списка, куда правки не пишут, ничего не уходит. */
    @Test fun movedListIsNotRemoval() {
        val a = phone(); val b = phone(); a.write("кит к+ит\n", now - 9000, "Чужой"); a.write("замок з+амок\n", now - 9000); swap(a, b); assertEquals(listOf("замок з+амок"), b.lines())
        a.dict().renameTo(a.dict("Мои")); Dicts.renamed(a.root, Kind.STRESS, Dicts.MAIN, "Мои"); swap(a, b); assertEquals(listOf("замок з+амок"), b.lines())
        a.write("замок зам+ок\n", now - 5000, "Мои"); swap(a, b); assertEquals("переименованный остается своим", listOf("замок зам+ок"), b.lines())
        a.write("дом д+ом\n", now - 4000, "Новый"); a.into = "Новый"; swap(a, b); assertEquals(listOf("замок зам+ок", "дом д+ом"), b.lines())
        // загрузили огромный словарь в тот же список: правки в нем живы, а сам он не уходит
        a.write("замок зам+ок\n" + (1..20_000).joinToString("") { "слово$it сл+ово$it\n" }, now - 3000, "Мои"); assertTrue(a.file().length < 5000); swap(a, b); assertEquals(2, b.lines().size)
        b.write("дом д+ом\n", now - 2000); swap(a, b); assertFalse("замок зам+ок" in a.lines("Мои")); assertEquals(20_000, a.lines("Мои").size)
    }

    /** Списки заменили файлом настроек: чего в нем нет, на другом телефоне остается и возвращается. */
    @Test fun importedListsRemoveNothing() {
        val a = phone(); val b = phone(); a.write("замок з+амок\nдом д+ом\n", now - 9000); swap(a, b)
        a.write("дом дом+а\n", now - 5000); OwnLines.forget(a.root); swap(a, b)
        assertEquals("загруженное - последнее", listOf("замок з+амок", "дом дом+а"), b.lines()); assertEquals(listOf("дом дом+а", "замок з+амок"), a.lines())
    }

    /** Слово сняли на обоих, а потом загрузили файл настроек, где оно есть: снова действует на обоих. */
    @Test fun importReturnsRemoved() {
        val a = phone(); val b = phone(); a.write("замок з+амок\n", now - 9000); swap(a, b); b.write("", now - 5000); swap(a, b); assertEquals(emptyList<String>(), a.lines())
        a.write("замок з+амок\n", now - 3000); OwnLines.forget(a.root); swap(a, b); for (p in listOf(a, b)) assertEquals(listOf("замок з+амок"), p.lines())
    }

    /** Часы одного телефона спешат на час: правки другого все равно действуют на обоих, и прежнее не возвращается. */
    @Test fun clocksDiffer() {
        val hour = 3_600_000L; val a = phone(); val b = phone(); b.ahead = hour
        b.edits(now + hour) { it + castle }; b.skips(now + hour) { it + SkipRule.Brackets(true) }; b.write("замок з+амок\nдом д+ом\n", now + hour); swap(a, b)
        assertEquals(setOf("з+амок"), a.said); assertEquals(listOf("замок з+амок", "дом д+ом"), a.lines())
        a.edits(now + 1000) { listOf(castle.copy(replacement = "зам+ок")) }; a.skips(now + 1000) { emptyList() }; a.write("замок зам+ок\n", now)
        repeat(3) { Thread.sleep(5); swap(a, b); for (p in listOf(a, b)) { assertEquals(setOf("зам+ок"), p.said); assertEquals(emptyList<SkipRule>(), p.book.skips); assertEquals(listOf("замок зам+ок"), p.lines()) } }
    }

    /** Список вырос больше предела или строка стала слишком длинной, и слово там поправили: это не удаление. */
    @Test fun grownListIsNotRemoval() {
        val a = phone(); val b = phone(); a.write("замок з+амок\nдом д+ом\n", now - 9000); a.write("кот = кит\n", now - 9000, kind = Kind.REPLACE); swap(a, b)
        a.write("замок зам+ок\n" + (1..20_000).joinToString("") { "слово$it сл+ово$it\n" }, now - 3000); a.write("кот = ${"кит ".repeat(200)}\n", now - 3000, kind = Kind.REPLACE); swap(a, b)
        assertEquals("убрали только дом", listOf("замок з+амок"), b.lines()); assertEquals("замок зам+ок", a.lines()[0]); assertEquals(listOf("кот = кит"), b.lines(kind = Kind.REPLACE))
    }

    /** Такая же строка есть в выключенном списке: новая ложится и туда, откуда ее прочтут. */
    @Test fun sameLineInListOff() {
        val a = phone(); val b = phone(); a.write("замок з+амок\n", now - 9000); swap(a, b)
        a.write("", now - 8000); a.write("замок з+амок\n", now - 8000, "Копия"); a.off = "Копия"; b.write("замок зам+ок\n", now - 5000); swap(a, b)
        assertEquals(listOf("замок зам+ок"), a.lines())
    }

    /** Чистка повторов оставила выключенную копию со всеми строками: убранное из живого списка убирается и на другом телефоне. */
    @Test fun removalWithCopyOff() {
        val a = phone(); val b = phone(); a.write("замок з+амок\nдом д+ом\n", now - 9000); swap(a, b); a.write("замок з+амок\nдом д+ом\n", now - 8000, "Копия"); a.off = "Копия"; swap(a, b)
        a.write("дом д+ом\n", now - 5000); swap(a, b); assertEquals(listOf("дом д+ом"), b.lines())
        // выключили сам список: у другого телефона его слова остаются
        a.off = Dicts.MAIN; a.into = "Мои"; a.write("кит к+ит\n", now - 3000, "Мои"); swap(a, b); assertEquals(setOf("дом д+ом", "кит к+ит"), b.lines().toSet())
    }

    @Test fun removalsForgotten() {
        val f = Fixes(mapOf("а" to 1, "б" to 2)).changed(mapOf("б" to 3), now - PlayerRules.GONE_MS - 1000).also { assertEquals(setOf("а", "б"), it.at.keys) }.changed(mapOf("б" to 4), now)
        assertEquals("снятое полгода назад", setOf("б"), f.at.keys); assertEquals(setOf("б"), f.merge(Fixes(emptyMap(), mapOf("в" to 5L)), now).at.keys)
    }
}
