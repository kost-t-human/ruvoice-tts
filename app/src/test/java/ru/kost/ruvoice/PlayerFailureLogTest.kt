package ru.kost.ruvoice

import org.junit.Assert.assertEquals
import org.junit.Test
import ru.kost.ruvoice.text.Segment

/** Сбой сегмента книги в журнале: этап, тип ошибки и место, без текста книги. */
class PlayerFailureLogTest {
    private val text = "Да. Первое предложение. Да. Глава 12."
    private val segs = listOf("Да.", "Первое предложение.", "Да.", "Глава двенадцать.").map { Segment(it) }

    @Test fun noBookTextInLine() = assertEquals("плеер: сбой, этап: синтез, NumberFormatException, сегмент со смещения 4",
        SynthJob.playerFailure("синтез", NumberFormatException("For input string: \"Первое\""), text, segs, segs[1]))

    /** Повтор фразы — свое место; сегмент, измененный заменами, — конец предыдущего. */
    @Test fun offsetOfRepeatedAndReplacedSegment() = assertEquals(listOf(0, 4, 24, 27), segs.map {
        SynthJob.playerFailure("подготовка", OutOfMemoryError(), text, segs, it).substringAfterLast(' ').toInt() })
}
