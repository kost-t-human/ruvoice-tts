package ru.kost.ruvoice.player

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import ru.kost.ruvoice.book.*
import java.io.File
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

class AheadTest {
    @get:Rule val tmp = TemporaryFolder()
    private val root by lazy { File(tmp.root, "ahead") }
    private var free = 1L shl 40

    private fun doc(vararg text: String): BookDoc {
        var at = 0
        return BookDoc("t", "a", "ru", listOf(Chapter("", text.map { t -> Para(ParaKind.TEXT, t, emptyList(), emptyList(), at).also { at += t.length + 1 } })), emptyMap(), null)
    }
    private val book = doc("Он встал.", "Стемнело.")
    private fun ahead(d: BookDoc = book, limit: Long = Long.MAX_VALUE) = Ahead(root, d, limit, aac = false) { free }
    private fun files() = root.walk().filter { it.isFile && it.name != Ahead.OWNER }.toList()

    private val rnd = Random(1)
    private val chunks = listOf(
        Chunk(ShortArray(48_000) { (12_000 * sin(2 * PI * 180 * it / 48_000) + rnd.nextInt(-300, 300)).toInt().toShort() }, true, listOf(Triple(0, 100, 102), Triple(20_000, 103, 109)), 100, para = 100),
        Chunk(ShortArray(4_800), false, emptyList(), -1, para = 100),
        // размах во всю шкалу: вторая разность не помещается в 16 бит
        Chunk(ShortArray(999) { if (it % 2 == 0) Short.MIN_VALUE else Short.MAX_VALUE }, true, emptyList(), 110, para = 100),
        Chunk(ShortArray(5_000) { rnd.nextInt(-32768, 32768).toShort() }, true, listOf(Triple(7, 111, 115)), 111, para = 100),
        Chunk(ShortArray(0), true, emptyList(), 116, para = 100, part = true))

    private fun same(want: List<Chunk>, got: List<Chunk>) {
        assertEquals(want.size, got.size)
        for ((a, b) in want.zip(got)) {
            assertArrayEquals(a.pcm, b.pcm); assertEquals(a.ranges, b.ranges)
            assertEquals(listOf(a.speech, a.sourceStart, a.para, a.paraEnd, a.last, a.skip, a.part), listOf(b.speech, b.sourceStart, b.para, b.paraEnd, b.last, b.skip, b.part))
        }
    }

    @Test fun roundTrip() {
        assertNull("папки еще нет, ключ не нужен", ahead().read(100) { fail("ключ"); "" })
        assertTrue(ahead().write(100, "k", chunks, 48_000))
        same(chunks, ahead().read(100) { "k" }!!.toList())
        assertEquals(chunks.sumOf { it.pcm.size } * 1000L / 48_000, ahead().ms(100, "k"))
        assertNull("другой ключ", ahead().read(100) { "k2" }); assertNull("другое место", ahead().read(200) { "k" }); assertNull(ahead().ms(200, "k"))
        assertNull("другая книга", ahead(doc("Он встал.", "Рассвело.")).read(100) { "k" })
        assertEquals("времянок не осталось", 1, files().size)
    }

    /** Испорченный файл не звучит вовсе, а не до середины, и больше не мешает. */
    @Test fun brokenFileIsDropped() {
        ahead().write(100, "k", chunks, 48_000)
        val f = files().single(); val good = f.readBytes()
        val bad = listOf(ByteArray(0), good.copyOf(3), good.copyOf(8), good.copyOf(good.size - 1), good.copyOf().also { it[good.size / 2]++ }, good.copyOf().also { it[5]++ })
        for ((i, b) in bad.withIndex()) {
            f.writeBytes(b)
            assertNull("$i", ahead().read(100) { "k" }); assertFalse("$i", f.exists())
        }
        f.writeBytes(good); same(chunks, ahead().read(100) { "k" }!!.toList())
    }

    @Test fun onlyNeededIsKept() {
        val old = ahead(doc("Другая книга.")); old.write(0, "k", chunks, 48_000)
        for (p in listOf(0, 100, 200)) ahead().write(p, "k", chunks, 48_000)
        File(files().first { it.name.startsWith("100") }.parentFile, "300.k.tmp").writeText("недописан")
        ahead().keep(listOf(100 to "k", 200 to "k2", 300 to "k"), "file:///a")
        assertEquals(listOf("100.k"), files().map { it.name })
        assertEquals(Ahead.Total(ahead().ms(100, "k")!!, files().single().length()), Ahead.total(root))
        Ahead.forget(root, "file:///b"); assertEquals("убрали другую книгу", 1, files().size)
        assertEquals("file:///a", Ahead.owner(root))
        Ahead.forget(root, "file:///a"); assertFalse(root.exists()); assertNull(Ahead.owner(root))
        assertEquals(Ahead.Total(0, 0), Ahead.total(root)); Ahead.clear(root)
    }

