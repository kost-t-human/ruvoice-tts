package ru.kost.ruvoice.player

import org.junit.Assert.assertArrayEquals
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
}
