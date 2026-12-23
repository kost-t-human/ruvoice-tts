package ru.kost.ruvoice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import ru.kost.ruvoice.AccentQueue.Item
import ru.kost.ruvoice.AccentQueue.Step
import ru.kost.ruvoice.AccentQueue.Stop
import ru.kost.ruvoice.book.BookError
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

class AccentQueueTest {
    @get:Rule val tmp = TemporaryFolder()
    private val look = BookAccent.Look(plus = true, hardE = false, abbr = true, homoOnly = false)
    private fun queue(n: Int) = AccentQueue(look, false, List(n) { Item("content://a/$it", "Книга $it.fb2", "Книга $it (ударения).fb2") }, "content://b/tree/1")
    private fun text(b: Item) = "Разм+ечено: ${b.uri}\n".repeat(9000)   // больше буфера сверки
    /** Папка на диске; [step] зовется до и после каждого ее действия и посреди записи. */
    private class Disk(val dir: File, val renames: Boolean = true, val step: (String) -> Unit = {}) : AccentPlace {
        var down = false; var full = false
        private fun f(id: String) = File(dir, id).also { if (down) throw FileNotFoundException(id) }
        override fun list(): Map<String, String> { f(""); return dir.list()!!.associateWith { it } }
        override fun open(id: String) = f(id).inputStream()
        override fun create(name: String): String { step("create"); check(f(name).createNewFile()) { "занято $name" }; step("created"); return name }
        override fun write(id: String, from: File) {
            step("write"); val b = from.readBytes()
            f(id).writeBytes(b.copyOf(b.size / 2)); step("half"); if (full) throw IOException("write failed: ENOSPC (No space left on device)"); f(id).writeBytes(b); step("written")
        }
        override fun rename(id: String, name: String): Boolean { step("rename"); if (!renames) return false; check(!f(name).exists()); return f(id).renameTo(f(name)).also { step("renamed") } }
        override fun delete(id: String) { if (!f(id).delete()) throw FileNotFoundException(id) }
    }
    private fun files(dir: File) = dir.listFiles()!!.associate { it.name to it.readText() }

    @Test fun roundTrip() {
        val dir = tmp.newFolder(); assertNull(AccentQueue.read(dir))
        val q = queue(3).copy(txt = true, ownRead = true, stop = Stop.FOLDER).let { q -> q.copy(books = q.books.toMutableList().also { it[1] = it[1].copy(own = true, step = Step.FAILED, why = "UNSUPPORTED", detail = "PDF", tries = 2, planned = "\"а\"\n.fb2", doc = "primary:а/б") }) }
        q.save(dir); assertEquals(q, AccentQueue.read(dir)); q.copy(stop = null).save(dir); assertNull(AccentQueue.read(dir)!!.stop)
        File(dir, "queue").let { it.writeText(it.readText().replace(Regex(",?\"doc\":\"[^\"]*\""), "")) }; assertEquals("очередь прежней сборки", "", AccentQueue.read(dir)!!.books[1].doc)
        File(dir, "queue").let { it.writeText(it.readText().dropLast(5)) }; assertNull(AccentQueue.read(dir))
    }

    /** Процесс умер на третьей из пяти: первые две не размечаются и не пишутся заново, от третьей ничего не осталось. */
    @Test fun diesOnThird() {
        val dir = tmp.newFolder(); val out = tmp.newFolder(); val dead = File(tmp.root, "dead"); val marked = ArrayList<String>()
        queue(5).save(dir)
        AccentRun(dir, AccentQueue.read(dir)!!, Disk(out), { b, f -> marked += b.uri; f.writeText(text(b).take(if (b.uri.endsWith("2")) 10 else Int.MAX_VALUE)); if (b.uri.endsWith("2")) { dir.copyRecursively(dead); false } else true }).run()
        assertEquals(setOf("Книга 0 (ударения).fb2", "Книга 1 (ударения).fb2"), out.list()!!.toSet())
        val times = out.listFiles()!!.onEach { it.setLastModified(1_000_000_000_000) }.map { it.name }; marked.clear()
        val given = ArrayList<String>()
        val end = AccentRun(dead, AccentQueue.read(dead)!!, Disk(out), { b, f -> marked += b.uri; f.writeText(text(b)); true }, { given += it.uri }).run()
        assertEquals(listOf(2, 3, 4).map { "content://a/$it" }, marked); assertEquals(marked, given)
        assertTrue(times.all { File(out, it).lastModified() == 1_000_000_000_000 })
        assertEquals(queue(5).books.associate { it.out to text(it) }, files(out)); assertEquals(5, end.done); assertNull(end.stop); assertEquals(end, AccentQueue.read(dead))
    }

