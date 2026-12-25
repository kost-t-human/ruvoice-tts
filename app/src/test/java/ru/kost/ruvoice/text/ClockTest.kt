package ru.kost.ruvoice.text

import org.junit.Assert.assertEquals
import org.junit.Test
import ru.kost.ruvoice.Pipeline
import ru.kost.ruvoice.TestData

/** Часы на экране (жалоба 24.12.2026): Google говорит "20 часов 15 минут", наш говорил "20 15" при любых правилах. */
class ClockTest {
    private val d = TestData.data()
    private fun say(t: String, r: Rules) = Pipeline.plan(if (r.on(Rules.SCREEN_READER) && r.on("sr_time")) Clock.apply(t) else t, d, 0, 0, rules = r).joinToString(" ") { RuLayer.prepare(it.text, d.allowed, r) }
    private val reader = Rules().screenReader()

    @Test fun clockForScreenReader() {
        for (t in listOf("20:15", "20 : 15", "20∶15", "\u200e20:15")) assertEquals(t, "двадцать часов пятнадцать минут", say(t, reader))
        assertEquals("девять часов семь минут, часы", say("09:07, Часы", reader))
        assertEquals("двадцать часов", say("20:00", reader))
        assertEquals("ноль часов тридцать минут", say("00:30", reader))
        assertEquals("сегодня двадцать один час две минуты", say("Сегодня 21:02", reader))
        assertEquals("до двадцати часов пятнадцати минут", say("до 20 : 15", reader))
        assertEquals("двадцать часов пятнадцать минут чт, двадцать четвёртое декабря.", say("20:15\nЧт, 24 дек.", reader))
    }

    @Test fun clockBeforeSum() = assertEquals("списание десять часов двадцать минут двести рублей", say("Списание 10:20 200 ₽", reader))

    @Test fun notClock() {
        for (t in listOf("0:42 / 3:15", "0:42", "1:20:15", "25:15", "счёт 2:1", "20:15–21:00", "12:345", "Масштаб 1:10", "Масштаб 1:25 000", "Коэффициент 1:15", "Счет 15:20", "Соотношение сторон 16:10", "Иоанна 3:16"))
            assertEquals(t, say(t, reader.with("sr_time", false)), say(t, reader))
    }

    /** Книгам и при выключенном правиле - как раньше; поле ввода - как написано. */
    @Test fun othersAsBefore() {
        assertEquals("двадцать пятнадцать", say("20:15", Rules()))
        assertEquals("двадцать пятнадцать", say("20:15", Rules().with("sr_time", false).screenReader()))
        assertEquals("двадцать пятнадцать", say("20:15", reader.editField()))
    }
}
