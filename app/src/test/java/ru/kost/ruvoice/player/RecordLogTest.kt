package ru.kost.ruvoice.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RecordLogTest {
    @get:Rule val dir = TemporaryFolder()
    private val head = RecordLog.Head("content://a/книга", 1, 7, RecordSplit.CHAPTERS, 1.15f, "content://b/tree/1", "Туман: \"том\"\n1", "Петров\tИ.", "ru_xenia", 24000, "abc", 15, 9, "content://b/tree/1/document/2", true)
    private fun mark(place: Int, frames: Long, part: Int = 0) = RecordLog.Mark(place, frames, part, part, 1, place / 10, place / 50, false, "0$part Глава.m4a", "Глава\u00A0«$place» \uD83D\uDE00")
    private val file get() = File(dir.root, "log")
    private fun read() = RecordLog.read(dir.root)

    @Test fun roundTrip() {
        assertNull(read())
        val log = RecordLog.start(dir.root, head, listOf(mark(5, 0))); assertEquals(head, read()!!.head); assertEquals(mark(5, 0), read()!!.last)
        log.add(mark(40, 12)); log.add(mark(90, 30).copy(name = "", chapter = "", toc = -1, whole = true))
        assertEquals(mark(90, 30).copy(name = "", chapter = "", toc = -1, whole = true), read()!!.last)
        val bare = head.copy(voice = null, folder = null, blank = false, kbps = 128)
        RecordLog.start(dir.root, bare, listOf(mark(5, 0), mark(90, 30))); assertEquals(bare, read()!!.head); assertEquals(mark(90, 30), read()!!.last)
    }

    /** Дневник прошлой версии качества не знает - там было 64; продолжают с прежним, какое бы ни стояло теперь. */
    @Test fun oldLogAndQuality() {
        RecordLog.start(dir.root, head, listOf(mark(5, 0))); file.writeText(file.readText().replace(",\"kbps\":64", "")); assertFalse("kbps" in file.readText())
        assertEquals(head, read()!!.head); assertEquals(64, read()!!.head.kbps)
        assertTrue(head.fits(head.copy(kbps = 128))); assertFalse(head.fits(head.copy(tempo = 1f)))
    }

    /** Чем читали, в дневнике есть, а дописывать не мешает: движок можно вернуть. Дневник прошлой версии об этом молчит. */
    @Test fun otherEngine() {
        for (fg in listOf("", "com.engine|ru-1|")) { RecordLog.start(dir.root, head.copy(fg = fg), listOf(mark(5, 0))); assertEquals(fg, read()!!.head.fg) }
        file.writeText(file.readText().replace(",\"fg\":\"com.engine|ru-1|\"", "")); assertFalse("\"fg\"" in file.readText()); assertNull(read()!!.head.fg); assertEquals(head, read()!!.head)
        assertTrue(head.copy(fg = "").fits(head.copy(fg = "com.engine||")))
    }

    /** Обрыв на любом байте: место - из последней целой строки, а без целого начала дневника нет. */
    @Test fun tornAnywhere() {
        val marks = listOf(mark(5, 0), mark(40, 12), mark(90, 30), mark(123, 456))
        RecordLog.start(dir.root, head, marks.take(1)).let { l -> marks.drop(1).forEach(l::add) }
        val whole = file.readBytes(); val ends = whole.indices.filter { whole[it] == '\n'.code.toByte() }.map { it + 1 }
        assertEquals(5, ends.size)
        for (size in 0..whole.size) {
            file.writeBytes(whole.copyOf(size)); val n = ends.count { it <= size }
            assertEquals("$size", if (n < 2) null else marks[n - 2], read()?.last)
        }
        // место на диске отвели, а строка не легла
        file.writeBytes(whole.copyOf(ends[2]) + ByteArray(40) + '\n'.code.toByte() + whole.copyOfRange(ends[3], ends[4])); assertEquals(marks[1], read()!!.last)
    }

    /** На диск сразу ложатся строки, после которых удаляют поток и собранный файл; строка на предложение не ждет. */
    @Test fun firmBeforeDelete() {
        val whole = mark(90, 30).copy(whole = true); val next = mark(90, 0, 1)
        assertEquals(listOf(false, true, true, false), listOf(mark(5, 0), mark(90, 30), whole, next, mark(120, 8, 1)).zipWithNext { a, b -> RecordLog.firm(a, b) })
    }

    /** Сами спрашиваем о незаконченной записи два раза, счет переживает процесс; запись продолжили - снова два. */
    @Test fun asksTwice() {
        fun asks() = List(3) { RecordLog.ask(dir.root) }
        RecordLog.start(dir.root, head, listOf(mark(5, 0))).add(mark(40, 12))
        assertEquals(listOf(true, true, false), asks()); assertEquals("дневник цел", mark(40, 12), read()!!.last)
        RecordLog.start(dir.root, head, listOf(mark(40, 12))); assertEquals(listOf(true, true, false), asks())
        dir.root.deleteRecursively(); assertEquals("считать негде", listOf(true, true, true), asks())
    }

    /** Звука меньше, чем обещано, - место раньше; новая часть пишется с нуля, и к прошлой не вернуться. */
    @Test fun placeBySound() {
        val l = RecordLog.start(dir.root, head, listOf(mark(5, 0))); l.add(mark(40, 12)); l.add(mark(90, 30))
        assertEquals(listOf(5, 5, 40, 40, 90, 90), listOf(0L, 11L, 12L, 29L, 30L, 99L).map { read()!!.at(it)!!.place })
        l.add(mark(100, 0, 1)); l.add(mark(150, 20, 1)); assertEquals(listOf(100, 150), listOf(19L, 20L).map { read()!!.at(it)!!.place })
        RecordLog.start(dir.root, head, listOf(mark(90, 30))); assertNull(read()!!.at(29))
        // собранный файл потока не ждет
        RecordLog.start(dir.root, head, listOf(mark(90, 30).copy(whole = true))); assertEquals(90, read()!!.at(0)!!.place)
    }

    /** Места непрочитанного: сбой до обрыва и сбой после него - два места, откат перед вторым оставляет одно, и повтор его не удваивает. */
    @Test fun lostPlaces() {
        val one = 20..29; val two = 70..88
        val l = RecordLog.start(dir.root, head, listOf(mark(5, 0))); l.add(mark(40, 12) + listOf(one))
        fun lost() = read()!!.last.run { skipped to lost }
        assertEquals(2 to listOf(one), lost())
        val again = RecordLog.start(dir.root, head, read()!!.let { it.upTo(it.last) }); again.add(mark(60, 20) + listOf(one)); again.add((again.last + listOf(two)).copy(place = 90, frames = 30))
        assertEquals(3 to listOf(one, two), lost())
        val back = read()!!.at(29)!!; assertEquals(listOf(one), back.lost)
        RecordLog.start(dir.root, head, read()!!.upTo(back)).run { assertEquals(2 to listOf(one), lost()); add((last + listOf(two)).copy(place = 90, frames = 31)) }
        assertEquals(3 to listOf(one, two), lost())
        assertEquals("в строке только новые", listOf("20-29", "70-88"), file.readLines().drop(1).map { it.substringAfterLast('\t') }.filter { it.isNotEmpty() })
        // дневник без мест: строка кончается на главе
        file.writeText(file.readText().replace(Regex("\t[^\t]*\n"), "\n")); assertEquals(3 to emptyList<IntRange>(), lost()); assertEquals(mark(90, 0).chapter.substringBefore('«'), read()!!.last.chapter.substringBefore('«'))
        file.writeText(file.readText() + "1\t2\t0\t0\t0\t0\t0\t0\t\t\t5-\n"); assertEquals("испорченное место - не строка", 3, read()!!.last.skipped)
    }

    /** Главы 1..3 - места 0..99, 100..199 и 200..299. Списка касается только записанное сейчас. */
    @Test fun unread() {
        val book = head.copy(from = 0); val first = 20..29; val third = listOf(210..219, 250..259)
        fun was(lost: List<IntRange>, h: RecordLog.Head = book) = RecordLog.start(dir.root, h, listOf(mark(300, 0).copy(skipped = 0) + lost)).let { read()!! }
        fun now(from: Int, until: Int, lost: List<IntRange> = emptyList(), old: RecordLog? = was(listOf(first) + third), h: RecordLog.Head = book) =
            RecordLog.unread(old, h.copy(from = from), mark(until, 0).copy(skipped = 0) + lost)?.let { it.skipped to it.lost }
        assertEquals("глава 1 без сбоев", 2 to third, now(0, 100))
        assertEquals("глава 1 с новым сбоем", 3 to listOf(40..49) + third, now(0, 100, listOf(40..49)))
        assertEquals("глава 3 сбилась там же", 3 to listOf(first) + third, now(200, 300, third))
        assertEquals("ничего не записано", 3 to listOf(first) + third, now(0, 0))
        assertEquals("глава 3 до обрыва", 2 to listOf(first, third[1]), now(200, 250))
        assertEquals("вся книга", 1 to listOf(150..159), now(0, 300, listOf(150..159))); assertNull("вся и без сбоев", now(0, 300))
        for (other in listOf(book.copy(uri = "content://a/другая"), book.copy(content = "другой"), book.copy(parser = 16))) { assertNull("$other", now(0, 100, h = other)); assertEquals("$other", 1 to listOf(first), now(0, 100, listOf(first), h = other)) }
        assertEquals("списка не было", 1 to listOf(first), now(0, 100, listOf(first), old = null))
        // мест больше, чем показывает окно: счет точный
        val many = List(300) { it..it }; assertEquals(200 to many.drop(100), now(0, 100, old = was(many)))
        assertEquals("дневник без начала", Int.MAX_VALUE, was(third, head).head.from)
    }

    /** Продолжать есть что, когда хоть кадр записан или хоть глава готова. */
    @Test fun worth() {
        for ((m, want) in listOf(mark(5, 0) to false, mark(5, 1) to true, mark(5, 0, 1).copy(files = 0) to false, mark(5, 0, 1) to true, mark(5, 0).copy(whole = true) to true))
            assertEquals("$m", want, RecordLog.start(dir.root, head, listOf(m)).worth)
    }

    /** Главы файла - по первому месту каждой, и только этого файла, в том числе после обрыва. */
    @Test fun chapters() {
        val l = RecordLog.start(dir.root, head, listOf(mark(5, 0)))
        for (m in listOf(mark(40, 12), mark(60, 30), mark(90, 40), mark(100, 75))) l.add(m)
        fun name(at: Int) = mark(at, 0).chapter
        val want = listOf(0L to name(5), 30 * 1024 * 1000L / 24000 to name(60), 75 * 1024 * 1000L / 24000 to name(100))
        assertEquals(want, l.chapters()); assertEquals(want, read()!!.chapters())
        assertEquals(want.take(2), RecordLog.start(dir.root, head, read()!!.let { it.upTo(it.at(50)!!) }).chapters())
        RecordLog.start(dir.root, head, listOf(mark(5, 0))).run { add(mark(60, 30)); add(mark(110, 0, 1)); add(mark(150, 9, 1)); assertEquals(listOf(0L to name(110), 384L to name(150)), chapters()) }
    }

    @Test fun fits() {
        assertTrue(head.fits(head.copy(target = "другое", title = "", rate = 48000, folder = null, blank = false)))
        for (other in listOf(head.copy(voice = "ru_baya"), head.copy(voice = null), head.copy(tempo = 1.2f), head.copy(content = "abd"), head.copy(parser = 16), head.copy(uri = "x"), head.copy(last = 8), head.copy(first = 0), head.copy(split = RecordSplit.ONE)))
            assertFalse("$other", head.fits(other))
        // главы поделили иначе: те же номера - уже другие главы; прежний дневник о делении молчит
        val cut = head.copy(toc = 5); assertTrue(cut.fits(cut.copy())); assertFalse(cut.fits(cut.copy(toc = 6))); assertTrue(head.fits(cut))
        for (toc in listOf(null, 5)) { RecordLog.start(dir.root, head.copy(toc = toc), listOf(mark(5, 0))); assertEquals(toc, read()!!.head.toc) }
    }
}