    /** Процесс умер в любой миг, пока копия ложится в папку: после продолжения копии целы и по одной, готовое не размечается заново,
     * чужой файл с тем же именем прежний. И в папке, которая не умеет переименовывать. */
    @Test fun diesWhilePlacing() {
        for (renames in listOf(true, false)) {
            val dir = tmp.newFolder(); val out = tmp.newFolder(); val shots = ArrayList<Triple<String, File, File>>()
            File(out, "книга 0 (ударения).fb2").writeText("чужая")
            queue(2).save(dir)
            fun shoot(at: String) { val s = tmp.newFolder(); dir.copyRecursively(File(s, "d")); out.copyRecursively(File(s, "o")); shots += Triple("$renames ${shots.size} $at", File(s, "d"), File(s, "o")) }
            AccentRun(dir, queue(2), Disk(out, renames, ::shoot), { b, f -> f.writeText(text(b)); true }, changed = { shoot("queue") }).run()
            val want = mapOf("книга 0 (ударения).fb2" to "чужая", "Книга 0 (ударения) (1).fb2" to text(queue(2).books[0]), "Книга 1 (ударения).fb2" to text(queue(2).books[1]))
            assertEquals(want, files(out)); assertTrue(shots.size > 15)
            val half = shots.first { "half" in it.first }.let { (_, d, o) -> tmp.newFolder().let { d.copyRecursively(File(it, "d")); o.copyRecursively(File(it, "o")); it } }
            for ((name, d, o) in shots) {
                val ready = d.list()!!.filter { it.endsWith(".ready") }.map { "content://a/" + it.dropLast(6) }
                val end = AccentRun(d, AccentQueue.read(d)!!, Disk(o, renames), { b, f -> assertFalse(name, b.uri in ready); f.writeText(text(b)); true }).run()
                assertEquals(name, 2, end.done)
                // чей пустой файл, уже не узнать: он остается, а копия получает следующий номер
                if (name.endsWith(" created")) { assertEquals(name, want.values.toSet() + "", files(o).values.toSet()); assertEquals(name, 4, files(o).size); assertEquals(name, queue(2).books.map(::text), end.books.map { files(o)[it.out] }); continue }
                assertEquals(name, want, files(o)); assertEquals(name, listOf("Книга 0 (ударения) (1).fb2", "Книга 1 (ударения).fb2"), end.books.map { it.out })
            }
            // а убрали очередь - в папке только готовое и чужое
            AccentRun(File(half, "d"), AccentQueue.read(File(half, "d"))!!, Disk(File(half, "o")), { _, _ -> false }).tidy(); assertEquals(mapOf("книга 0 (ударения).fb2" to "чужая"), files(File(half, "o")))
        }
    }

    /** Умерли, не успев создать файл, а человек тем временем положил свой под тем же именем, и начинается он так же: он цел. */
    @Test fun foreignTakesName() {
        for (name in listOf("Книга 0 (ударения).fb2", "Книга 0 (ударения).fb2.tmp")) for (tidy in listOf(true, false)) for (mine in listOf(text(queue(1).books[0]).take(100), "")) {
            val dir = tmp.newFolder(); val out = tmp.newFolder(); val dead = File(tmp.newFolder(), "d"); queue(1).save(dir)
            AccentRun(dir, queue(1), Disk(out) { if (it == "create" && !dead.exists()) dir.copyRecursively(dead) }, { b, f -> f.writeText(text(b)); true }).run()
            val place = tmp.newFolder(); File(place, name).writeText(mine)
            val r = AccentRun(dead, AccentQueue.read(dead)!!, Disk(place), { _, _ -> fail("уже размечена"); false })
            if (tidy) r.tidy() else assertEquals(1, r.run().done)
            assertEquals(mine, File(place, name).readText()); assertEquals(if (tidy) 1 else 2, place.list()!!.size)
        }
    }

