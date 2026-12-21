package ru.kost.ruvoice.player

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import ru.kost.ruvoice.text.Layers
import ru.kost.ruvoice.text.Rules
import ru.kost.ruvoice.text.Splitter

class SentencesTest {
    @Test fun abbreviations() {
        assertArrayEquals(intArrayOf(0, 28), Sentences.starts("Он жил на ул. Ленина, д. 5. Потом уехал.", Rules(), Layers.RU))
    }

    @Test fun dialog() {
        val t = "— Да! — сказал он. Ушел."
        val parts = Splitter.sentences(t, Rules(), null, Layers.RU)
        var from = 0
        val want = parts.map { p -> t.indexOf(p.take(20).trim(), from).also { from = it + p.length } }.toIntArray()
        assertArrayEquals(want, Sentences.starts(t, Rules(), Layers.RU))
    }

    private fun starts(t: String) = Sentences.starts(t, Rules(), Layers.RU).toList()

    @Test fun ellipsisAtStart() = assertEquals(listOf(0, 12), starts("...Он ушел. Потом пришел."))
    @Test fun ellipsisInMiddle() = assertEquals(listOf(0, 11), starts("Он ушел... Потом пришел."))
    @Test fun ellipsisGlued() = assertEquals(listOf(0, 5, 12), starts("Ну...ладно. Да."))
    @Test fun spacedHyphenDialog() = assertEquals(listOf(0, 11, 25), starts("Он пришел. - Да, сказал. - Нет."))
    @Test fun noSpaceAfterStop() = assertEquals(listOf(0, 10), starts("Он пришел.Потом ушел."))
    @Test fun repeatedSentence() = assertEquals(listOf(0, 6), starts("— Да. — Да."))
    @Test fun newlineInside() = assertEquals(listOf(0, 14), starts("Он шел\nдомой. Потом сел."))
    @Test fun hyphenatedLineBreak() = assertEquals(listOf(0, 16), starts("Гра-\nфика есть. Дальше."))
    @Test fun countEqualsSplitter() {
        val t = "Раз!! Два?.. Три... — Четыре - пять. ... Шесть.Семь."
        assertEquals(Splitter.sentences(t, Rules(), null, Layers.RU).size, starts(t).size)
    }
}
