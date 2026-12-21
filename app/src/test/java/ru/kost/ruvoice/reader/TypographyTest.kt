package ru.kost.ruvoice.reader

import org.junit.Assert.assertEquals
import org.junit.Test

class TypographyTest {
    private fun n(s: String) = ParaStyles.nbsp(s).replace('\u00A0', '_')

    @Test fun afterOneLetterWords() {
        assertEquals("Шел в_лес и_к_дому", n("Шел в лес и к дому"))
        assertEquals("В_лесу я_и_ты, а_там у_реки о_нем с_ним", n("В лесу я и ты, а там у реки о нем с ним"))
        assertEquals("Ива в", n("Ива в"))
        assertEquals("вода ив (а) б", n("вода ив (а) б"))
    }

    @Test fun beforeDashMidSentence() {
        assertEquals("Это_— тест", n("Это — тест"))
        assertEquals("— Привет,_— сказал он", n("— Привет, — сказал он"))
        assertEquals("Москва_– Питер", n("Москва – Питер"))
    }

    @Test fun justifiedOnlyBeforeDash() {
        assertEquals("Шел в лес_— и к дому", ParaStyles.nbsp("Шел в лес — и к дому", oneLetter = false).replace('\u00A0', '_'))
    }

    @Test fun sameLength() {
        val s = "— А вот и я, — сказал он. В лесу у реки к ночи стало тихо — и темно."
        assertEquals(s.length, ParaStyles.nbsp(s).length)
        assertEquals(s, ParaStyles.nbsp(s).replace('\u00A0', ' '))
    }
}
