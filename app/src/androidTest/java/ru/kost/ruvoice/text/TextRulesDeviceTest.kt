package ru.kost.ruvoice.text

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Test

/** Правила текста на движке регулярок Android (ICU): он строже к lookbehind, чем JVM, и падает при загрузке объекта. */
class TextRulesDeviceTest {
    private val cyr = "абвгдеёжзийклмнопрстуфхцчшщъыьэюяіїєґў .,!?-–—:;«»()'\"\u0301+"
    private fun check(layer: TextLayer, vararg pairs: Pair<String, String>) =
        pairs.forEach { (t, want) -> assertEquals(t, want, layer.prepare(t, cyr, Rules())) }

    @Test fun rulesLoadAndRead() {
        if (Normalizer.morph == null) Normalizer.morph = Morph.open(InstrumentationRegistry.getInstrumentation().targetContext)
        check(Layers.RU, "группа а" to "группа +а", "Отдел Р закрыт" to "отдел ээр закрыт", "Команда-X победила" to "команда икс победила",
            "Группа, а потом команда" to "группа, а потом команда", "группа с гитарой" to "группа с гитарой", "М?" to "м?", "Господин Н приехал" to "господин энн приехал",
            "Код для входа в «Госуслуги»: 482913" to "код для входа в «госуслуги»: четыре восемь два, девять один три",
            "в 5 классе" to "в пятом классе", "прочёл 2 главы" to "прочёл две главы", "В 6 еду на работу" to "в шесть еду на работу", "в ночь с 3 на 4 января" to "в ночь с третьего на четвёртое января", "д. 5 Г, кв. 7" to "д. пять г+э, квартира семь",
            "Экзамен 15.6 в 9 утра" to "экзамен пятнадцатого июня в девять утра", "Торговый центр 9.00-18.00" to "торговый центр девять ноль ноль-восемнадцать ноль ноль")
        check(Layers.RU, "5² = 25, а 100 × 2^уровень и x = (a + b)/2." to "пять в квадрате равно двадцать пять, а сто умножить на два в степени уровень и икс равно, а плюс бэ, разделить на два.", "Бросок 2d6 дает 8!/(4!3!)." to "бросок два дэ шесть дает восемь факториал разделить на четыре факториал три факториал.")
        check(UkLayer, "Акумулятор 12 В класичний" to "акумулятор дванадцять вольтів класичний")
        check(BeLayer, "Норма 4.00-9.00" to "норма чатыры цэлыя нуль сотых-дзевяць цэлых нуль сотых")
        assertEquals("Масштаб 1:10", Clock.apply("Масштаб 1:10"))
        assertEquals("двадцать часов пятнадцать минут", Clock.apply("20:15"))
    }
}
