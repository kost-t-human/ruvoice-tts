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
