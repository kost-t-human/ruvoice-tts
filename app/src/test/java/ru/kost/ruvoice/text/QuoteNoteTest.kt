package ru.kost.ruvoice.text

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.kost.ruvoice.Pipeline
import ru.kost.ruvoice.TestData

/** Правило quote_note: кавычки словами (просьба с 4pda, 24.12.2026). */
class QuoteNoteTest {
    private val d = TestData.data()
    private fun say(t: String, open: String = "O", close: String = "C") = QuoteNote.apply(t, open, close)
    private val on = Rules(quoteOpen = "O", quoteClose = "C").with("quote_note", true)
    private fun plan(t: String, r: Rules = on, layer: TextLayer = Layers.RU) = Pipeline.plan(t, d, 0, 0, rules = r, layer = layer)

    @Test fun allKinds() {
        assertEquals("Роман, «O, Война и мир, C», понравился.", say("Роман «Война и мир» понравился."))
        assertEquals("Роман, \"O, Война и мир, C\", понравился.", say("Роман \"Война и мир\" понравился."))
        assertEquals("Роман, “O, Война и мир, C”.", say("Роман “Война и мир”."))
        assertEquals("«O, Книга, „O, Дом, C“, продана, C»", say("«Книга „Дом“ продана»"))
        assertEquals("(\"O, да, C\")", say("(\"да\")"))
    }

    /** Интонация вопроса и крика остается у них: пояснение стоит своей фразой. */
    @Test fun phraseApart() {
        assertEquals("«O. Кто там? C» — спросил он.", say("«Кто там?» — спросил он."))
        assertEquals("Он крикнул: \"O. Стой! C\". Все встали.", say("Он крикнул: \"Стой!\" Все встали."))
        assertEquals("«O. Кто там? C», спросил он.", say("«Кто там?» спросил он."))
        assertEquals("«O, Да, C», — сказал он.", say("«Да», — сказал он."))
        assertEquals("реплика тянется дальше абзаца", "«O. Я ушёл.", say("«Я ушёл."))
    }

    @Test fun notQuotes() {
        for (t in listOf("Экран 15,6\" и 27\".", "Об\"явление висит.", "Без кавычек.", "\"", "« »", "30\" северной широты")) assertEquals(t, say(t))
        assertEquals("\"O, Экран 27, C\"", say("\"Экран 27\""))
    }

    @Test fun oneSide() {
        assertEquals("Роман, «O, Дом».", say("Роман «Дом».", close = "")); assertEquals("Роман «Дом, C».", say("Роман «Дом».", open = ""))
        assertEquals("Роман «Дом».", say("Роман «Дом».", "", ""))
    }

    /** Прямая речь узнаётся как без правила; по умолчанию выключено, в других языках правила нет, чтецу звучит тоже. */
    @Test fun inPipeline() {
        val t = "«Кто там?» — спросил он. Роман «Дом» продан."
        assertEquals(listOf("«O." to true, "Кто там?" to true, "C»" to true, "спросил он." to false, "Роман, «O, Дом, C», продан." to false), plan(t).map { it.text to it.speech })
        assertEquals(listOf("«Кто там?»" to true, "спросил он." to false, "Роман «Дом» продан." to false), plan(t, Rules()).map { it.text to it.speech })
        assertFalse(Rules().on("quote_note"))
        assertEquals("Роман «Дом».", plan("Роман «Дом».", layer = Layers.of("be")).joinToString(" ") { it.text })
        assertEquals("Роман, «O, Дом, C».", plan("Роман «Дом».", on.screenReader()).joinToString(" ") { it.text })
        assertTrue("кавычки открываются" in plan("Роман «Дом».", Rules().with("quote_note", true)).single().text)
    }
}