    /** Предел: пишем, пока он не перейден; стал меньше - уходит самое дальнее, а не ближнее. */
    @Test fun limitDropsTheFarthest() {
        ahead().write(0, "k", chunks, 48_000); val one = files().single().length(); assertTrue(root.deleteRecursively())
        val a = ahead(limit = one * 5 / 2); val need = listOf(0, 100, 200, 1000).map { it to "k" }; a.keep(need, "u")
        for ((p, k) in need) if (a.room) assertTrue(a.write(p, k, chunks, 48_000))
        fun ready() = files().map { it.name.substringBefore('.').toInt() }.sorted()
        assertEquals("третий его перешел, четвертому некуда", listOf(0, 100, 200), ready())
        val b = ahead(limit = one * 5 / 2); b.keep(need, "u"); assertEquals("то же и в следующий запуск", listOf(0, 100, 200), ready()); assertFalse(b.room)
        Ahead.trim(root, one / 2); assertEquals(listOf(0), ready())
        Ahead.trim(root, Long.MAX_VALUE); assertEquals(listOf(0), ready()); assertEquals("u", Ahead.owner(root))
    }

    /** Вернулись назад, а предел занят дальним: оно уступает ближнему, но не дальше нужного места и не из-за полного телефона. */
    @Test fun farMakesRoomForNear() {
        ahead().write(0, "k", chunks, 48_000); val one = files().single().length(); assertTrue(root.deleteRecursively())
        val a = ahead(limit = one * 3 / 2); a.keep(listOf(0, 100, 200, 1000).map { it to "k" }, "u"); for (p in listOf(200, 1000)) assertTrue(a.write(p, "k", chunks, 48_000))
        assertFalse(a.room); assertTrue(a.makeRoom(0)); assertTrue(a.room); assertFalse("место есть - не трогать", a.makeRoom(0))
        assertTrue(a.write(0, "k", chunks, 48_000)); assertFalse(a.room); assertFalse("дальше нечего", a.makeRoom(200))
        assertEquals(listOf(0, 200), files().map { it.name.substringBefore('.').toInt() }.sorted())
    }

    /** С середины: звук ненужных кусков не достается. */
    @Test fun passSkipsBeginning() {
        ahead().write(100, "k", chunks, 48_000)
        same(chunks.drop(3), ahead().read(100, { at, words -> at < 111 && words.none { it.second >= 111 } }) { "k" }!!.toList())
    }

    @Test fun roomIsLeftToPhone() {
        free = Ahead.MIN_FREE - 1; assertFalse(ahead().room)
        free = Ahead.MIN_FREE + 1000; assertTrue(ahead().room)
        assertFalse("с файлом осталось бы меньше", ahead().write(100, "k", chunks, 48_000)); assertEquals(0, files().size)
        root.deleteRecursively(); root.writeText("папку не создать"); free = 1L shl 40
        assertFalse(ahead().write(100, "k", chunks, 48_000))
    }

    /** Ключ меняется от всего, что слышно, и от места слов в книге. */
    @Test fun keyOfSound() {
        fun text(s: String, vararg map: Int) = TtsText(s, map)
        fun key(t: TtsText, vararg sound: Any?) = Ahead.key(t, sound.asList())
        val t = text("Да", 0, 1, 2); val a = key(t, "xenia", listOf(1, "x"), 5L)
        assertEquals(a, key(text("Да", 0, 1, 2), "xenia", listOf(1, "x"), 5L))
        val other = listOf(key(text("До", 0, 1, 2), "xenia", listOf(1, "x"), 5L), key(text("Да", 0, 1, 3), "xenia", listOf(1, "x"), 5L),
            key(t, null, listOf(1, "x"), 5L), key(t, "xenia", listOf(2, "x"), 5L), key(t, "xenia", listOf(1, "x"), 6L))
        assertEquals(5, (other - a).toSet().size)
    }
}
