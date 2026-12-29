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
        listOf(ParaEdit(40, 1, 4, "ударение")), length = 5000)

    @Test fun noteAndTimeAreKept() {
        val a = entry("u", 5).copy(note = "Пересказ\nв две строки", noteAt = 7, startedAt = 3, heardMs = 61_000)
        BookStore.fromJson(BookStore.toJson(a)).run { assertEquals(a.note, note); assertEquals(listOf(7L, 3L, 61_000L), listOf(noteAt, startedAt, heardMs)) }
        BookStore.fromJson(BookStore.toJson(entry("u", 5))).run { assertEquals("", note); assertEquals(0, heardMs) }
    }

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

    /** Правка всей книги хранится рядом с правками мест; старая запись, где у правки нет слова, читается как была. */
    @Test fun editOfBook() {
        val f = tmp.newFile("books.json"); val a = entry("content://a", 1).copy(edits = listOf(ParaEdit(40, 1, 4, "х", "сло"), ParaEdit(ParaEdit.BOOK, 0, 0, "зам+ок", "замок")))
        BookStore(f).put(a); assertEquals(a, BookStore(f).all().single())
        val o = BookStore.toJson(a).put("edits", org.json.JSONArray("[[40,1,4,\"ударение\"],[-1,0,0,\"без слова\"]]"))
        assertEquals(listOf(ParaEdit(40, 1, 4, "ударение")), BookStore.fromJson(o).edits)
    }

    /** Список прошлой версии читается целиком: о правках прошлого тома в нем еще не говорили. */
    @Test fun offeredIsNew() {
        val f = tmp.newFile("books.json"); val a = entry("content://a", 1); BookStore(f).put(a)
        assertFalse("неотмеченная запись прежняя", "offered" in f.readText()); assertEquals(a, BookStore(f).all().single()); assertFalse(a.offered)
        BookStore(f).update("content://a") { it.copy(offered = true) }; assertEquals(a.copy(offered = true), BookStore(f).all().single())
    }

    /** Записи, которые не менялись, берутся текстом из прошлого сохранения: файл от этого тот же. */
    @Test fun keptTextsAreTheSameFile() {
        val f = tmp.newFile("books.json").also { it.delete() }; val s = BookStore(f, keep = true)
        for (i in 1..4) s.put(entry("content://$i", i * 10L).copy(title = "Книга, \"№ $i\""))
        s.update("content://2") { it.copy(position = 77) }; s.update("content://2") { it.copy(position = 78, edits = listOf(ParaEdit(40, 1, 4, "х", "сло"))) }
        s.remove("content://3"); s.put(entry("content://2", 5))
        val want = s.all(); assertEquals(listOf("content://4", "content://1", "content://2"), want.map { it.uri })
        assertEquals(want, BookStore(f).all())
        assertEquals(want.associate { it.uri to BookStore.toJson(it).toString() }, org.json.JSONArray(f.readText()).let { a -> (0 until a.length()).map(a::getJSONObject) }.filter { it.has("uri") }.associate { it.getString("uri") to it.toString() })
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
        val torn = f.readText(); s.put(entry("content://b", 2))
        assertEquals(2, BookStore(f).all().size); assertEquals("битую запись можно спасти руками", torn, File(f.path + ".bak").readText())
        File(f.path + ".bak").delete(); s.put(entry("content://c", 3)); assertFalse("целый список копии не просит", File(f.path + ".bak").exists())
    }

    /** Диск не отдал файл или он не разобрался: "убрать" не делает вид, что убрал, - следом удалили бы и текст; и новый список поверх не ложится. */
    @Test fun unreadIsNotEmpty() {
        val f = tmp.newFile("books.json"); f.writeText("не json")
        assertThrows(java.io.IOException::class.java) { BookStore(f).remove("content://a") }; assertEquals("не json", f.readText())
        f.delete(); f.mkdir()   // чтение каталога - ошибка ввода-вывода
        assertTrue(BookStore(f).all().isEmpty()); assertThrows(java.io.IOException::class.java) { BookStore(f).put(entry("content://a", 1)) }; assertTrue(f.isDirectory)
        BookStore(File(tmp.root, "нет")).remove("content://a")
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

    @Test fun pausedAtKeptAndOldFilesRead() {
        val f = tmp.newFile("books.json"); val s = BookStore(f)
        s.put(entry("content://a", 1).copy(pausedAt = 777L, content = "abc"))
        assertEquals(777L, s.get("content://a")!!.pausedAt); assertEquals("abc", s.get("content://a")!!.content)
        f.writeText(f.readText().replace(Regex(",?\"pausedAt\":777"), ""))
        assertEquals("запись без поля", 0L, s.get("content://a")!!.pausedAt)
    }

    @Test fun finishedAtKeptAndOldFilesRead() {
        val f = tmp.newFile("books.json"); val s = BookStore(f)
        s.put(entry("content://a", 1).copy(finishedAt = 777L))
        assertEquals(777L, s.get("content://a")!!.finishedAt)
        f.writeText(f.readText().replace(Regex(",?\"finishedAt\":777"), ""))
        assertEquals("запись без поля", 0L, s.get("content://a")!!.finishedAt)
    }

    /** Книгу отметили дочитанной, не открывая: продолжать ее кнопка гарнитуры не должна. */
    @Test fun markedNotLast() {
        val s = BookStore(tmp.newFile("books.json"))
        s.put(entry("content://a", 0).copy(position = 0, finishedAt = 9)); assertNull(s.last())
        s.put(entry("content://b", 5)); assertEquals("content://b", s.last()!!.uri)
    }

    /** Книга не открылась - вернуться можно к прошлой, а не к ней самой и не к соседу по ее пачке, которого еще не читали. */
    @Test fun pastBook() {
        val s = BookStore(tmp.newFile("books.json"))
        s.put(entry("content://a", 9)); assertNull("других нет", s.last("content://a")); assertEquals("ее в списке нет", "content://a", s.last("content://x")!!.uri)
        s.put(entry(PlayerRules.LOST + "h", 8)); s.put(entry("content://z", 0)); assertNull("без файла и не открывали", s.last("content://a"))
        s.put(entry("content://b", 5)); assertEquals("content://b", s.last("content://a")!!.uri)
        s.put(entry("content://1", 20).copy(queue = "q")); s.put(entry("content://2", 19).copy(queue = "q", order = 1))
        assertEquals("content://a", s.last("content://1")!!.uri); assertEquals("content://1", s.last("content://a")!!.uri)
    }

    @Test fun viewKeptAndOldFilesRead() {
        val f = tmp.newFile("books.json"); val s = BookStore(f)
        s.put(entry("content://a", 1).copy(view = 500))
        assertEquals(500, s.get("content://a")!!.view)
        f.writeText(f.readText().replace(Regex(",?\"view\":500"), ""))
        assertEquals("запись без поля", -1, s.get("content://a")!!.view)
    }

    @Test fun tempoKeptAndOldFilesRead() {
        val f = tmp.newFile("books.json"); val s = BookStore(f)
        for (t in listOf(0.5f, 1.15f, 6f)) { s.put(entry("content://a", 1).copy(tempo = t)); assertEquals(t, s.get("content://a")!!.tempo) }
        val o = org.json.JSONArray(f.readText()).getJSONObject(0)
        for (bad in listOf("NaN", 1e300, -1, 0.1, 6.5)) { f.writeText("[${o.put("tempo", bad)}]"); assertEquals("$bad", 0f, s.get("content://a")!!.tempo) }
        o.remove("tempo"); f.writeText("[$o]")
        assertEquals("запись без поля", 0f, s.get("content://a")!!.tempo)
    }

    @Test fun voiceKeptAndOldFilesRead() {
        val f = tmp.newFile("books.json"); val s = BookStore(f)
        s.put(entry("content://a", 1).copy(voice = "pak/golos")); assertEquals("pak/golos", s.get("content://a")!!.voice)
        assertEquals("", s.get("content://a")!!.heads); s.put(entry("content://a", 1).copy(voice = "pak/golos", heads = "Глава 1")); assertEquals("Глава 1", s.get("content://a")!!.heads)
        val o = org.json.JSONArray(f.readText()).getJSONObject(0)
        assertEquals("pak/golos", o.remove("voice")); assertEquals("Глава 1", o.remove("heads")); f.writeText("[$o]")
        assertEquals("запись без поля", entry("content://a", 1), s.get("content://a"))
    }

    @Test fun stirKeptAndOldMarksRead() {
        val f = tmp.newFile("books.json"); val s = BookStore(f); val e = entry("content://a", 1).copy(marks = listOf(AwakeMark(5, 100), AwakeMark(9, 200, stir = true)))
        s.put(e); assertEquals(e, s.get("content://a"))
        val o = org.json.JSONArray(f.readText()).getJSONObject(0).put("marks", org.json.JSONArray("[[5,100],[9,200]]")); f.writeText("[$o]")
        assertEquals("прежние метки - касания", listOf(AwakeMark(5, 100), AwakeMark(9, 200)), s.get("content://a")!!.marks)
    }

    @Test fun pagesKeptAndOldFilesRead() {
        val f = tmp.newFile("books.json"); val s = BookStore(f); val e = entry("content://a", 1).copy(pages = 1222, pagesFor = -7, timer = -1)
        s.put(e); assertEquals(e, s.get("content://a"))
        val o = org.json.JSONArray(f.readText()).getJSONObject(0)
        assertEquals(1222, o.remove("pages")); assertEquals(-7, o.remove("pagesFor")); assertEquals(-1, o.remove("timer")); f.writeText("[$o]")
        assertEquals("запись без полей", entry("content://a", 1), s.get("content://a"))
        f.writeText("[${o.put("timer", -5)}]"); assertEquals("пять глав", -5, s.get("content://a")!!.timer)
        f.writeText("[${o.put("timer", PlayerRules.TO_MARK)}]"); assertEquals("до закладки", PlayerRules.TO_MARK, s.get("content://a")!!.timer)
        f.writeText("[${o.put("timer", 99_999)}]"); assertEquals("негодный срок", 0, s.get("content://a")!!.timer)
    }

    /** Закладки, недавние места, последний запуск и "играло" переживают запись; запись прежней версии читается без них. */
    @Test fun placesKeptAndOldFilesRead() {
        val f = tmp.newFile("books.json"); val s = BookStore(f)
        val old = entry("content://a", 1)
        val e = old.copy(places = listOf(Place(7, 70L, "Над рекой")), bookmarks = listOf(Place(9, 90L, "Он \"встал\"")), sessionStart = Place(3, 30L, "Да."), anchor = Place(5, 50L, "Утро вышло ясным"), timerAt = Place(6, 60L, "Он лег"), playing = true, queue = "17", order = 4, parser = 15)
        s.put(e)
        assertEquals(e, s.get("content://a"))
        val o = org.json.JSONArray(f.readText()).getJSONObject(0)
        for (k in listOf("places", "bookmarks", "sessionStart", "anchor", "timerAt", "playing", "queue", "order", "parser")) assertNotNull(k, o.remove(k))
        o.getJSONArray("edits").getJSONArray(0).remove(4)   // правка без исходного слова
        f.writeText("[$o]")
        assertEquals(old, s.get("content://a"))
    }

    /** Заметка лежит за тем, что читает прежняя версия, и только у закладок с заметкой; негодная - пусто, а закладка цела. */
    @Test fun markNoteKeptPastOldFields() {
        val f = tmp.newFile("books.json"); val s = BookStore(f); val plain = Place(9, 90, "Он встал"); val noted = Place(40, 91, "Дождь", "Кто \"он\"?\nПеречитать", 95)
        s.put(entry("content://a", 1).copy(bookmarks = listOf(plain, noted, plain.copy(offset = 50, noteAt = 96))))
        assertEquals(listOf(plain, noted, plain.copy(offset = 50, noteAt = 96)), s.get("content://a")!!.bookmarks)
        val o = org.json.JSONArray(f.readText()).getJSONObject(0); val all = o.getJSONArray("bookmarks")
        assertEquals("без заметки запись прежняя", 3, all.getJSONArray(0).length())
        assertEquals("прежняя версия читает свое", listOf(40, 91L, "Дождь"), all.getJSONArray(1).let { listOf(it.getInt(0), it.getLong(1), it.getString(2)) })
        all.getJSONArray(1).put(3, 7).put(4, "вчера"); all.put(org.json.JSONArray("[60, 1, \"Да\", \"${"ы".repeat(900)}\", 99999999999999999]"))
        f.writeText("[$o]")
        val got = s.get("content://a")!!.bookmarks
        assertEquals(noted.copy(note = "", noteAt = 0), got[1]); assertEquals(Place.MAX_NOTE, got[3].note.length); assertEquals("время битое", Fixes.MAX, got[3].noteAt)
    }

    /** Плеер пишет место, экран книги в это время правки: ни то ни другое не теряется. */
    @Test fun updateChangesOnlyGivenFields() {
        val f = tmp.newFile("books.json"); val s = BookStore(f)
        s.put(entry("content://a", 1).copy(position = 0, edits = emptyList()))
        val ts = listOf(
            Thread { val b = BookStore(f); for (i in 1..50) b.update("content://a") { it.copy(position = i) } },
            Thread { val b = BookStore(f); for (i in 1..50) b.update("content://a") { it.copy(edits = it.edits + ParaEdit(i, 0, 1, "х")) } })
        ts.forEach { it.start() }; ts.forEach { it.join() }
        assertEquals(50, s.get("content://a")!!.position)
        assertEquals(50, s.get("content://a")!!.edits.size)
        s.update("content://нет") { it.copy(position = 5) }
        assertEquals("убранная из списка книга не возвращается", 1, s.all().size)
    }

    /** Файл не переименовался: ошибка наружу, а повтор ставит закладку туда же. */
    @Test fun bookmarkAfterFailedWrite() {
        val f = File(tmp.root, "books.json"); val s = BookStore(f); val e = entry("content://a", 1); val p = Place(40, 9, "Дождь")
        assertTrue(File(f, "x").mkdirs())
        try { s.update(e) { PlayerRules.marked(it, p)!! }; fail() } catch (x: java.io.IOException) { }
        assertEquals("времянок не осталось", 0, tmp.root.listFiles()!!.count { it.name.endsWith(".tmp") })
        f.deleteRecursively()
        s.update(e) { PlayerRules.marked(it, p)!! }
        assertEquals("записи о книге не было - появилась", listOf(e.copy(bookmarks = e.bookmarks + p)), s.all())
    }

    /** Список в памяти: файл не разбирают, пока он тот же; чужая запись, даже той же длины и того же времени, видна сразу. */
    @Test fun keptUntilFileChanges() {
        val f = tmp.newFile("books.json"); val s = BookStore(f, keep = true); val plain = BookStore(f)
        val a = entry("content://a", 1); val b = entry("content://b", 2)
        s.put(a); s.put(b); assertEquals("на диске сразу", listOf(b, a), plain.all())
        fun same() = s.get("content://a")!! === s.get("content://a")!!
        assertTrue(same()); assertEquals(listOf(b, a), s.all())
        assertSame("и у другого экземпляра", s.get("content://a"), BookStore(f, keep = true).get("content://a"))
        s.update("content://a") { it.copy(position = 7) }; assertEquals(7, s.get("content://a")!!.position); assertEquals(7, plain.get("content://a")!!.position); assertTrue(same())
        // другой процесс: свой файл поверх нашего
        val time = f.lastModified(); val text = f.readText(); val other = text.replace("\"position\":7,", "\"position\":8,"); assertEquals(text.length, other.length); assertNotEquals(text, other)
        val alien = File(tmp.root, "alien"); alien.writeText(other); alien.setLastModified(time); assertTrue(alien.renameTo(f)); f.setLastModified(time)
        assertEquals(8, s.get("content://a")!!.position); assertTrue(same())
        s.update("content://b") { it.copy(position = 9) }; assertEquals("чужое не затерто", listOf(9, 8), plain.all().map { it.position })
        f.writeText("битый"); assertTrue(s.all().isEmpty()); assertTrue(f.delete()); assertTrue(s.all().isEmpty())
        s.put(a); assertEquals(listOf(a), s.all())
        // выключили: ничего не держит
        assertNotSame(plain.get("content://a"), plain.get("content://a"))
    }

    @Test fun readAtKeptAndOldFilesRead() {
        val f = tmp.newFile("books.json"); val s = BookStore(f)
        val e = entry("content://a", 1).copy(readAt = 77, content = "h"); s.put(e)
        assertEquals(e, s.get("content://a"))
        val o = org.json.JSONArray(f.readText()).getJSONObject(0); assertNotNull(o.remove("readAt")); f.writeText("[$o]")
        assertEquals(e.copy(readAt = 0), s.get("content://a"))
    }
}
