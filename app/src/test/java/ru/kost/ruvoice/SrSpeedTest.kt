package ru.kost.ruvoice

import org.junit.Assert.*
import org.junit.Test

class SrSpeedTest {
    /** Чтец ×2, множитель ×1,5: вместе ×3, предел ×2,5 оставляет ×2,5. */
    @Test fun limitAfterMultiplying() {
        assertEquals(3f, SrSpeed.mix(2f, 1.5f, SrSpeed.NO_LIMIT), 0f)
        assertEquals(2.5f, SrSpeed.mix(2f, 1.5f, 2.5f), 0f)
        assertEquals("ниже предела он не заметен", 1.5f, SrSpeed.mix(1f, 1.5f, 2.5f), 0f)
        assertEquals("медленного чтеца предел не ускоряет", 0.5f, SrSpeed.mix(0.1f, 0.5f, 1f), 0f)
        assertEquals("битое значение", 0.5f, SrSpeed.mix(2f, 1f, 0f), 0f)
    }

    /** Без предела - прежняя формула бит в бит: от темпа зависит и ключ готовых фраз. */
    @Test fun noLimitIsOldFormula() {
        for (speech in 10..1200 step 7) for (m in 10..40) { val rate = m * 0.05f
            assertEquals((speech / 100f * rate).coerceIn(0.5f, 6f), SrSpeed.mix(speech / 100f, rate, SrSpeed.NO_LIMIT), 0f)
        }
    }

    @Test fun trialHasTerm() {
        val t = SrSpeed.Trial(1f, 2f, until = 1000L)
        assertTrue(t.on(999)); assertFalse(t.on(1000))
    }
}
