package ru.kost.ruvoice.book

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File

/** Файлы doc, собранные вручную: то, чего нет в образце от LibreOffice (своя метка сноски, группа фигур, однобайтный текст, порча). */
class DocTest {
    private class Bytes { val o = ByteArrayOutputStream(); fun n(v: Int, size: Int): Bytes { for (i in 0 until size) o.write(v ushr (8 * i)); return this }
        fun ints(vararg v: Int): Bytes { v.forEach { n(it, 4) }; return this }
        fun raw(b: ByteArray): Bytes { o.write(b); return this }
        fun get(): ByteArray = o.toByteArray() }
    private fun ByteArray.put(at: Int, v: Int, size: Int) { for (i in 0 until size) this[at + i] = (v ushr (8 * i)).toByte() }

    /** Контейнер CFB из потоков: сектора FAT, каталог, потоки. [spoil] правит готовый файл: (байты, номер первого сектора потока по имени). */
    private fun cfb(streams: Map<String, ByteArray>): ByteArray {
        val data = streams.mapValues { it.value.copyOf(maxOf(4096, (it.value.size + 511) / 512 * 512)) }
        val dirs = streams.size / 4 + 1; val body = dirs + data.values.sumOf { it.size / 512 }
        var fats = 1; while (fats * 128 < fats + body) fats++
        val out = ByteArray(512 + (fats + body) * 512); val fat = IntArray(fats * 128) { -1 }
        intArrayOf(0xD0, 0xCF, 0x11, 0xE0, 0xA1, 0xB1, 0x1A, 0xE1).forEachIndexed { i, b -> out[i] = b.toByte() }
        out.put(24, 0x3E, 2); out.put(26, 3, 2); out.put(28, 0xFFFE, 2); out.put(30, 9, 2); out.put(32, 6, 2); out.put(44, fats, 4); out.put(48, fats, 4); out.put(56, 4096, 4); out.put(60, -2, 4); out.put(68, -2, 4)
        for (i in 0 until 109) out.put(76 + i * 4, if (i < fats) i else -1, 4)
        for (i in 0 until fats) fat[i] = -3
        fun chain(from: Int, n: Int) { for (i in 0 until n) fat[from + i] = if (i == n - 1) -2 else from + i + 1 }
        chain(fats, dirs); var s = fats + dirs
        fun dir(i: Int, name: String, type: Int, right: Int, child: Int, start: Int, size: Int) {
            val at = 512 + fats * 512 + i * 128; name.toByteArray(Charsets.UTF_16LE).copyInto(out, at)
            out.put(at + 64, name.length * 2 + 2, 2); out.put(at + 66, type, 1); out.put(at + 68, -1, 4); out.put(at + 72, right, 4); out.put(at + 76, child, 4); out.put(at + 116, start, 4); out.put(at + 120, size, 4)
        }
        dir(0, "Root Entry", 5, -1, 1, -2, 0)
        data.entries.forEachIndexed { i, (name, b) ->
            dir(i + 1, name, 2, if (i == data.size - 1) -1 else i + 2, -1, s, b.size); chain(s, b.size / 512); b.copyInto(out, 512 + s * 512); s += b.size / 512
        }
        fat.forEachIndexed { i, v -> out.put(512 + i * 4, v, 4) }
        return out
    }

    /** Один абзацный отрезок на весь текст (свойства есть, но пустые). [table] - части по месту их адреса в заголовке файла. */
    private fun doc(main: String, notes: String = "", boxes: String = "", narrow: String = "", table: Map<Int, ByteArray> = emptyMap(), chpPage: ByteArray? = null, tail: ByteArray = ByteArray(0)): File {
        val fib = ByteArray(0x400); fib.put(0, 0xA5EC, 2); fib.put(2, 193, 2); fib.put(10, 0x200, 2)
        fib.put(0x4C, main.length + narrow.length, 4); fib.put(0x50, notes.length, 4); fib.put(0x4C + 24, boxes.length, 4)
        // Однобайтный кусок стоит в теле последним.
        val parts = listOf(main to true, narrow to false, notes + boxes to true).filter { it.first.isNotEmpty() }
        val text = Bytes(); val pcd = Bytes(); val cps = Bytes().ints(0); var cp = 0
        for ((t, wide) in parts) {
            val at = 0x400 + text.o.size(); cp += t.length; cps.ints(cp)
            pcd.n(0, 2).n(if (wide) at else at * 2 or 0x40000000, 4).n(0, 2); text.raw(t.toByteArray(if (wide) Charsets.UTF_16LE else charset("windows-1252")))
        }
        val end = 0x400 + text.o.size(); val page = (end + 511) / 512
        val pap = ByteArray(512); pap.put(0, 0x400, 4); pap.put(4, end, 4); pap[8] = 100; pap[200] = 2; pap[511] = 1
        val word = Bytes().raw(fib).raw(text.get()).raw(ByteArray(page * 512 - end)).raw(pap).raw(chpPage ?: ByteArray(512)).raw(tail).get()
        val all = linkedMapOf(0x1A2 to Bytes().n(2, 1).n(cps.o.size() + pcd.o.size(), 4).raw(cps.get()).raw(pcd.get()).get(), 0x102 to Bytes().ints(0x400, end, page).get())
        if (chpPage != null) all[0xFA] = Bytes().ints(0x400, end, page + 1).get()
        all += table; val t = Bytes().ints(0)
        for ((at, b) in all) { word.put(at, t.o.size(), 4); word.put(at + 4, b.size, 4); t.raw(b) }
        return tmp(cfb(mapOf("WordDocument" to word, "1Table" to t.get())))
    }
    /** Место хвоста (tail) в потоке WordDocument. */
    private fun tailAt(chars: Int) = ((0x400 + chars * 2 + 511) / 512 + 2) * 512

