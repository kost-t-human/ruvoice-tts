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
}
