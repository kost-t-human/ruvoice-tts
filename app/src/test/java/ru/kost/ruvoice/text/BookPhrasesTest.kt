package ru.kost.ruvoice.text

import org.junit.Assert.assertEquals
import org.junit.Test
import ru.kost.ruvoice.TestData

/** Фразы из книг, прочитанные неверно (на слух 26.09.2026), полным prepare(). */
class BookPhrasesTest {
    private val allowed = TestData.data().allowed
    private fun p(s: String) = Normalizer.prepare(s, allowed)

    @Test fun dimensions() {
        assertEquals("площадь участка составляет пять на десять метров, пять на десять, а объем – тридцать кубических метров",
            p("Площадь участка составляет 5х10 м (5 на 10), а объем — 30 м³"))
        assertEquals("три на четыре на пять", p("3x4x5"))
        assertEquals("два умножить на три", p("2×3"))
        for (t in listOf("100*200*300 мм", "100 × 200 × 300 мм")) assertEquals("сто на двести на триста миллиметров", p(t))
        // пробел только с одной стороны звёздочки
        assertEquals("сто на двести на триста миллиметров", p(Marks.parse("100 *200* 300 мм").text)); assertEquals("сто на две тысячи миллиметров", p(Marks.parse("100 *2000 мм").text))
        assertEquals("два умножить на три умножить на четыре равно двадцать четыре", p("2*3*4=24"))
    }

    /** Ревью 24.12.2026: правила срабатывали там, где не должны. */
    @Test fun rulesHoldBack() {
        fun has(text: String, vararg want: String) = p(text).let { got -> for (w in want) assertEquals("$text -> $got", true, w in got) }
        fun no(text: String, vararg bad: String) = p(text).let { got -> for (w in bad) assertEquals("$text -> $got", false, w in got) }
        no("А я ж и говорю", "жэ"); no("А я б в кино", "бэ", "вэ")
        has("Экран 1920 x 1080", "на одну тысячу восемьдесят")
        no("Выпил 50 гр. С утра ничего не ел", "цельси"); has("Было 50 гр. С", "цельси")
        no("Разъем DVI", "пятьсот"); no("Это 1 р. 92к.", "тысяч")
        for (t in listOf("5р 20к", "5 руб. 20к", "3р.50к")) no(t, "тысяч")
        has("гонорар 50к", "пятьдесят тысяч"); has("набор 20к", "двадцать тысяч"); has("доллар 20к", "двадцать тысяч")
    }

    @Test fun initialsNotTakimObrazom() {
        assertEquals("это таким образом решено.", p("Это т. о. решено."))
        assertEquals("таким образом, всё.", p("Т. о., всё."))
        assertEquals(false, p("Артемьев Т. О. пришёл.").contains("таким"))
        assertEquals(false, p("Т.О. Артемьев").contains("таким"))
        assertEquals("артемьев тэ е пришёл.", p("Артемьев Т. Е. пришёл."))
        assertEquals("иванов тэ ка пришёл.", p("Иванов Т.К. пришёл."))
        assertEquals("петров тэ энн сказал.", p("Петров Т. Н. сказал."))
        assertEquals("энн э бауман", p("Н. Э. Бауман"))
        assertEquals("петров и тэ дэ смирнов", p("Петров и Т. Д. Смирнов"))
        assertEquals("и так далее. и тому подобное, всё", p("И т. д. И т. п., всё"))
        assertEquals("то есть всё.", p("Т. е. всё."))
        assertEquals("так как поздно.", p("Т.к. поздно."))
        assertEquals("так называемый друг.", p("Т. н. друг."))
        assertEquals("в пятом веке нашей эры", p("в V в. н. э."))
        assertEquals("четвёртый век до нашей эры", p("IV в. до Н. Э."))
    }

    @Test fun telOnlyBeforeNumber() {
        assertEquals("лежало множество тел.", p("лежало множество тел."))
        assertEquals(true, p("Звоните по тел. 8 012 345-67-89").startsWith("звоните по телефон "))
        assertEquals(true, p("тел.: +7 012 345 67 89").startsWith("телефон"))
    }

    @Test fun ellipsisGluedToWord() {
        assertEquals("ну… ладно.", p("Ну…ладно."))
        assertEquals("ну… ладно.", p("Ну...ладно."))
    }
}