    private fun tmp(b: ByteArray) = File.createTempFile("doc", ".doc").apply { deleteOnExit(); writeBytes(b) }
    private fun html(f: File) = Doc(f).use { c -> c.convert().html }.removePrefix("<html><body>").removeSuffix("</body></html>").trim()

    // ---------- сноски и текст ----------

    @Test fun plain() = assertEquals("<p>Раз</p>\n<p>два</p>", html(doc("Раз\rдва\r")))

    /** F1: сноска со своей меткой "*". В тексте сноски стоит та же звездочка. */
    @Test fun noteWithOwnMark() {
        val notes = mapOf(0xAA to Bytes().ints(5, 12).n(0, 2).get(), 0xB2 to Bytes().ints(0, 7, 8).get())
        assertEquals("<p>Слово<a epub:type=\"noteref\" href=\"#n1\">*</a> еще</p>\n<aside epub:type=\"footnote\" id=\"n1\"><p>Сноска</p>\n</aside>", html(doc("Слово* еще\r", "Сноска\r\r", table = notes)))
    }

    /** F1: сноска, в тексте которой стоит ее же метка, не зацикливает разбор. */
    @Test fun noteInsideItself() {
        val notes = mapOf(0xAA to Bytes().ints(5, 12).n(0, 2).get(), 0xB2 to Bytes().ints(-11, 4, 8).get())
        val s = html(doc("Слово* еще\r", "Сноска\r\r", table = notes))
        assertTrue(s, s.startsWith("<p>Слово<a ") && "</a> еще</p>" in s)
    }

    @Test fun narrowPiecesAndColumnBreak() = assertEquals("<p>Было слово café «the»</p>", html(doc("Было\u000Eслово ", narrow = "café «the»\r")))

    /** F5: испорченная страница оформления знаков не роняет книгу. */
    @Test fun brokenChpPage() = assertEquals("<p>Текст</p>", html(doc("Текст\r", chpPage = ByteArray(512).also { it[511] = -1 })))

    /** Сноски на один большой скрытый кусок: предел работы, а не часы. */
    @Test(timeout = 60_000) fun manyNotesOverHiddenRange() {
        val n = 30_000; val hidden = ByteArray(512); val main = "а" + "*".repeat(n) + "\r"; val note = "б".repeat(200_000) + "\r"
        val end = 0x400 + (main.length + note.length) * 2
        hidden.put(0, 0x400, 4); hidden.put(4, 0x400 + main.length * 2, 4); hidden.put(8, end, 4); hidden[13] = 100; hidden[200] = 3; hidden.put(201, 0x083C, 2); hidden[203] = 1; hidden[511] = 2
        val ref = Bytes(); for (i in 0..n) ref.ints(1 + i); ref.raw(ByteArray(n * 2)); val txt = Bytes(); for (i in 0..n + 1) txt.ints(if (i % 2 == 0) 0 else note.length)
        Doc(doc(main, note, table = mapOf(0xAA to ref.get(), 0xB2 to txt.get()), chpPage = hidden)).use { assertTrue(it.convert().damaged) }
    }

    /** Незакрытые поля: проверка на каждый знак не должна перебирать их все. */
    @Test(timeout = 60_000) fun openFields() {
        val s = html(doc("\u0013".repeat(300_000) + "\r" + "а".repeat(300_000) + "\r"))
        assertEquals(300_000 + 7, s.length)
    }

    // ---------- фигуры ----------

