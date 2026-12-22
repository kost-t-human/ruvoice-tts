package ru.kost.ruvoice.player

import org.junit.Assert.*
import org.junit.Test

class AwakeMarksTest {
    private val marks = listOf(AwakeMark(100, 1), AwakeMark(500, 2))

    @Test fun slept() {
        assertEquals(500..900, AwakeMarks.slept(marks, 900))
        assertNull(AwakeMarks.slept(emptyList(), 900))
    }

    @Test fun addKeepsLast() {
        val l = (1..25).fold(emptyList<AwakeMark>()) { a, i -> AwakeMarks.add(a, AwakeMark(i, i.toLong())) }
        assertEquals(20, l.size)
        assertEquals(6, l.first().offset); assertEquals(25, l.last().offset)
    }

    private fun stir(offset: Int, at: Long) = AwakeMark(offset, at, stir = true)

    /** Ворочание: не чаще раза в 10 с, подряд идущие - одна метка, и касания из списка не вытесняются. */
    @Test fun stirsMerge() {
        val a = AwakeMarks.add(marks, stir(700, 20_000)); assertEquals(marks + stir(700, 20_000), a)
        assertSame("рано", a, AwakeMarks.add(a, stir(710, 29_999)))
        assertEquals(marks + stir(720, 30_000), AwakeMarks.add(a, stir(720, 30_000)))
        assertSame("только что касались", marks, AwakeMarks.add(marks, stir(510, 5)))
        assertEquals("после касания прежнее ворочание не нужно", marks + AwakeMark(730, 31_000), AwakeMarks.add(a, AwakeMark(730, 31_000)))
        assertEquals("часы перевели назад", marks + stir(720, 3), AwakeMarks.add(a, stir(720, 3)))
        val full = (1..20).map { AwakeMark(it, it.toLong()) }
        assertEquals(full + stir(900, 50_000), AwakeMarks.add(full, stir(900, 50_000)))
        assertEquals("спят с последнего ворочания", 700..900, AwakeMarks.slept(a, 900))
    }

    @Test fun resumeOffset() {
        assertEquals(420, AwakeMarks.resumeOffset(500, intArrayOf(300, 420, 470, 500, 560), 2))
        assertEquals(300, AwakeMarks.resumeOffset(310, intArrayOf(300, 420), 2))
        assertEquals(300, AwakeMarks.resumeOffset(500, intArrayOf(300, 420, 470, 500), 9))
    }

    @Test fun resumeOffsetEmptyStarts() = assertEquals(500, AwakeMarks.resumeOffset(500, intArrayOf(), 2))

    @Test fun resumeOffsetNegativeBack() = assertEquals(500, AwakeMarks.resumeOffset(500, intArrayOf(300, 420, 470, 500), -3))

    @Test fun sleptNullWhenStopBeforeMark() {
        assertNull(AwakeMarks.slept(marks, 300))
        assertNull(AwakeMarks.slept(marks, 500))
    }
}
