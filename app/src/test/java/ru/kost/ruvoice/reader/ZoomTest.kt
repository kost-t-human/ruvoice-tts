package ru.kost.ruvoice.reader

import org.junit.Assert.*
import org.junit.Test

class ZoomTest {
    private fun box(z: Zoom) = listOf(z.x, z.y, z.w, z.h).map { Math.round(it) }

    @Test fun fitsAndCenters() {
        assertEquals(listOf(0, 700, 1000, 600), box(Zoom(1000f, 2000f, 500f, 300f)))
        assertEquals(listOf(250, 0, 500, 2000), box(Zoom(1000f, 2000f, 100f, 400f)))
    }

    @Test fun doubleTapAndBack() {
        val z = Zoom(1000f, 2000f, 500f, 300f)
        z.toggle(0f, 1000f)
        assertEquals(2.5f, z.scale, 1e-4f)
        assertEquals("точка касания на месте, по высоте влезает - по центру", listOf(0, 250, 2500, 1500), box(z))
        z.toggle(500f, 500f)
        assertEquals(listOf(0, 700, 1000, 600), box(z))
    }

    @Test fun limitsAndEdges() {
        val z = Zoom(1000f, 2000f, 500f, 1000f)
        z.by(100f, 500f, 1000f); assertEquals(Zoom.MAX, z.scale, 1e-4f)
        z.pan(1e6f, -1e6f); assertEquals("край картинки у края экрана", listOf(0, 2000 - 10000, 5000, 10000), box(z))
        z.by(0.001f, 3f, 3f); assertEquals(listOf(0, 0, 1000, 2000), box(z))
        z.pan(50f, 50f); assertEquals("целиком не двигается", listOf(0, 0, 1000, 2000), box(z))
    }

    @Test fun decodeSample() {
        assertEquals(1, Zoom.sample(800, 600, 1080, 2400))
        assertEquals("1500 / 2 меньше экрана", 1, Zoom.sample(1500, 1000, 1080, 2400))
        assertEquals(2, Zoom.sample(2160, 1000, 1080, 2400))
        assertEquals(8, Zoom.sample(10_000, 10_000, 1080, 2400))
    }
}