    private fun rec(ver: Int, inst: Int, type: Int, body: ByteArray) = Bytes().n(ver or (inst shl 4), 2).n(type, 2).n(body.size, 4).raw(body).get()
    private fun box(type: Int, vararg kids: ByteArray) = rec(15, 0, type, kids.fold(ByteArray(0)) { a, b -> a + b })
    private fun sp(id: Int, flags: Int, pib: Int = 0, alt: String? = null, hidden: Boolean = false): ByteArray {
        val text = alt?.let { (it + "\u0000").toByteArray(Charsets.UTF_16LE) }; val props = Bytes(); var n = 0
        if (pib > 0) { props.n(0x4104, 2).ints(pib); n++ }
        if (text != null) { props.n(0xC381, 2).ints(text.size); n++ }
        if (hidden) { props.n(0x03BF, 2).ints(0x20002); n++ }
        return box(0xF004, rec(2, 1, 0xF00A, Bytes().ints(id, flags).get()), rec(3, n, 0xF00B, props.raw(text ?: ByteArray(0)).get()))
    }
    private val png = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10, 0, 0, 0, 13, 1)
    private val blip = rec(0, 0x6E0, 0xF01E, ByteArray(17) + png)
    /** Рисунок тела: [shapes] лежат в корневой группе; картинка 1 лежит в WordDocument на месте [at]. */
    private fun art(at: Int, vararg shapes: ByteArray, header: ByteArray = ByteArray(0)) =
        box(0xF000, box(0xF001, rec(2, 6, 0xF007, ByteArray(36).also { it.put(20, blip.size, 4); it.put(28, at, 4) }))) +
            byteArrayOf(0) + box(0xF002, box(0xF003, sp(1024, 5), *shapes)) + byteArrayOf(1) + box(0xF002, box(0xF003, sp(2048, 5), header))
    private fun spa(cp: Int, id: Int) = Bytes().ints(cp, cp + 1, id).raw(ByteArray(22)).get()
    private fun txbx(vararg r: Pair<Int, Int>): ByteArray { val b = Bytes(); var cp = 0; b.ints(0); for ((_, len) in r) { cp += len; b.ints(cp) }; for ((id, _) in r) b.raw(ByteArray(14)).ints(id, 0); return b.get() }

    /** F3: картинка сгруппирована с подписью, якорь указывает на группу. */
    @Test fun groupedPictureAndCaption() {
        val main = "До \u0008 после\r"; val boxes = "Рис. 1\r"
        fun file(vararg s: ByteArray) = doc(main, boxes = boxes, tail = blip, table = mapOf(0x1DA to spa(3, 2000), 0x25A to txbx(2002 to 7), 0x22A to art(tailAt(main.length + boxes.length), *s)))
        val at = tailAt(main.length + boxes.length)
        val f = file(box(0xF003, sp(2000, 0x201, alt = "Схема"), box(0xF003, sp(2005, 0x203), sp(2001, 0xA02, pib = 1)), sp(2002, 0xA02)))
        assertEquals("<p>До <img src=\"doc/w$at\" alt=\"Схема\"/> после</p>\n<p>Рис. 1</p>", html(f))
        Doc(f).use { org.junit.Assert.assertArrayEquals(png, it.image("doc/w$at")) }
        // Скрытая группа прячет все свои части.
        assertEquals("<p>До  после</p>", html(file(box(0xF003, sp(2000, 0x201, hidden = true), sp(2001, 0xA02, pib = 1), sp(2002, 0xA02)))))
        // Группа внутри самой себя.
        assertEquals("<p>До <img src=\"doc/w$at\"/> после</p>\n<p>Рис. 1</p>", html(file(box(0xF003, sp(2000, 0x201), sp(2000, 0x201), sp(2001, 0xA02, pib = 1), sp(2002, 0xA02)))))
    }

    /** Описание группы звучит один раз, у первой картинки, и вместе с ее собственным; имя файла вместо описания ему не мешает. */
    @Test fun groupDescription() {
        val main = "До \u0008 после\r"; val at = tailAt(main.length); val img = "<img src=\"doc/w$at\""
        fun read(vararg s: ByteArray) = html(doc(main, tail = blip, table = mapOf(0x1DA to spa(3, 2000), 0x22A to art(at, box(0xF003, *s)))))
        val group = sp(2000, 0x201, alt = "Схема")
        // Первая картинка лежит во вложенной группе: вторая описание не повторяет.
        assertEquals("<p>До $img alt=\"Схема\"/>$img/> после</p>", read(group, box(0xF003, sp(2005, 0x203), sp(2001, 0xA02, pib = 1)), sp(2002, 0xA02, pib = 1)))
        assertEquals("<p>До $img alt=\"Схема. Лодка\"/>$img alt=\"Парус\"/> после</p>", read(group, sp(2001, 0xA02, pib = 1, alt = "Лодка"), sp(2002, 0xA02, pib = 1, alt = "Парус")))
        assertEquals("<p>До $img alt=\"Схема\"/> после</p>", read(group, sp(2001, 0xA02, pib = 1, alt = "C:\\a.png")))
        assertEquals("<p>До $img alt=\"Схема порта. Лодка\"/> после</p>", read(sp(2000, 0x201, alt = "Схема порта."), sp(2001, 0xA02, pib = 1, alt = "Лодка")))
    }

    /** Группы цепочкой: каждая держит следующую. Глубина рекурсии ограничена, последняя картинка все равно читается. */
    @Test(timeout = 60_000) fun chainOfGroups() {
        val main = "До \u0008 после\r"; val at = tailAt(main.length); val n = 40_000
        val chain = Bytes(); for (i in 0 until n) chain.raw(box(0xF003, sp(5000 + i, 0x201), sp(5001 + i, 0x201, pib = if (i == n - 1) 1 else 0)))
        assertEquals("<p>До  после</p>\n<p><img src=\"doc/w$at\"/></p>", html(doc(main, tail = blip, table = mapOf(0x1DA to spa(3, 5000), 0x22A to art(at, chain.get())))))
    }

    /** F3: на фигуру никто не указывает - текст и картинка идут в конце; удаленная фигура и картинка колонтитула не читаются. */
    @Test fun lostShapesAtTheEnd() {
        val main = "До\r"; val boxes = "Надпись\r"; val at = tailAt(main.length + boxes.length)
        assertEquals("<p>До</p>\n<p>Надпись</p>\n<p><img src=\"doc/w$at\"/></p>", html(doc(main, boxes = boxes, tail = blip, table = mapOf(0x25A to txbx(2002 to 8),
            0x22A to art(at, sp(2002, 0xA00), sp(2003, 0xA00, pib = 1), sp(2004, 0xA08, pib = 1), header = sp(2050, 0xA00, pib = 1))))))
    }

    /** Длина описания больше файла: переполнение суммы не должно ронять разбор. */
    @Test fun hugePropertyLength() {
        val main = "До \u0008 после\r"
        val bad = box(0xF004, rec(2, 1, 0xF00A, Bytes().ints(2000, 0xA00).get()), rec(3, 1, 0xF00B, Bytes().n(0xC381, 2).ints(Int.MAX_VALUE).get()))
        assertEquals("<p>До  после</p>", html(doc(main, table = mapOf(0x1DA to spa(3, 2000), 0x22A to art(0, bad)))))
    }

    // ---------- контейнер ----------

    private fun reason(f: File): BookError.Reason? = try { Doc(f).use { it.convert() }; null } catch (e: BookError) { e.reason }

    /** F6: 8 МБ почти из одних таблиц секторов с одной длинной цепочкой: раньше просили 1 ГБ. */
    @Test(timeout = 60_000) fun fatOfTheWholeFile() {
        val sectors = 16384; val difat = 130; val b = ByteArray(512 + sectors * 512); cfb(mapOf("a" to ByteArray(1))).copyInto(b, 0, 0, 512)
        for (i in 0 until 109) b.put(76 + i * 4, difat + i, 4)
        b.put(48, 0, 4); b.put(60, 0, 4); b.put(68, 0, 4)
        var next = difat + 109
        for (d in 0 until difat) { for (i in 0 until 127) { b.put(512 + d * 512 + i * 4, if (next < sectors) next else -1, 4); next++ }; b.put(512 + d * 512 + 508, if (d == difat - 1) -2 else d + 1, 4) }
        for (i in 0 until (sectors - difat) * 128) b.put(512 + difat * 512 + i * 4, i + 1, 4)
        assertEquals(BookError.Reason.DAMAGED, reason(tmp(b)))
    }

    /** Циклы: DIFAT, цепочка потока, каталог. Разбор кончается, книга помечена. */
    @Test(timeout = 60_000) fun cycles() {
        val whole = doc("Раз\rдва\r").readBytes()
        val difat = whole.copyOf(); difat.put(68, 1, 4); difat.put(512 + 512 + 508, 1, 4); for (i in 1 until 109) difat.put(76 + i * 4, -1, 4)
        Cfb(tmp(difat)).use { assertTrue(it.damaged) }
        // Поток WordDocument начинается с сектора 2 и замкнут на себя.
        val loop = whole.copyOf(); loop.put(512 + 3 * 4, 2, 4)
        Cfb(tmp(loop)).use { c -> val s = c.stream("WordDocument")!!; assertTrue(s.bytes(0, 1 shl 20).size <= 1024); assertTrue(c.damaged) }
        val dir = whole.copyOf(); dir.put(512 + 512 + 128 + 68, 1, 4); dir.put(512 + 512 + 2 * 128 + 72, 1, 4)
        Cfb(tmp(dir)).use { assertTrue(it.has("1Table")) }
        Cfb(tmp(whole)).use { c -> c.stream("WordDocument")!!.bytes(0, 1 shl 20); assertFalse(c.damaged) }
    }
}
