package ru.kost.ruvoice

import org.junit.Assert.*
import org.junit.Test
import ru.kost.ruvoice.player.Chunk
import ru.kost.ruvoice.player.Tape
import java.util.Locale

class AloudTest {
    /** Длинное - частями по знакам препинания, без них - по словам, ничего не теряя; на медленном темпе части короче. */
    @Test fun longTextInParts() {
        assertEquals(listOf("Да."), Aloud.parts(" Да. ", 1f)); assertEquals(emptyList<String>(), Aloud.parts(" ", 1f))
        val text = List(12) { "он шёл вдоль реки и думал о доме" }.joinToString(", ") + "."
        for (rate in listOf(0.5f, 1f, 2f)) {
            val parts = Aloud.parts(text, rate)
            assertEquals(text, parts.joinToString(" ")); assertTrue("$rate", parts.all { it.length <= 200 * rate }); assertTrue(parts.dropLast(1).all { it.endsWith(",") })
        }
        val bare = "слово ".repeat(100).trim(); assertEquals(bare, Aloud.parts(bare, 1f).joinToString(" "))
        val one = "а".repeat(450); assertEquals(one, Aloud.parts(one, 1f).joinToString(""))
    }

    /** Два предложения одним куском: делится и текст, ровно на слове. */
    @Test fun chunkSplitsWithText() {
        val text = "Он ушёл. Там его ждали."; val say = Aloud(text, "p", "", 1f, 1f, Locale("ru"))
        for (rate in listOf(0.5f, 1f, 6f)) {
            val n = Aloud.samples(text, rate, 8000); val at = Math.round(9.0 * n / text.length).toInt()
            val (a, b) = Tape.split(Chunk(ShortArray(n), true, listOf(Triple(0, 0, 2), Triple(at, 9, 12)), 0, say = say), at, 8000)
            assertEquals("Он ушёл. ", a.say!!.text); assertEquals("Там его ждали.", b.say!!.text); assertEquals(9, b.sourceStart); assertEquals(n, a.pcm.size + b.pcm.size)
        }
    }
}
