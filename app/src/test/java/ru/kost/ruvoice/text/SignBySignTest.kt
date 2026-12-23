package ru.kost.ruvoice.text

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.kost.ruvoice.TestData
import ru.kost.ruvoice.player.PlayerRules

class SignBySignTest {
    /** Без знаков ударения. */
    private fun say(w: String, layer: TextLayer = RuLayer) = SignBySign.say(w, layer).replace("+", "")

    @Test fun everySignByName() {
        assertEquals("а заглавная, ноль, дефис, ноль, один", say("А0-01"))
        assertEquals("ээкс, подчёркивание, один, точка, пии.", say("x_1.p"))
        assertEquals("другое начертание знака, мягкий перенос и ударение", "дээ, апостроф, аа, дефис, бээ, ноль", say("д\u2019а\u0301\u2011\u00ADб0"))
        assertEquals("неизвестный знак", say("漢")); assertEquals("эмодзи - один знак", "неизвестный знак", say("😀"))
        assertEquals("длинное тире", say("—"))
    }

    /** Имена полные: "эн", а не "н" - гласная удвоена, иначе в перечне ее не слышно. */
    @Test fun namesInFull() {
        assertEquals("каа, ээнн, ии, гээ, аа.", say("книга"))
        assertEquals("ээнн заглавная, ээл, ээмм, ээр, ээс, ээф, и краткое, мягкий знак, вэ.", say("Нлмрсфйьв"))
    }

    /** Алфавит назван, только когда похожие буквы разных алфавитов встретились в одном слове. */
    @Test fun alphabetsInMixedWord() {
        assertEquals("русская а заглавная, латинская ээй заглавная", say("А" + "A"))
        for (w in listOf("А0-01", "A0-01", "Москва", "Moscow", "Wi-Fi-узел")) assertFalse(w, "русская" in say(w) || "латинская" in say(w))
        assertTrue("одна чужая буква в русском слове", "латинская оуу" in say("мoре")); assertEquals(3, Regex("русская").findAll(say("мoре")).count())
        assertTrue("латинська" in say("мiст", UkLayer)); assertFalse("в русском і нет", "латинская" in say("дiг", RuLayer))
    }

    @Test fun wordAsWritten() {
        fun word(t: String, at: Int) = SignBySign.at(t, at)?.let { t.substring(it) }
        val t = "Прибор «А0-01», (см. f(x)) и [7]: \"C++\"\u00A0— т. е. 5%..."
        assertEquals("А0-01", word(t, t.indexOf("0-"))); assertEquals("f(x)", word(t, t.indexOf("x")))
        assertEquals(listOf("Прибор", "А0-01", "см", "f(x)", "и", "7", "C++", "—", "т", "е", "5%"), SignBySign.all(t).map { t.substring(it) })
        assertEquals("конец слова тоже оно", "Прибор", word(t, 6)); assertNull(word("а  б", 2))
    }

    /** Имена знаков доходят до модели словами, цифр и знаков в них нет; числа пробы на слух - тоже. */
    @Test fun survivesNormalizer() {
        for (w in listOf("А0-01", "мoре", "ЫвБ-7", "f(x)", "C++")) {
            val s = SignBySign.say(w, RuLayer); val out = Normalizer.prepare(s, TestData.data().allowed)
            assertEquals(w, s.replace("+", "").split(", ").size, out.replace("+", "").split(",").size)
            assertFalse(out, out.any(Char::isDigit))
        }
        val said = PlayerRules.LEAD_NUMBERS.map { Normalizer.prepare("$it", TestData.data().allowed).replace("+", "").trim(' ', '.').lowercase() }
        assertEquals(listOf("два", "три", "пять", "шесть", "семь", "девять", "десять", "двадцать", "тридцать", "сорок"), said)
    }
}
