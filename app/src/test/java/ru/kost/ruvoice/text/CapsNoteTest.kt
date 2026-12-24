package ru.kost.ruvoice.text

import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import ru.kost.ruvoice.Pipeline
import ru.kost.ruvoice.TestData
import java.io.File

/** Правило caps_note: слова, выделенные заглавными, с пояснением (просьба с 4pda, 24.12.2026). */
class CapsNoteTest {
    private val d = TestData.data()
    @Before fun morph() { Normalizer.morph = Morph.open(File(TestData.root(), "app/src/main/assets/morph.bin")) }
    private val on = Rules(caps = "N").with("caps_note", true)
    private fun plan(t: String, rules: Rules = on, r: Replacements = Replacements.parse(emptyList())) = Pipeline.plan(t, d, 0, 0, r, rules).joinToString(" ") { it.text }
    private fun same(vararg t: String) { for (x in t) assertEquals(plan(x, Rules()), plan(x)) }

    @Test fun wordAndPhrase() {
        assertEquals("Это был ОН, N, а не я.", plan("Это был ОН, а не я."))
        assertEquals("Я НЕ, N, хочу.", plan("Я НЕ хочу."))
        assertEquals("Это был ОН, N", plan("Это был ОН"))
        assertEquals("Он ЗНАЛ, ЧТО ДЕЛАТЬ, N, и ушёл.", plan("Он ЗНАЛ, ЧТО ДЕЛАТЬ, и ушёл."))
        assertEquals("Он видел ЧТО-ТО, N — и молчал.", plan("Он видел ЧТО-ТО — и молчал."))
        assertEquals("Висела табличка «НЕ ВХОДИТЬ», N, над дверью.", plan("Висела табличка «НЕ ВХОДИТЬ» над дверью."))
        assertEquals("Там НЕТ, N, света и НЕТ, N, воды.", plan("Там НЕТ света и НЕТ воды."))
    }
    /** Крик и вопрос не теряют своего знака: пояснение отдельной фразой, а внутри реплики - перед знаком. */
    @Test fun shoutKeepsSign() {
        assertEquals("Он крикнул: СТОЙ! N.", plan("Он крикнул: СТОЙ!"))
        assertEquals("Куда ТЫ? N. Он молчал.", plan("Куда ТЫ? Он молчал."))
        assertEquals("— СТОЙ, N! — крикнул он.", plan("— СТОЙ! — крикнул он."))
        assertEquals("— СТОЙ! НЕ ХОДИ ТУДА! N.", plan("— СТОЙ! НЕ ХОДИ ТУДА!"))
    }
    @Test fun notEmphasis() {
        same("Он жил в США и СССР.", "Войска НАТО и ООН.", "ФСБ и МВД молчат.", "Попал в СИЗО.", "Поехал на УАЗе и КАМАЗе.",   // сокращения
            "Глава XIV и век XX.", "В ХХ веке.", "Людовик ХIV умер.",
            "ГЛАВА ПЕРВАЯ", "ЧАСТЬ 2. НОЧЬ", "Глава 9. ЗАСАДА", "Глава седьмая. ПЕВЦЫ НА ДЕРЕВЬЯХ", "Майкл КРАЙТОН",   // заголовки
            "ГАМЛЕТ. Быть или не быть.", "ВРАЧ: Садитесь.", "ГАМЛЕТ (в сторону). Молчу.",   // пьеса
            "Я пошёл домой.", "А. С. Пушкин", "Он сказал OK и STOP.", "Адрес ПОЧТА@ya.ru и файл ОТЧЁТ_1.")
    }
    /** Замены регистр не хранят, а пояснение остаётся; ударение в слове ему не мешает. */
    @Test fun withReplacements() {
        assertEquals("Пришёл м+астер, N, поздно.", plan("Пришёл МАСТЕР поздно.", r = Replacements.parse(listOf("~МАСТЕР = м+астер"))))
        assertEquals("Это З+АМОК, N, а не зам+ок.", plan("Это З+АМОК, а не зам+ок."))
    }
    private val part = Rules().with("caps_part", true)
    @Test fun partOfWord() {
        assertEquals("Это приРОДа, написано род заглавными буквами.", plan("Это приРОДа.", part))
        assertEquals("Его поРОДа, написано род заглавными буквами, и РОДдом, написано род заглавными буквами, рядом.", plan("Его поРОДа и РОДдом рядом.", part))
        assertEquals("Наш соРОДич, написано род заглавными буквами — тут.", plan("Наш соРОДич — тут.", part))
        assertEquals("Какая приРОДа! Написано род заглавными буквами.", plan("Какая приРОДа!", part))
        assertEquals("Его коРова, написано +ээр заглавной буквой, тут.", plan("Его коРова тут.", part))
        assertEquals("Это ОН-то, написано он заглавными буквами, пришёл.", plan("Это ОН-то пришёл.", part))
        assertEquals("Это приРОДа, буквы род.", plan("Это приРОДа.", Rules(capsPart = "буквы").with("caps_part", true)))
        assertEquals("Не поНИмаю, написано ни заглавными буквами, вас.", plan("Не поНИмаю вас.", part))
        assertEquals("Не богоТВОРи, написано твор заглавными буквами, его.", plan("Не богоТВОРи его.", part))
        // обе галочки вместе
        assertEquals("НЕ, N, приРОДа, написано род заглавными буквами.", plan("НЕ приРОДа.", on.with("caps_part", true)))
    }
    @Test fun partSilent() {
        for (t in listOf("Больной СПИДа и ЖЭКов.", "Едут КамАЗы и МиГи.", "Он ГАИшник и ОМОНовец.", "Доктор МакКой и ИнтерГпол.", "За бОльшую часть.", "Летят вОроны.",
            "Природа и Москва.", "Это ОН, а не я.", "Смотрел ТВ-шоу.", "Мощность 5 кВт и 3 МГц.", "Адрес ПОчта@ya.ru.")) assertEquals(plan(t, Rules()), plan(t, part))
        assertEquals("Это приРОДа.", plan("Это приРОДа.")); assertEquals("Это приРОДа.", plan("Это приРОДа.", part.screenReader()))
    }
    @Test fun offByDefaultAndNotForReader() {
        for (r in listOf(Rules(), on.screenReader())) assertEquals("Это ОН, а не я.", plan("Это ОН, а не я.", r))
        assertEquals("написано заглавными буквами", Rules().caps); assertEquals("N", on.with("homo", false).caps)
        val be = Pipeline.plan("Это ОН, а не я.", d, 0, 0, rules = on, layer = BeLayer); assertEquals("Это ОН, а не я.", be.single().text)
    }
}
