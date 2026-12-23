package ru.kost.ruvoice

import org.junit.Assert.*
import org.junit.Test
import ru.kost.ruvoice.Dicts.Kind.REPLACE
import ru.kost.ruvoice.Dicts.Kind.STRESS
import java.io.ByteArrayInputStream

class DictImportTest {
    private fun check(good: Int, off: Int, bad: List<Pair<Int, String>>, p: DictPreview) {
        assertEquals("понято, выключено, непонятно", listOf(good, off, bad.size), listOf(p.good, p.off, p.bad)); assertEquals(bad, p.first)
    }

    /** Комментарии, строки Демагога, выключенное, regex и мусор в одном файле; номера - как в файле. */
    private val mixed = listOf("# мой словарь", "замок з+амок", "творог=твор+ог", "", "злой дух=злой д+ух", "#off берег б+ерег", "~(\\d+) кг = \$1 килограмм",
        "~(битый = нет", "~(а) = \$2", "слово|сл+ово", "шоссе шосс+э сущ.", "мука = мук+а", "#off кот* = к+от*").joinToString("\r\n")

    @Test fun mixedFile() {
        check(3, 1, listOf(5 to "злой дух=злой д+ух", 7 to "~(\\d+) кг = \$1 килограмм", 8 to "~(битый = нет", 9 to "~(а) = \$2", 10 to "слово|сл+ово"),
            DictImport.preview(mixed.lines().filter { !it.startsWith("мука") }.joinToString("\r\n"), STRESS))
        val p = DictImport.preview(mixed, STRESS)
        assertEquals("примеров не больше пяти, счет полный", listOf(3, 1, 6, 5), listOf(p.good, p.off, p.bad, p.first.size))
        check(4, 1, listOf(2 to "замок з+амок", 8 to "~(битый = нет", 9 to "~(а) = \$2", 10 to "слово|сл+ово", 11 to "шоссе шосс+э сущ."), DictImport.preview(mixed, REPLACE))
    }

    /** Понятое в просмотре - то, что прочтет список после записи. */
    @Test fun sameAsWritten() {
        val lines = DictImport.written(mixed, STRESS).lines()
        assertEquals(listOf("з+амок", "твор+ог", "шосс+э"), listOf("замок", "творог", "шоссе").map { w -> lines.mapNotNull(DictLines::parseStress).last { it.first == w }.second })
        // непонятое чтения не меняет: "злой" не станет "духом"; строка на месте, выключенная
        assertEquals(setOf("замок", "творог", "шоссе"), lines.mapNotNull(DictLines::parseStress).map { it.first }.toSet())
        assertTrue(Dicts.OFF + "злой дух=злой д+ух" in lines); assertTrue("слово|сл+ово" in lines); assertEquals(mixed.lines().size, lines.dropLastWhile { it.isEmpty() }.size)
        assertEquals("второй раз не выключает", lines, DictImport.written(lines.joinToString("\n"), STRESS).lines())
        assertEquals("в заменах фраза - обычная строка", Dicts.importText(mixed, REPLACE), DictImport.written(mixed, REPLACE))
    }

    /** Файл не для этой вкладки: другой подошло бы больше. */
    @Test fun otherTabFits() {
        val words = "замок з+амок\nтворог твор+ог"; assertTrue(DictImport.preview(words, STRESS).fits > DictImport.preview(words, REPLACE).fits)
        val phrases = "старый замок=старый з+амок\nзлой дух = злой д+ух"; assertEquals(0, DictImport.preview(phrases, STRESS).fits); assertEquals(2, DictImport.preview(phrases, REPLACE).fits)
        // слова Демагога годятся обеим: выбор человека не оспаривать
        val both = "замок=з+амок\nтворог=твор+ог"; assertEquals(DictImport.preview(both, STRESS).fits, DictImport.preview(both, REPLACE).fits)
    }

    @Test fun encodingEmptyBinary() {
        check(2, 0, emptyList(), DictImport.preview(Dicts.decode("замок=з+амок\r\nтворог=твор+ог\r\n".toByteArray(charset("windows-1251"))), STRESS))
        for (t in listOf("", "\n\n", "# одни\n#комментарии")) check(0, 0, emptyList(), DictImport.preview(t, REPLACE))
        val b = ByteArray(200_000) { i -> if (i % 7 == 0) 0 else (i * 31 % 251).toByte() }
        for (k in Dicts.Kind.values()) DictImport.preview(Dicts.decode(b), k).let { p ->
            assertEquals("в картинке строк списка нет", 0, p.fits); assertTrue(p.bad > 0); assertEquals(DictImport.SHOWN, p.first.size)
            assertTrue(p.first.all { (_, l) -> l.length <= 81 && l.none { it.isISOControl() } })
        }
    }

    @Test fun readStopsOnFilm() {
        assertArrayEquals(byteArrayOf(1, 2, 3), DictImport.read(ByteArrayInputStream(byteArrayOf(1, 2, 3))))
        val film = object : java.io.InputStream() { override fun read() = 7; override fun read(b: ByteArray, off: Int, len: Int) = len }
        assertThrows(UserError::class.java) { DictImport.read(film) }
    }

    @Test fun hundredThousandLines() {
        val text = (1..100_000).joinToString("\n") { "слово$it сл+ово$it" }; val at = System.nanoTime()
        check(100_000, 0, emptyList(), DictImport.preview(text, STRESS)); assertEquals(100_000, DictImport.preview(text, REPLACE).bad)
        assertTrue("${(System.nanoTime() - at) / 1_000_000} мс", System.nanoTime() - at < 5_000_000_000)
    }
}
