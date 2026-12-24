package ru.kost.ruvoice.reader

import org.junit.Assert.assertEquals
import org.junit.Test

class HyphensTest {
    private fun rules(lang: String, vararg has: String) = Hyphens.rules(lang) { it in has }

    @Test fun ownRulesFirst() {
        assertEquals("ru", rules("ru", "ru", "mn-cyrl"))
        assertEquals("mn", rules("ru", "mn-cyrl", "bg"))
        assertEquals("mn", rules("uk", "mn-cyrl"))
        assertEquals(null, rules("ru", "en-us"))   // Android 6
        assertEquals("en", rules("en"))            // там файл зовется иначе, система найдет его сама
    }
}
