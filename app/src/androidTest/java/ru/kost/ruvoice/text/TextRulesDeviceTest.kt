package ru.kost.ruvoice.text

import org.junit.Assert.assertEquals
import org.junit.Test

/** Правила текста на движке регулярок Android (ICU): он строже к lookbehind, чем JVM, и падает при загрузке объекта. */
class TextRulesDeviceTest {
    private val cyr = "абвгдеёжзийклмнопрстуфхцчшщъыьэюяіїєґў .,!?-–—:;«»()'\"\u0301+"
    private fun check(layer: TextLayer, vararg pairs: Pair<String, String>) =
        pairs.forEach { (t, want) -> assertEquals(t, want, layer.prepare(t, cyr, Rules())) }

    @Test fun rulesLoadAndRead() {
        check(Layers.RU, "группа а" to "группа +а", "Отдел Р закрыт" to "отдел ээр закрыт", "Команда-X победила" to "команда икс победила",
            "Группа, а потом команда" to "группа, а потом команда", "группа с гитарой" to "группа с гитарой", "М?" to "м?", "Господин Н приехал" to "господин энн приехал",
            "Код для входа в «Госуслуги»: 482913" to "код для входа в «госуслуги»: четыре восемь два, девять один три",
            "Экзамен 15.6 в 9 утра" to "экзамен пятнадцатого июня в девять утра", "Торговый центр 9.00-18.00" to "торговый центр девять ноль ноль-восемнадцать ноль ноль")
        check(UkLayer, "Акумулятор 12 В класичний" to "акумулятор дванадцять вольтів класичний")
        check(BeLayer, "Норма 4.00-9.00" to "норма чатыры цэлыя нуль сотых-дзевяць цэлых нуль сотых")
        assertEquals("Масштаб 1:10", Clock.apply("Масштаб 1:10"))
        assertEquals("двадцать часов пятнадцать минут", Clock.apply("20:15"))
    }
}
