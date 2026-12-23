package ru.kost.ruvoice

import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import ru.kost.ruvoice.DictSheet.End
import java.io.File
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Список на вкладке без экрана: порядок после правки и правки, которые не должны пропасть. */
class DictSheetTest {
    @get:Rule val tmp = TemporaryFolder()
    private val words = DictRows.How(DictLines::parseStress) { @Suppress("UNCHECKED_CAST") (it as Pair<String, String>).first }
    private val io = Executors.newSingleThreadExecutor()
    /** Главный поток: сюда приходят итоги, забирает их [idle]. */
    private val main = LinkedBlockingQueue<Runnable>()
    private val sheet = DictSheet(words, { main.put(it) }, io)
    private val file by lazy { tmp.newFile("Свой.txt").apply { writeText("# мои\nберег б+ерег\nмука м+ука\n") } }
    private var gate: CountDownLatch? = null

    @After fun stop() { gate?.countDown(); io.shutdownNow() }

    private fun idle() { io.submit {}.get(5, TimeUnit.SECONDS); while (true) (main.poll() ?: break).run() }
    /** Диск занят, пока не [free]. */
    private fun busy() { val g = CountDownLatch(1); gate = g; io.execute { g.await() } }
    private fun free() { gate!!.countDown() }
    private fun open(f: File = file) { var e: Throwable? = null; sheet.open(f, true) { e = it }; sheet.loaded(); assertNull(e) }
    private fun add(line: String, ends: MutableList<End> = ArrayList()) = ends.also { sheet.edit { insert(lines.size, line) }; sheet.commit { e -> ends += e } }
    private fun disk(f: File = file) = f.readText().trimEnd().lines()
    private fun shown() = sheet.rows.order.map { sheet.rows.lines[it].substringBefore(' ') }

    @Test fun editKeepsOrder() {
        for (how in listOf(words, DictRows.How(DictLines::parseStress, null))) {
            val r = Random(5); val pool = listOf("ёж", "ежик", "Еж", "еж", "кот-баюн", "кот", "котик", "а", "Я", "z", "ёлка", "елка")
            fun line() = when (r.nextInt(8)) { 0 -> "# заметка"; 1 -> ""; 2 -> "битая"; else -> pool[r.nextInt(pool.size)].let { "$it $it+" } }
            var rows = DictRows.of(how, List(30) { line() }); val plain = rows.lines.toMutableList()
            repeat(600) {
                val i = r.nextInt(plain.size); val l = line()
                rows = when (if (plain.size < 10) 0 else r.nextInt(3)) { 0 -> { plain.add(i, l); rows.insert(i, l) }; 1 -> { plain.removeAt(i); rows.remove(i) }; else -> { plain[i] = l; rows.set(i, l) } }
                val whole = DictRows.of(how, plain.toList())
                assertEquals(plain, rows.lines); assertEquals(whole.parsed, rows.parsed); assertEquals("шаг $it", whole.order, rows.order)
            }
        }
    }

    /** Правка видна сразу, а ушли раньше, чем она записана, - уход ее дождался. */
    @Test fun leaveRightAfterEdit() {
        open(); busy(); val ends = add("аист +аист")
        assertEquals(listOf("аист", "берег", "мука"), shown()); assertEquals(emptyList<End>(), ends); assertFalse("аист +аист" in disk())
        Thread { Thread.sleep(100); free() }.start()
        assertEquals(End.OK, sheet.persist()); assertEquals(listOf("# мои", "берег б+ерег", "мука м+ука", "аист +аист"), disk()); assertEquals(listOf(End.OK), ends)
        val t = file.lastModified(); file.setLastModified(t - 5000); open(); assertEquals(End.OK, sheet.persist()); idle(); assertEquals("без правок файл не тронут", t - 5000, file.lastModified())
        assertEquals("итог один раз", listOf(End.OK), ends)
    }

    @Test fun twoEditsInARow() {
        open(); busy(); val ends = add("аист +аист"); sheet.edit { remove(at(1, "берег б+ерег")) }; sheet.commit { ends += it }; free(); idle()
        assertEquals(listOf(End.OK, End.OK), ends); assertEquals(listOf("# мои", "мука м+ука", "аист +аист"), disk())
        val t = file.lastModified(); assertEquals(End.OK, sheet.persist()); assertEquals(t, file.lastModified())
    }

