package ru.kost.ruvoice.reader

import org.junit.Assert.*
import org.junit.Test
import ru.kost.ruvoice.reader.TableRows.Cell

class TableRowsTest {
    private fun row(vararg c: Pair<Int, Int>) = c.map { Cell(it.first, it.second.toFloat()) }
    private fun columns(avail: Int, vararg r: List<Cell>) = TableRows.columns(r.toList(), avail.toFloat(), 10f, 30f, 0.3f * avail)

    @Test fun columns() {
        val c = columns(1000, row(0 to 100, 1 to 50, 2 to 40), row(0 to 20, 1 to 200, 2 to 10))
        assertTrue(c.fits.all { it }); assertArrayEquals(floatArrayOf(0f, 130f, 360f), c.x, 0.01f)
        // шапка не влезла: столбцы у остальных рядов, а она строкой
        val h = columns(500, row(0 to 300, 1 to 300, 2 to 100), row(0 to 20, 1 to 30, 2 to 10), row(0 to 10, 1 to 5, 2 to 9))
        assertArrayEquals(booleanArrayOf(false, true, true), h.fits); assertEquals(50f, h.x[1], 0.01f)
        // убирается подпись с широкой первой ячейкой, а не ряд, который длиннее всех
        val m = columns(500, row(0 to 380, 1 to 40), row(0 to 100, 1 to 100, 2 to 100, 3 to 150), row(0 to 90, 1 to 90, 2 to 90, 3 to 90))
        assertArrayEquals(booleanArrayOf(false, true, true), m.fits)
        // последняя ячейка переносится в своем столбце
        val l = columns(500, row(0 to 200, 1 to 3000)); assertTrue(l.fits[0]); assertEquals(210f, l.x[1], 0.01f)
        // объединенная шапка шире одного столбца второй не раздвигает
        val s = columns(1000, row(0 to 100, 1 to 250, 3 to 50), row(0 to 50, 1 to 60, 2 to 60, 3 to 60)); assertEquals(130f, s.x[1], 0.01f); assertEquals(220f, s.x[2], 0.01f); assertEquals(410f, s.x[3], 0.01f)
        assertFalse(columns(100, row(0 to 300, 1 to 300)).fits[0])
    }
}
