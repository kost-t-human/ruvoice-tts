package ru.kost.ruvoice

import org.junit.Assert.assertEquals
import org.junit.Test
import ru.kost.ruvoice.reader.ReaderTheme

class UiLookTest {
    /** Своя тема и картинка: ближайшая готовая, темная к темной; готовая - она сама. */
    @Test fun nearestTheme() {
        for (t in UiLook.THEMES + ReaderTheme.WHITE) assertEquals(t, UiLook.near(t, t.bg))
        assertEquals(ReaderTheme.BLACK, UiLook.near(ReaderTheme.OWN, 0xFF101418.toInt())); assertEquals(ReaderTheme.GRAY, UiLook.near(ReaderTheme.OWN, 0xFF3A4048.toInt()))
        assertEquals(ReaderTheme.SEPIA, UiLook.near(ReaderTheme.OWN, 0xFFEFDFC0.toInt())); assertEquals(ReaderTheme.WHITE, UiLook.near(ReaderTheme.OWN, 0xFFFEFEFE.toInt()))
        assertEquals("картинка под бумагой", ReaderTheme.SEPIA, UiLook.near(ReaderTheme.PAPER, 0xFFEFDFC0.toInt())); assertEquals(ReaderTheme.WHITE, UiLook.near(ReaderTheme.LARGE, ReaderTheme.LARGE.bg))
    }

    /** Наш размер множится на системный, но сам дальше двух раз не увеличивает и крупный системный не уменьшает. */
    @Test fun scaleStops() {
        assertEquals(1.5f, UiLook.scale(1f, 150), 1e-4f); assertEquals(2f, UiLook.scale(1.8f, 150), 1e-4f); assertEquals(2.5f, UiLook.scale(2.5f, 120), 1e-4f); assertEquals(1.7f, UiLook.scale(2f, 85), 1e-4f)
    }
}
