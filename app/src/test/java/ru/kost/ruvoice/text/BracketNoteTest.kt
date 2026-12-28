package ru.kost.ruvoice.text

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.kost.ruvoice.Pipeline
import ru.kost.ruvoice.TestData

/** Правило bracket_note: скобки словами (просьба 27.12.2026). */
class BracketNoteTest {
    private val d = TestData.data()
    private fun say(t: String, open: String = "O", close: String = "C") = BracketNote.apply(t, open, close)
    private val on = Rules(bracketOpen = "O", bracketClose = "C").with("bracket_note", true)
    private fun plan(t: String, r: Rules = on, layer: TextLayer = Layers.RU) = Pipeline.plan(t, d, 0, 0, rules = r, layer = layer).joinToString(" ") { it.text }

    @Test fun words() {
        assertEquals("Он, (O, мой брат, C), пришел.", say("Он (мой брат) пришел."))
        assertEquals("Год, [O, по старому стилю, C].", say("Год [по старому стилю]."))
        assertEquals("Дом, (O, старый, [O, очень старый, C], C), стоит.", say("Дом (старый [очень старый]) стоит."))
        assertEquals("(O, Входит Гамлет, C)", say("(Входит Гамлет)"))
        assertEquals("Ушел, (O. совсем! C).", say("Ушел (совсем!)."))
        assertEquals("Он (3) и, (O, см. рис. 3, C), дальше.", say("Он (3) и (см. рис. 3) дальше."))
    }

    /** Номера, формулы, сноски, смайлики и непарная скобка - не дополнение к тексту. */
    @Test fun silent() {
        for (t in listOf("1) первое, 2) второе", "а) второе", "(а) первое", "f(x) и f(ab)", "друг(и)", "Итого (3).", "Считаем (2 + 2) * 2.", "Сноска[12].", "Рад :)", "Скобки ().", "Слово (один без пары", "и второй) без пары", "Разные (скобки]."))
            assertEquals(t, say(t))
    }

    @Test fun oneSide() {
        assertEquals("Он, (O, брат).", say("Он (брат).", close = "")); assertEquals("Он (брат, C).", say("Он (брат).", open = ""))
        assertEquals("Он (брат).", say("Он (брат).", "", ""))
    }

    /** По умолчанию выключено, работает в книге и у чтеца, только по-русски, уживается с кавычками. */
    @Test fun inPipeline() {
        val t = "Он (мой брат) пришёл."
        assertFalse(Rules().on("bracket_note")); assertEquals(t, plan(t, Rules()))
        assertEquals("Он, (O, мой брат, C), пришёл.", plan(t)); assertEquals("Он, (O, мой брат, C), пришёл.", plan(t, on.screenReader()))
        assertEquals("Ён (мой брат) тут.", plan("Ён (мой брат) тут.", layer = Layers.of("be")))
        assertTrue("скобка открывается, мой брат, скобка закрывается" in plan(t, Rules().with("bracket_note", true)))
        val both = Rules(quoteOpen = "Q", quoteClose = "W", bracketOpen = "O", bracketClose = "C").with("bracket_note", true).with("quote_note", true)
        assertEquals("Книга, (O, «Q, Дом, W», C), лежит.", plan("Книга («Дом») лежит.", both))
    }
}
