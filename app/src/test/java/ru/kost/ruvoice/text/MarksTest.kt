package ru.kost.ruvoice.text

import org.junit.Assert.*
import org.junit.Test
import ru.kost.ruvoice.TestData

class MarksTest {
    private val d = TestData.data()

    @Test fun parseStripsMarkersAndKeepsWords() {
        val p = Marks.parse("Он *не* пришёл {prosody:150:110}в 5 часов{prosody}, увы.")
        assertEquals("Он не пришёл в 5 часов, увы.", p.text)
        assertEquals(listOf("он", "не", "пришел", "в", "5", "часов", "увы"), p.words.map { it.first })
        assertEquals(Marks.Mark(focus = 3), p.words[1].second)
        assertEquals(Marks.Mark(rate = 1.5f, pitch = 1.1f), p.words[3].second)
        assertEquals(Marks.Mark(rate = 1.5f, pitch = 1.1f), p.words[5].second)
        assertEquals(Marks.NONE, p.words[6].second)
    }

    @Test fun loneAndTripleStarsAreNotFocus() {
        val p = Marks.parse("сноска* и *** конец")
        assertEquals("сноска* и *** конец", p.text)
        assertTrue(p.words.all { it.second == Marks.NONE })
    }

    @Test fun timesSignIsNotFocus() {
        for (t in listOf("100*200*300 мм", "100 *200* 300 мм", "60*60*40 см", "2*3*4=24", "5*3 и 2*4", "наберите *100*1#")) assertEquals(t, Marks.parse(t).text)
        assertEquals("это важно знать, (он) и важно!", Marks.parse("это *важно* знать, (*он*) и *важно*!").text)
        assertEquals("взял 5 яблок, а не 7 груш, в 5 14 раз", Marks.parse("взял 5 *яблок*, а не *7* груш, в 5 *14* раз").text)
        // звёздочка вплотную к цифре осталась бы в тексте
        for (t in listOf("5км!", "Ура2!")) assertEquals(t, Marks.parse(Marks.exclaim(t)).text)
        assertEquals(3, Marks.parse(Marks.exclaim("Эй, вы!")).words[1].second.focus)
    }

    @Test fun alignFollowsNormalizedWords() {
        // «5» стало «пять» — не совпало, берёт пометку слова, на котором стоит указатель («5»)
        val p = Marks.parse("в {prosody:150:100}5 *часов*{prosody} утра")
        val accented = "в п+ять час+ов утр+а"
        val seq = d.sequence(accented)
        val a = Marks.align(p.words, accented, seq.size, d.sym)
        val t = Marks.tokens(accented, d.sym)
        assertEquals(4, t.size)
        assertEquals(1.0f, a.rates[t[0].seqStart], 0f)
        assertEquals(1.5f, a.rates[t[1].seqStart], 0f)
        assertEquals(1.5f, a.rates[t[2].seqEnd - 1], 0f)
        assertEquals(3L, a.focus[t[2].seqStart]); assertEquals(0L, a.focus[t[1].seqStart])
        assertEquals(1.0f, a.rates[t[3].seqStart], 0f)
        assertEquals(1.0f, a.rates[seq.size - 1], 0f) // eos
    }

    @Test fun focusLevelAndOff() {
        assertEquals(1, Marks.parse("*а* б", 1).words[0].second.focus)
        assertEquals(Marks.NONE, Marks.parse("*а* б", 0).words[0].second)
        assertEquals("а б", Marks.parse("*а* б", 0).text)
    }

    @Test fun inlinePauseBecomesCommaWithDuration() {
        val p = Marks.parse("он ушёл{pause:300}и всё")
        assertEquals("он ушёл, и всё", p.text)
        assertEquals(300, p.words[1].second.pauseMs)
        // знак уже есть — новый не ставится, паузы складываются
        val q = Marks.parse("стой, {pause:200} {pause:100} иди")
        assertEquals("стой, иди", q.text)
        assertEquals(300, q.words[0].second.pauseMs)
        // в начале текста паузе не на чем жить
        assertEquals("иди", Marks.parse("{pause:200}иди").text)
    }

    @Test fun alignPutsPauseOnPunctuationOfRewrittenWord() {
        // «5» стало «пять», знак остался — пауза уходит на него, ровно один раз
        val p = Marks.parse("ждал 5{pause:500}минут")
        val accented = "жд+ал п+ять, мин+ут"
        val seq = d.sequence(accented)
        val a = Marks.align(p.words, accented, seq.size, d.sym)
        val comma = seq.indexOfFirst { it.toInt() == d.symbolToId.getValue(',') }
        assertEquals(mapOf(comma.toLong() to Marks.frames(500)), a.symbDurs)
        assertEquals(50L, Marks.frames(500))
    }

    @Test fun blankKeepsOffsets() {
        val src = "пять{pause:600}минут {prosody:80:90}и"
        assertEquals("пять           минут                и", Marks.blank(src))
    }

    @Test fun tokensSkipSymbolsOutsideAlphabet() {
        // «x» не в алфавите — индексы seq его не считают
        val t = Marks.tokens("а x б", d.sym)
        assertEquals(listOf(1, 3, 4), t.map { it.seqStart })
        assertEquals(3, t[1].seqEnd); assertEquals(5, t[2].seqEnd)
    }

