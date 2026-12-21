package ru.kost.ruvoice.player

import org.junit.Assert.*
import org.junit.Test

class MotionDetectorTest {
    @Test fun detects() {
        assertTrue(MotionDetector.isMotion(floatArrayOf(0f, 0f, 9.8f), floatArrayOf(0f, 0.8f, 9.8f), 0.75f))
        assertFalse(MotionDetector.isMotion(floatArrayOf(0f, 0f, 9.8f), floatArrayOf(0f, 0.5f, 9.8f), 0.75f))
        assertTrue(MotionDetector.isMotion(floatArrayOf(0f, 0f, 9.8f), floatArrayOf(-0.9f, 0f, 9.8f), 0.75f))
    }
}
