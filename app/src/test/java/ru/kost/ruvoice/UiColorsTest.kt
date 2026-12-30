package ru.kost.ruvoice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.kost.ruvoice.reader.ReaderTheme
import ru.kost.ruvoice.reader.contrast

class UiColorsTest {
    private fun c(s: String) = UiColors.hex(s)!!

    @Test fun savesAndReads() {
        val a = UiColors(true, mapOf(UiPart.BG to c("#102030"), UiPart.MENU_TEXT to c("abcdef")))
        assertEquals("BG=102030;MENU_TEXT=ABCDEF", "$a"); assertEquals(a, UiColors.parse(true, "$a"))
        assertEquals("чужое и битое пропускается", mapOf(UiPart.TEXT to c("#FFFFFF")), UiColors.parse(false, "NEW=111111;BG=12;TEXT=FFFFFF;;=").chosen)
        assertEquals(a, a.with(UiPart.HERE, 5).with(UiPart.HERE, null))
        for (bad in listOf("", "#12345", "#GG0000", "+12345", "1234567")) assertEquals(bad, null, UiColors.hex(bad))
    }

    /** Каким бы ни был фон, подобранное к нему видно; выбранное остается каким выбрали, во всех окнах и меню. */
    @Test fun matchedIsReadable() {
        val step = listOf(0, 64, 128, 192, 255)
        for (r in step) for (g in step) for (b in step) for (night in listOf(false, true)) {
            val u = UiColors(night, mapOf(UiPart.BG to ((0xFF shl 24) or (r shl 16) or (g shl 8) or b))); assertEquals("$u", emptyList<UiPart>(), u.faint())
        }
        for (t in UiLook.THEMES) assertEquals("$t", emptyList<UiPart>(), UiColors.of(t.dark, t).faint())
        val u = UiColors(false, mapOf(UiPart.WINDOW to c("#000000"), UiPart.ACCENT to c("#777777"))); val res = u.resources()
        assertTrue(contrast(res.getValue(R.color.own_window_text), c("#000000")) >= 7); assertTrue(contrast(res.getValue(R.color.own_window_soft), c("#000000")) >= 4.5)
        assertEquals(c("#777777"), res[R.color.own_screen_accent]); assertTrue(contrast(res.getValue(R.color.own_window_accent), c("#000000")) >= 4.5)
        val v = UiColors(false, mapOf(UiPart.WINDOW_TEXT to c("#123456"), UiPart.WINDOW_ACCENT to c("#EEEEEE"))).resources()
        assertEquals("строки списков и сообщения", c("#123456"), v[R.color.own_window_soft]); assertEquals("выбранное не подгоняется", c("#EEEEEE"), v[R.color.own_window_accent])
        assertEquals(listOf(UiPart.ACCENT), UiColors(false, mapOf(UiPart.ACCENT to ReaderTheme.PAPER.bg)).faint())
    }

    /** Новая пустышка без цвета осталась бы на экране розовой. */
    @Test fun everyPlaceholderIsPainted() = assertEquals(R.color::class.java.fields.filter { it.name.startsWith("own_") }.map { it.getInt(null) }.toSet(), UiColors(false, emptyMap()).resources().keys)
}
