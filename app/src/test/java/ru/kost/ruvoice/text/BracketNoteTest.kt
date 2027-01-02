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
        for (t in listOf("1) первое, 2) второе", "а) второе", "(а) первое", "f(x) и f(ab)", "друг(и)", "Итого (3).", "Считаем (2 + 2) * 2.", "Сноска[12].", "Рад :)", "Скобки ().", "Слово (один без пары", "и второй) без пары", "Разные (скобки].",
            "Жаль :( но что поделать :)", "Сумма (a+b) тут.", "Это (не)возможно.", "См. https://ru.wikipedia.org/wiki/Мастер_(фильм) дальше."))
            assertEquals(t, say(t))
    }

    /** Номера внутри скобок пару не закрывают, а «том 3)» закрывает; ссылка в скобках свою скобку не съедает. */
    @Test fun numbersInside() {
        assertEquals("Купили, (O, а именно: 1) дом, 2) сад, C), недорого.", say("Купили (а именно: 1) дом, 2) сад) недорого."))
        assertEquals("Он, (O, том 3, C), и она, (O, том 4, C), тут.", say("Он (том 3) и она (том 4) тут."))
        assertEquals("Он, (O, рис. 3, (O, и рис. 4, C), дальше, C), тут.", say("Он (рис. 3 (и рис. 4) дальше) тут."))
        assertEquals("Он, (O, см. https://ya.ru, C), тут.", say("Он (см. https://ya.ru) тут.")); assertEquals("Он, (O, к+от, C), тут.", say("Он (к+от) тут."))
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

    /** Решает сам текст, а не слова о кавычках внутри скобок. */
    @Test fun letterInQuotes() {
        val both = on.with("quote_note", true); val t = "Дом («А») тут."
        assertFalse(plan(t, both), "O" in plan(t, both)); assertEquals(listOf(5, 7), both.spokenSigns(t).map { it.at })
    }

    @Test fun kinds() {
        fun all(t: String) = BracketNote.apply(t, "O", "C", "([{<⟨〈")
        assertEquals("Голос: O, Получен уровень, C.", all("Голос: <Получен уровень>."))
        assertEquals("Голос: O, Получен уровень, C.", all("Голос: ⟨Получен уровень⟩."))
        assertEquals("Он O, сам не свой, C, ушёл.", all("Он {сам не свой} ушёл.").replace("Он, ", "Он "))
        for (t in listOf("Если a < b и слово > c, то да.", "Туда -> слово <- сюда.", "Текст <b>жирный</b> и <br/> тут.", "Почта <ivan@mail.ru> тут.", "Тут {pause:500} тихо.", "Номер {5} и {12}."))
            assertEquals(t, all(t))
        assertEquals("одни квадратные", "(мой брат) [O, твой брат, C]", BracketNote.apply("(мой брат) [твой брат]", "O", "C", "["))
        assertEquals("([", Rules().brackets); assertEquals("(<⟨〈", Rules().with("bracket_square", false).with("bracket_angle", true).brackets)
        // «меньше» рядом со словами не звучит
        assertFalse("меньше" in plan("Вот <мысль вслух> тут.", on.with("bracket_angle", true).with("symbol_names", true)))
    }
}
