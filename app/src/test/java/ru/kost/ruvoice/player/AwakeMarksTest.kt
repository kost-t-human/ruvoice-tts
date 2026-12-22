package ru.kost.ruvoice.player

import org.junit.Assert.*
import org.junit.Test

class AwakeMarksTest {
    private val marks = listOf(AwakeMark(100, 1), AwakeMark(500, 2))

    @Test fun slept() {
        assertEquals(500..900, AwakeMarks.slept(marks, 900, 5))
        assertNull(AwakeMarks.slept(emptyList(), 900, 5))
    }

    @Test fun addKeepsLast() {
        val l = (1..25).fold(emptyList<AwakeMark>()) { a, i -> AwakeMarks.add(a, AwakeMark(i, i.toLong())) }
        assertEquals(20, l.size)
        assertEquals(6, l.first().offset); assertEquals(25, l.last().offset)
    }

    private fun stir(offset: Int, at: Long) = AwakeMark(offset, at, stir = true)

    /** Ворочание: не чаще раза в минуту и не сразу после касания; касания и ворочания друг друга из списка не вытесняют. */
    @Test fun stirsKept() {
        val a = AwakeMarks.add(marks, stir(700, 20_000)); assertEquals(marks + stir(700, 20_000), a)
        assertSame("рано", a, AwakeMarks.add(a, stir(710, 79_999)))
        assertEquals(a + stir(720, 80_000), AwakeMarks.add(a, stir(720, 80_000)))
        assertSame("только что касались", marks, AwakeMarks.add(marks, stir(510, 5)))
        val b = AwakeMarks.add(a, AwakeMark(730, 31_000)); assertEquals(a + AwakeMark(730, 31_000), b)
        assertSame("минута и через касание", b, AwakeMarks.add(b, stir(740, 45_000)))
        assertEquals("часы перевели назад", a + stir(720, 3), AwakeMarks.add(a, stir(720, 3)))
        val full = (1..20).map { AwakeMark(it, it.toLong()) }; val stirs = (1..12).map { stir(100 + it, it * 100_000L) }
        val all = stirs.fold(full) { l, m -> AwakeMarks.add(l, m) }
        assertEquals(full + stirs.drop(2), all)
        assertEquals(full.drop(1) + stirs.drop(2) + AwakeMark(900, 5_000_000), AwakeMarks.add(all, AwakeMark(900, 5_000_000)))
    }

    /** Уснул - первое ворочание, за которым 10 минут покоя: повороты во сне места не сдвигают. */
    @Test fun sleptFromFirstQuiet() {
        fun min(n: Int) = n * 60_000L
        val tossed = marks + stir(600, min(2)) + stir(700, min(5))
        assertEquals("покоя не было: последнее", 700..2000, AwakeMarks.slept(tossed, 2000, min(14)))
        assertEquals("и с поворотами через 5 минут", 800..2000, AwakeMarks.slept(tossed + stir(800, min(12)), 2000, min(20)))
        val turned = tossed + stir(1200, min(15)) + stir(1700, min(40))
        assertEquals("затих на пятой минуте", 700..2000, AwakeMarks.slept(turned, 2000, min(45)))
        assertEquals("проснулся и коснулся: считать заново", 1800..2000, AwakeMarks.slept(turned + AwakeMark(1800, min(41)), 2000, min(60)))
        assertEquals(1900..2000, AwakeMarks.slept(turned + AwakeMark(1800, min(41)) + stir(1900, min(43)), 2000, min(45)))
        assertNull("перемотали назад", AwakeMarks.slept(turned, 650, min(45)))
    }

    @Test fun resumeOffset() {
        assertEquals(420, AwakeMarks.resumeOffset(500, intArrayOf(300, 420, 470, 500, 560), 2))
        assertEquals(300, AwakeMarks.resumeOffset(310, intArrayOf(300, 420), 2))
        assertEquals(300, AwakeMarks.resumeOffset(500, intArrayOf(300, 420, 470, 500), 9))
    }

    @Test fun resumeOffsetEmptyStarts() = assertEquals(500, AwakeMarks.resumeOffset(500, intArrayOf(), 2))

    @Test fun resumeOffsetNegativeBack() = assertEquals(500, AwakeMarks.resumeOffset(500, intArrayOf(300, 420, 470, 500), -3))

    @Test fun sleptNullWhenStopBeforeMark() {
        assertNull(AwakeMarks.slept(marks, 300, 5))
        assertNull(AwakeMarks.slept(marks, 500, 5))
    }
}