    /** Файл изменили в другом окне: чужое цело, о каждой правке сказано, после чтения правки снова пишутся. */
    @Test fun changedElsewhere() {
        open(); busy(); val ends = add("аист +аист"); file.appendText("кот к+от\n"); add("як +як", ends); free(); idle()
        assertEquals(listOf(End.CHANGED, End.CHANGED), ends); assertEquals(listOf("# мои", "берег б+ерег", "мука м+ука", "кот к+от"), disk()); assertEquals(End.CHANGED, sheet.persist())
        open(); assertEquals(listOf("берег", "кот", "мука"), shown()); assertEquals(End.OK, sheet.persist())
        add("як +як", ends); assertEquals(End.OK, sheet.persist()); assertEquals("як +як", disk().last())
        file.appendText("\nуж +уж\n"); assertFalse(sheet.fresh(file)); assertEquals("и без правок видно, что список старый", End.CHANGED, sheet.persist())
    }

    /** Не записалось: прежний файл цел, правка на экране и пишется, как только можно, даже если список просят перечитать. */
    @Test fun failedWriteIsKept() {
        open(); val was = disk(); val wall = File(file.path + ".tmp/x").apply { parentFile!!.mkdirs(); writeText("") }   // на месте временного файла каталог
        val ends = add("аист +аист"); idle(); assertEquals(listOf(End.FAILED), ends); assertEquals(was, disk())
        assertEquals(End.FAILED, sheet.persist())
        open(); assertEquals("перечитать - значит забыть правку", listOf("аист", "берег", "мука"), shown())
        wall.parentFile!!.deleteRecursively(); assertEquals(End.OK, sheet.persist()); assertEquals(was + "аист +аист", disk())
    }

    /** Открыли другой список, а правка прежнего еще пишется. */
    @Test fun otherListWhileWriting() {
        val other = tmp.newFile("Другой.txt").apply { writeText("кот к+от") }
        open(); busy(); val ends = add("аист +аист"); Thread { Thread.sleep(50); free() }.start(); open(other)
        assertEquals(listOf("кот"), shown()); idle(); assertEquals(listOf(End.OK), ends); assertEquals("аист +аист", disk().last()); assertEquals(listOf("кот к+от"), disk(other))
        add("як +як"); assertEquals(End.OK, sheet.persist()); assertEquals(listOf("кот к+от", "як +як"), disk(other)); assertEquals("аист +аист", disk().last())
    }

    /** Окно правки открыто, список под ним перечитывают: сохранить можно только в новые строки, и своя строка там находится. */
    @Test fun editWhileReading() {
        open(); val i = 1; val was = sheet.rows.lines[i]
        file.writeText("аист +аист\n" + file.readText()); busy(); var read = 0; sheet.open(file, true) { read++ }
        assertTrue(sheet.loading); assertEquals("пока читается - прежний", listOf("берег", "мука"), shown()); assertFalse(sheet.loaded(20))
        assertEquals("уйти можно, не дожидаясь", End.OK, sheet.persist()); assertTrue(sheet.loading)
        Thread { Thread.sleep(50); free() }.start(); sheet.loaded()
        val at = sheet.rows.at(i, was); assertEquals(2, at); sheet.edit { set(at, "берег бер+ег") }; assertEquals(End.OK, sheet.persist())
        assertEquals(listOf("аист +аист", "# мои", "берег бер+ег", "мука м+ука"), disk()); idle(); assertEquals(1, read)
        assertEquals(-1, sheet.rows.at(2, was))
    }

    /** Открывают список за списком: на экране последний, итог прежнего не приходит. */
    @Test fun lastOpenWins() {
        val other = tmp.newFile("Другой.txt").apply { writeText("кот к+от") }; val said = ArrayList<String>()
        busy(); sheet.open(file, true) { said += "свой" }; assertEquals(emptyList<String>(), shown()); sheet.open(other, true) { said += "другой" }; free(); idle()
        assertEquals(listOf("другой"), said); assertEquals(listOf("кот"), shown())
    }

    @Test fun unreadIsNotOverwritten() {
        val dir = tmp.newFolder("Каталог.txt"); var e: Throwable? = null   // прочесть нельзя
        sheet.open(dir, true) { e = it }; sheet.loaded(); assertNotNull(e)
        val ends = add("аист +аист"); idle(); assertEquals(1, ends.size); assertNotEquals(End.OK, ends[0]); assertTrue(dir.isDirectory)
    }
}