    @Test fun matcherLooksAheadWithinWindow() {
        val m = Marks.Matcher(listOf("а", "б", "в", "г"))
        assertEquals(2, m.next("в")); assertEquals(3, m.pos)
        assertEquals(-1, m.next("а")); assertEquals(-1, m.next(""))
        assertEquals(3, m.next("г"))
    }

    /** Слова, которые добавили мы, место в тексте вперед не уводят. */
    @Test fun ownWordsOnlyInPlace() {
        val m = Marks.Matcher(listOf("дверь", "очень", "тугая", "открывается", "и"), ours = setOf("скобка", "открывается"))
        assertEquals(listOf(0, -1, -1, 1, 2, 3, 4), listOf("дверь", "скобка", "открывается", "очень", "тугая", "открывается", "и").map(m::next))
    }

    @Test fun shortExclamationFocusesLastWord() {
        assertEquals("Эй, *вы*!", Marks.exclaim("Эй, вы!"))
        assertEquals("*Бам*!", Marks.exclaim("Бам!"))
        assertEquals("— Ах *ты*!»", Marks.exclaim("— Ах ты!»"))
        assertEquals("Ну и что!", Marks.exclaim("Ну и что!"))
        assertEquals("Ты где?!", Marks.exclaim("Ты где?!"))
        assertEquals("*Бам*!", Marks.exclaim("*Бам*!"))
        assertEquals("Бам.", Marks.exclaim("Бам."))
        assertEquals("Конечно, Андрей!", Marks.exclaim("Конечно, Андрей!"))
        assertEquals("— *Андрей*!", Marks.exclaim("— Андрей!"))
        val p = Marks.parse(Marks.exclaim("Эй, вы!"))
        assertEquals(listOf(0, 3), p.words.map { it.second.focus })
    }

    @Test fun verblessQuestionFocusesLastWord() {
        assertEquals("Вы барон *Гордеев*?", Marks.question("Вы барон Гордеев?", null))
        assertEquals("— Барон Андрей Николаевич *Гордеев*?»", Marks.question("— Барон Андрей Николаевич Гордеев?»", null))
        assertEquals("Это *правда*?", Marks.question("Это правда?", null))
        assertEquals("Вы *уверены*?", Marks.question("Вы уверены?", null))
        // с глаголом (и в начале, с заглавной) — как есть; своё логическое ударение не трогаем
        assertEquals("Ты пилила доску?", Marks.question("Ты пилила доску?", null))
        assertEquals("Придёшь завтра?", Marks.question("Придёшь завтра?", null))
        assertEquals("Вы *барон* Гордеев?", Marks.question("Вы *барон* Гордеев?", null))
    }

    /** Что подсвечено, пока звучат слова [said]. */
    private fun follow(text: String, said: String, rules: Rules = Rules().with("quote_note", true).with("bracket_note", true)): List<String?> {
        val words = Regex("\\S+").findAll(text).map { Triple(Marks.key(it.value), it.range.first, it.range.last + 1) }.toList()
        val f = Marks.Follow(words, rules.spokenSigns(text), setOf("кавычки", "открываются", "закрываются", "скобка", "открывается", "закрывается"))
        return said.split(' ').map { f.next(it)?.let(text::substring) }
    }

    @Test fun signsAreFollowed() {
        assertEquals(listOf("роман", "«", null, "«Дом", "5».", "»", null, "Он"), follow("роман «Дом 5». Он", "роман кавычки открываются дом 5 кавычки закрываются он"))
        assertEquals("число словом", listOf("«", null, "«Дом", null, "»", null, "Он"), follow("«Дом 5» Он", "кавычки открываются дом пять кавычки закрываются он"))
        assertEquals("слово самой книги", listOf("(", null, "(скобка", "тут)", ")", null), follow("(скобка тут)", "скобка открывается скобка тут скобка закрывается"))
        assertEquals("выключено", listOf("роман", null, null, "«Дом»"), follow("роман «Дом»", "роман кавычки открываются дом", Rules()))
        assertEquals("о первой промолчали", listOf("«Раз»", "«", null, "«Два»"), follow("«Раз» и «Два»", "раз кавычки открываются два").let { listOf(it[0]) + follow("и «Два»", "кавычки открываются два") })
    }

    /** Перенос строки внутри абзаца пару не рвет. */
    @Test fun signsOverSoftBreak() {
        val r = Rules().with("bracket_note", true)
        assertEquals(listOf(0, 9, 13, 23), r.spokenSigns("(мой\nбрат) и (твой брат)").map { it.at }); assertEquals(listOf(10, 20), r.with("soft_break", false).spokenSigns("(мой\nбрат (твой брат)").map { it.at })
    }

    @Test fun followGoesBack() {
        val text = "«Дом»"; val f = Marks.Follow(listOf(Triple("дом", 0, 5)), Rules().with("quote_note", true).spokenSigns(text), emptySet())
        val back = f.save(); assertEquals(0..0, f.next("кавычки")); assertEquals(0..4, f.next("дом")); back(); assertEquals(0..0, f.next("кавычки"))
    }
}
