package ru.kost.ruvoice.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import ru.kost.ruvoice.reader.ScrollRules.At

class ScrollRulesTest {
    private class Tape(vararg val h: Int?) : ScrollRules.Tape {
        override fun height(c: Int) = h[c]
        override fun next(c: Int) = (c + 1).takeIf { it < h.size }
        override fun prev(c: Int) = (c - 1).takeIf { it >= 0 }
    }
    private fun move(a: At, dy: Int, t: Tape) = ScrollRules.move(a, dy, t, gap = 10, room = 100)

    @Test fun insideAndAcrossChapters() {
        val t = Tape(300, 500, 300)
        assertEquals(At(0, 50) to 50, move(At(0, 0), 50, t))
        assertEquals("верх в просвете между главами", At(0, 305) to 5, move(At(0, 300), 5, t))
        assertEquals(At(1, 0) to 10, move(At(0, 300), 10, t))
        assertEquals(At(0, 290) to -30, move(At(1, 10), -30, t))
        assertEquals("через главу целиком", At(2, 80) to 900, move(At(0, 0), 900, Tape(300, 500, 900)))
    }

    @Test fun shortChapters() {
        val t = Tape(20, 20, 20, 20, 20, 300)
        assertEquals(At(3, 10) to 100, move(At(0, 0), 100, t))
        assertEquals(At(0, 0) to -100, move(At(3, 10), -500, t))
    }

    @Test fun ends() {
        val t = Tape(300, 150)
        assertEquals("начало", At(0, 0) to -20, move(At(0, 20), -500, t))
        assertEquals("последняя строка у нижнего поля", At(1, 50) to 360, move(At(0, 0), 9000, t))
        assertEquals(At(1, 50) to 0, move(At(1, 50), 1, t))
        assertEquals("переход к последнему абзацу: внизу пусто не остается", At(1, 50) to -80, move(At(1, 130), 0, t))
        assertEquals("книга короче экрана", At(0, 0) to 0, move(At(0, 0), 50, Tape(60)))
        assertEquals(At(0, 0) to -30, move(At(0, 30), 0, Tape(60)))
    }

    @Test fun nextNotReady() {
        val t = Tape(300, null, 300)
        assertEquals("край готового", At(0, 200) to 200, move(At(0, 0), 900, t))
        assertEquals("место не ползет, пока ждем главу", At(0, 280) to 0, move(At(0, 280), 0, t))
        assertEquals(At(0, 280) to 0, move(At(0, 280), 40, t))
        assertEquals("назад до несверстанной", At(2, 0) to -10, move(At(2, 10), -500, t))
        assertEquals("самой главы нет", At(1, 5) to 0, move(At(1, 5), 40, t))
    }

    @Test fun distance() {
        val t = Tape(300, 500, null, 300)
        fun d(a: At, b: At) = ScrollRules.distance(a, b, t, 10, 1000)
        assertEquals(40, d(At(0, 10), At(0, 50)))
        assertEquals(330, d(At(0, 10), At(1, 30)))
        assertEquals(-330, d(At(1, 30), At(0, 10)))
        assertNull(d(At(0, 0), At(3, 0)))
        assertNull(ScrollRules.distance(At(0, 0), At(1, 499), t, 10, 400))
    }
}
