package ru.kost.ruvoice.text

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.kost.ruvoice.TestData

/** Места, где подготовка падала или портила смысл (разбор 24.12.2026). */
class OddTextTest {
    private val allowed = TestData.data().allowed
    private fun p(s: String) = Normalizer.prepare(s, allowed, Rules())
    private fun has(s: String, vararg parts: String) = p(s).let { r -> parts.forEach { assertTrue("$s -> $r", it in r) } }

    @Test fun letterAfterSection() {
        has("Схема показана на рис. 3.2а.", "три точка два", "а")
        for (s in listOf("табл. 5.1б", "п. 4.2а договора", "§ 12.4а", "рис. 1.5A", "СП 1.2B", "№ 12.5C", "пункт 7.1ж закона")) assertTrue(s, p(s).isNotBlank())
        assertEquals(p("рис. 3.2А"), p("рис. 3.2а"))
    }

    @Test fun moneyWithScale() {
        has("Сделка на $2,5 млрд.", "два с половиной миллиарда долларов")
        has("\$55 тыс.", "пятьдесят пять тысяч долларов")
        has("более \$5 млн", "более пяти миллионов долларов")
        has("5 млн \$", "пять миллионов долларов")
        has("Стоит 5 млн. \$ в год.", "пять миллионов долларов в год"); has("Это 3 млрд. €. Все.", "три миллиарда евро.", "все")
        has("сделка на 5 млрд \$.", "пять миллиардов долларов")
        has("£1,3 млрд", "миллиарда фунтов"); has("2,5 млрд €", "миллиарда евро"); has("5 млн ₽", "пять миллионов рублей")
        has("\$1–2 млрд", "два миллиарда долларов")
        has("\$3 миллиона", "три миллиона долларов")
        has("Это \$5 млн. Завтра больше.", "миллионов долларов.", "завтра")
        has("Дал \$100 миллионеру", "сто долларов миллионеру")
        has("\$5", "пять долларов"); has("1 \$ 99 центов", "один доллар")
    }

    @Test fun articlePart() {
        has("По ст. 105 ч. 2, 162 ч. 3 и 163 ч. 2 УК", "сто пять, часть вторая", "часть третья", "сто шестьдесят три, часть вторая")
        has("ст. 158 ч. 2 УК", "часть вторая"); has("т. 3 ч. 1", "часть")
        assertTrue("ст. 5 ч. 1", "часов" !in p("по ст. 5 ч. 1"))
        has("прошло 5 ч. 20 мин.", "пять часов")
        has("ст. 12.9 ч. 5 КоАП РФ", "часть пятая"); has("ст. 228.1 ч. 4 УК РФ", "часть четвёртая"); assertTrue("час " !in p("ст. 228.1 ч. 4 УК РФ"))
        for (s in listOf("предусмотрено статьёй 158 ч. 2 УК РФ", "статьей 158 ч. 2", "к статьям 5 ч. 2")) has(s, "часть вторая")
        has("В главе 3 ч. 2", "в главе третьей, часть вторая"); has("В п. 5 ч. 3", "часть третья"); assertTrue("пятая" !in p("В п. 5 ч. 3"))
        for (s in listOf("Рейс Москва - Томск 4 ч. 30", "Главное 2 ч. 15", "Прибыл в пункт 5 ч. 15 м.")) assertTrue(p(s), "часть" !in p(s))
        has("через 5 ч. дождь", "часов")
    }

    @Test fun pronounAndThatIs() {
        has("Я был им. И это клеймо осталось на мне.", "был им.")
        has("дойти до Последнего (т.е. Балтийского) моря", "то есть балтийского")
        has("парк им. А. Горького", "имени"); has("завод им. Кирова.", "имени кирова")
    }

    @Test fun leftovers() {
        has("для г-на Иванова и г-жи Петровой", "господина иванова", "госпожи петровой"); has("с г-ном Орловым о г-же К.", "господином", "госпоже")
        has("Музей на ул. им. Ленина закрыт.", "на улице имени ленина")
        has("С тридцатых годов XIX в. резкий скачок", "годов девятнадцатого века"); has("в течение всего XIX в.", "всего девятнадцатого века")
        has("в 90-х гг. XX в. это было модно", "двадцатого века"); has("Наступил XIX век, и всё", "девятнадцатый век")
        has("С 9 до 18 ч., обед", "до восемнадцати часов, обед"); has("Зарплата 50 т.р. в мес.", "пятьдесят тысяч рублей в месяц")
        has("Таймс из Н.-Й. пишет", "нью-йорк"); has("купцы Вахтер и К° торговали", "и компания торговали"); has("555-35-35, доб. 12", "добавочный двенадцать")
    }

    @Test fun anyDigits() {
        assertEquals("один два, три четыре", Normalizer.spellDigits("１２３４"))
        assertEquals("четыре пять, шесть семь", Normalizer.spellDigits("٤٥٦٧"))
    }

    @Test fun belTimes() {
        val r = BelNumbers.times("12:45:30 і 10:10")
        assertTrue(r, "секунд" in r && ":" !in r)
    }

    @Test fun ssmlValues() {
        assertEquals(1.1f, Ssml.rateValue("+10%"), 1e-4f); assertEquals(0.9f, Ssml.rateValue("-10%"), 1e-4f)
        assertEquals(1.2f, Ssml.rateValue("120%"), 1e-4f); assertEquals(1f, Ssml.rateValue("быстро%"), 0f); assertEquals(1f, Ssml.rateValue("-200%"), 0f)
        fun pause(t: String) = Ssml.parse("<speak>а<break time=\"$t\"/></speak>").single().breakMs
        assertEquals(500, pause("500.0ms")); assertEquals(1500, pause("1,5s")); assertEquals(0, pause("0.5")); assertEquals(150, pause(""))
        assertTrue(Ssml.parse("<speak>а &#1114112; б</speak>").isNotEmpty())
    }
}