    @Test fun badBookGoesAside() {
        val dir = tmp.newFolder(); val out = tmp.newFolder(); var fixed = false; val marked = ArrayList<String>()
        fun run(q: AccentQueue) = AccentRun(dir, q, Disk(out), { b, f -> marked += b.uri.takeLast(1); f.writeText("огрызок"); if (!fixed) when (b.uri.last()) { '0' -> throw BookError(BookError.Reason.UNSUPPORTED, "PDF"); '2' -> throw AccentRun.Unread(SecurityException()); '3' -> throw OutOfMemoryError(); '4' -> throw IllegalStateException("текст книги") }; f.writeText(text(b)); true }).run()
        val end = run(queue(6))
        assertEquals(listOf("UNSUPPORTED" to "PDF", "" to "", AccentRun.OPEN to "", "TOO_BIG" to "", AccentRun.OTHER to "", "" to ""), end.books.map { it.why to it.detail })
        assertNull(end.stop); assertEquals(-1, end.next); assertEquals(setOf("Книга 1 (ударения).fb2", "Книга 5 (ударения).fb2"), out.list()!!.toSet()); assertFalse("текст книги" in File(dir, "queue").readText())
        fixed = true; marked.clear()
        assertEquals(6, run(AccentQueue.read(dir)!!.again()).done); assertEquals(listOf("0", "2", "3", "4"), marked); assertEquals(6, out.list()!!.size)
    }

    /** Папку отобрали или кончилось место: очередь стоит, огрызка нет, размеченное не пропало. */
    @Test fun folderFails() {
        for (full in listOf(true, false)) {
            val dir = tmp.newFolder(); val out = tmp.newFolder(); var marks = 0; var pull = !full; lateinit var disk: Disk
            disk = Disk(out, step = { if (it == "half" && pull && marks == 2) { disk.down = true; pull = false } })
            fun run(q: AccentQueue) = AccentRun(dir, q, disk, { b, f -> marks++; if (full) disk.full = marks == 2; f.writeText(text(b)); true }).run()
            val end = run(queue(3)); assertEquals(if (full) Stop.NO_SPACE else Stop.FOLDER, end.stop); assertEquals(1, end.done); assertEquals(0, end.failed.size); assertEquals(2, marks)
            if (full) assertEquals(1, out.list()!!.size) else assertEquals("папки нет - и не размечаем", Stop.FOLDER, run(end.copy(stop = null)).stop).also { assertEquals(2, marks) }
            disk.down = false; disk.full = false
            // продолжили, вернув карту, или в другую папку
            assertEquals(3, run(AccentQueue.read(dir)!!.copy(stop = null)).done); assertEquals(3, marks); assertEquals(queue(3).books.associate { it.out to text(it) }, files(out))
        }
        // место кончилось у самого приложения
        val end = AccentRun(tmp.newFolder(), queue(2), Disk(tmp.newFolder()), { _, _ -> throw IOException("write failed: ENOSPC") }).run(); assertEquals(Stop.NO_SPACE, end.stop); assertEquals(0, end.next)
    }

    /** Останавливали сколько угодно раз - книга ждет; процесс на ней умер трижды - в неудачные, и очередь идет дальше. */
    @Test fun deadlyBook() {
        val dir = tmp.newFolder(); val out = tmp.newFolder(); queue(2).save(dir)
        repeat(5) { lateinit var r: AccentRun; r = AccentRun(dir, AccentQueue.read(dir)!!.copy(stop = null), Disk(out), { _, _ -> r.stop(Stop.TIME); r.stop(Stop.OTHER); false }); assertEquals(Stop.TIME, r.run().stop); assertEquals(0, r.q.next) }
        AccentQueue.read(dir)!!.copy(stop = null).save(dir)
        repeat(AccentRun.TRIES) {
            val dead = File(tmp.root, "dead$it")
            AccentRun(dir, AccentQueue.read(dir)!!, Disk(out), { b, _ -> assertEquals("content://a/0", b.uri); dir.copyRecursively(dead); false }).run()
            dir.deleteRecursively(); dead.copyRecursively(dir)
        }
        val end = AccentRun(dir, AccentQueue.read(dir)!!, Disk(out), { b, f -> assertEquals("content://a/1", b.uri); f.writeText("+а"); true }).run()
        assertEquals(AccentRun.CLOSED, end.failed.single().why); assertEquals(1, end.done)
    }

    @Test fun names() {
        assertEquals("Мост.fb2", AccentQueue.free("Мост.fb2", listOf("Мост.txt"))); assertEquals("Мост (2).fb2", AccentQueue.free("Мост.fb2", listOf("МОСТ.fb2", "Мост (1).fb2.tmp")))
        assertEquals("В. И. (1)", AccentQueue.clean("В. И. (1)")); assertEquals("Кто_ Я_ _", AccentQueue.clean("Кто? Я/ :"))
        val long = AccentQueue.clean("\uD83D\uDE00".repeat(100)); assertEquals(180, long.toByteArray().size); assertFalse(long.last().isHighSurrogate())
        assertTrue("${AccentQueue.clean("я".repeat(300))} (ударения) (100).fb2.tmp".toByteArray().size < 255)
    }
}
