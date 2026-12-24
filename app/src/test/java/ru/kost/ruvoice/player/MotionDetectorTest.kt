package ru.kost.ruvoice.player

import org.junit.Assert.*
import org.junit.Test

class MotionDetectorTest {
    @Test fun detects() {
        assertTrue(MotionDetector.isMotion(floatArrayOf(0f, 0f, 9.8f), floatArrayOf(0f, 0.8f, 9.8f), 0.75f))
        assertFalse(MotionDetector.isMotion(floatArrayOf(0f, 0f, 9.8f), floatArrayOf(0f, 0.5f, 9.8f), 0.75f))
        assertTrue(MotionDetector.isMotion(floatArrayOf(0f, 0f, 9.8f), floatArrayOf(-0.9f, 0f, 9.8f), 0.75f))
    }

    @Test fun windowNeedsSustainedShake() {
        val w = MotionDetector.Window(0.75f)
        // 4 события за 300 мс, 3 из них выше порога (75 %)
        val m = floatArrayOf(1f, 1f, 0.1f, 1f, 1f)
        val fired = m.indices.map { w.add(it * 100L, m[it]) }
        assertFalse(fired[2])
        assertTrue(fired[3])
    }

    @Test fun singleSpikeIgnoredInWindowMode() {
        val w = MotionDetector.Window(0.75f)
        assertFalse(w.add(0, 0.1f)); assertFalse(w.add(100, 2f)); assertFalse(w.add(200, 0.1f))
        assertFalse(w.add(300, 0.1f)); assertFalse(w.add(400, 0.1f))
    }

    @Test fun windowForgetsOldEvents() {
        val w = MotionDetector.Window(0.75f)
        w.add(0, 1f); w.add(100, 1f); w.add(200, 1f)
        assertFalse(w.add(2000, 1f)) // старые вне окна, в окне одно событие
    }

    @Test fun noRetriggerWithinCooldown() {
        val c = MotionCore(0.75f, window = false)
        assertFalse(c.feed(floatArrayOf(0f, 0f, 9.8f), 0))
        assertTrue(c.feed(floatArrayOf(0f, 2f, 9.8f), 100))
        assertFalse(c.feed(floatArrayOf(0f, 0f, 9.8f), 300)) // всплеск от вибрации
        assertFalse(c.feed(floatArrayOf(0f, 2f, 9.8f), 1000))
        assertTrue(c.feed(floatArrayOf(0f, 0f, 9.8f), 1700))
    }

    /** Сила движения -> ворочание, встряхивание или ничего. Слабый датчик меряет раз в 150 мс, как бы часто ни слали события. */
    @Test fun strengthTable() {
        fun of(force: Float): Pair<Boolean, Boolean> {
            val p = floatArrayOf(0f, 0f, 9.8f); val q = floatArrayOf(force, 0f, 9.8f)
            val stir = MotionCore(0.4f, window = false, gapMs = STIR_GAP_MS); val shake = MotionCore(2.5f, window = false)
            stir.feed(p, 0); shake.feed(p, 0)
            return stir.feed(q, 200) to shake.feed(q, 200)
        }
        assertEquals(false to false, of(0.3f)); assertEquals(true to false, of(0.5f)); assertEquals(true to false, of(2.4f)); assertEquals(true to true, of(3f))
        val fast = MotionCore(0.4f, window = false, gapMs = STIR_GAP_MS)   // поворот за 0,2 с при 50 событиях в секунду
        assertTrue((0..10).any { fast.feed(floatArrayOf(it * 0.1f, 0f, 9.8f), it * 20L) })
    }

    /** Экраном вниз: секунду неподвижно и только после экрана вверх; в дрожащей руке, на ребре и во второй раз подряд - нет. */
    @Test fun faceDownOnceAfterUp() {
        fun feed(f: FaceDown, from: Long, ms: Long, v: (Int) -> FloatArray) = (0..(ms / 200).toInt()).map { from + it * 200 }.filterIndexed { i, t -> f.feed(v(i), t) }
        val up = { _: Int -> floatArrayOf(0f, 2f, 9f) }; val down = { i: Int -> floatArrayOf(0.05f * (i % 2), 0f, -9.7f) }
        val f = FaceDown()
        assertEquals("включили уже лежащим", emptyList<Long>(), feed(f, 0, 3000, down))
        feed(f, 4000, 400, up)
        assertEquals("меньше секунды", emptyList<Long>(), feed(f, 5000, 800, down)); feed(f, 6000, 200, up)
        assertEquals("через секунду и один раз", listOf(8000L), feed(f, 7000, 5000, down))
        feed(f, 13_000, 200, up)
        assertEquals("в руке дрожит", emptyList<Long>(), feed(f, 14_000, 3000) { floatArrayOf(0.5f * (it % 2), 0f, -9.6f) })
        assertEquals("на ребре", emptyList<Long>(), feed(f, 18_000, 3000) { floatArrayOf(9.7f, 0f, -1f) })
        assertEquals("и легла", listOf(23_000L), feed(f, 22_000, 3000, down))
    }

    @Test fun typedThreshold() {
        assertEquals(1.35f, PlayerRules.typed(" 1,35 ", PlayerRules.NOISE, 20f)); assertEquals("тот же, что в списке", 0.4f, PlayerRules.typed("0.4", PlayerRules.NOISE, 20f)); assertEquals(20f, PlayerRules.typed("20", PlayerRules.NOISE, 20f))
        for (t in listOf("", ".", "0", "0,1", "20,1", "1,2,3", "NaN")) assertNull(t, PlayerRules.typed(t, PlayerRules.NOISE, 20f))
        assertEquals(-60f, PlayerRules.typed("-60", -60f, 100f, true)); assertEquals(7f, PlayerRules.typed("7", 1f, 60f, true)); assertNull("целое", PlayerRules.typed("7,5", 1f, 60f, true))
        assertNull("сильнее встряхивания", PlayerRules.typed("3", PlayerRules.NOISE, 2.5f))
    }

    @Test fun tuned() {
        assertEquals(1f to 7f, PlayerRules.tuned(3f, 4f, 10f))
        assertEquals("не ниже шума", 0.2f to 5.5f, PlayerRules.tuned(0.3f, 1f, 10f))
        assertNull("встряхнули не сильнее", PlayerRules.tuned(3f, 4f, 4f)); assertNull("телефон лежал", PlayerRules.tuned(0.05f, 0.05f, 0.1f))
        PlayerRules.tuned(9f, 0.5f, 1f).let { assertNull("сброс слабее ворочания", it) }
    }

    @Test fun noRetriggerWithinCooldownWindowMode() {
        val c = MotionCore(0.75f, window = true)
        var n = 0
        for (i in 0..30) if (c.feed(floatArrayOf(0f, if (i % 2 == 0) 0f else 2f, 9.8f), i * 50L)) n++
        assertEquals(1, n) // 0..1500 мс: одно срабатывание, дальше начало второго окна не набрано
    }
}
