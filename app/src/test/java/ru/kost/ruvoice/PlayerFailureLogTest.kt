package ru.kost.ruvoice

import org.junit.Assert.*
import org.junit.Test
import ru.kost.ruvoice.text.Segment

/** Сбой сегмента книги в журнале: этап, тип ошибки и место, без текста книги. */
class PlayerFailureLogTest {
    private val text = "Да. Первое предложение. Да. Глава 12."
    private val segs = listOf("Да.", "Первое предложение.", "Да.", "Глава двенадцать.").map { Segment(it) }

    private fun line(stage: String, e: Throwable, seg: Segment?) = SynthJob.playerFailure(stage, e, text, segs, seg)

    @Test fun noBookTextInLine() {
        val l = line("синтез", NumberFormatException("For input string: \"Первое\""), segs[1])
        assertTrue(l, l.startsWith("плеер: сбой, этап: синтез, NumberFormatException, сегмент со смещения 4, PlayerFailureLogTest:"))
        assertFalse(l, "Первое" in l)
    }

    /** Разбор абзаца на сегменты: сообщение исключения — кусок книги, место падения видно по кадрам, свой класс среди них всегда. */
    @Test fun planFailure() {
        val bad = "<speak>Первое.<break time=\"soon\"/> Второе.</speak>"
        val e = NumberFormatException("For input string: \"soon\"").apply {
            fun at(c: String, line: Int) = StackTraceElement(c, "f", null, line)
            stackTrace = arrayOf(at("jdk.internal.math.FloatingDecimal", 2054), at("java.lang.Float", 455), at("java.lang.Float", 460), at("ru.kost.ruvoice.text.Ssml", 90), at("ru.kost.ruvoice.Pipeline", 40))
        }
        val l = SynthJob.playerFailure("разбор", e, bad, emptyList(), null)
        assertTrue(l, l.startsWith("плеер: сбой, этап: разбор, NumberFormatException, ") && "Ssml:" in l)
        assertFalse(l, "soon" in l || "Первое" in l)
        assertTrue(l, Regex("""[\w$]+:-?\d+""").findAll(l).count() in 3..4)
    }

    /** Повтор фразы — свое место; сегмент, измененный заменами, — конец предыдущего. */
    @Test fun offsetOfRepeatedAndReplacedSegment() = assertEquals(listOf(0, 4, 24, 27), segs.map {
        Regex("смещения (\\d+)").find(line("подготовка", OutOfMemoryError(), it))!!.groupValues[1].toInt() })
}
