package ru.kost.ruvoice

import androidx.annotation.StringRes
import ru.kost.ruvoice.reader.ReaderTheme
import ru.kost.ruvoice.reader.blend
import ru.kost.ruvoice.reader.contrast
import ru.kost.ruvoice.reader.darkBg
import ru.kost.ruvoice.reader.readableColor

/** Что красят в своей теме настроек и меню. [on] - на чем лежит этот текст: по нему предупреждают о плохом контрасте. */
enum class UiPart(@StringRes val label: Int, val on: UiPart? = null) {
    BG(R.string.uc_bg), TEXT(R.string.uc_text, BG), SOFT(R.string.uc_soft, BG), ACCENT(R.string.uc_accent, BG), ON_ACCENT(R.string.uc_on_accent, ACCENT),
    HERE(R.string.uc_here), HERE_TEXT(R.string.uc_here_text, HERE), LINE(R.string.uc_line), TRACK(R.string.uc_track),
    WINDOW(R.string.uc_window), WINDOW_TEXT(R.string.uc_window_text, WINDOW), WINDOW_ACCENT(R.string.uc_window_accent, WINDOW),
    MENU(R.string.uc_menu), MENU_TEXT(R.string.uc_menu_text, MENU),
    SHEET(R.string.uc_sheet), SHEET_TEXT(R.string.uc_sheet_text, SHEET), SHEET_ACCENT(R.string.uc_sheet_accent, SHEET),
    SNACK(R.string.uc_snack), SNACK_TEXT(R.string.uc_snack_text, SNACK),
    ERROR(R.string.uc_error, BG), ERROR_BOX(R.string.uc_error_box)
}

/** Свои цвета светлого или темного ([night]) набора. Выбранное человеком берется как есть, остальное подбирается от фона и текста. */
class UiColors(val night: Boolean, val chosen: Map<UiPart, Int>) {
    private val usual = if (night) ReaderTheme.BLACK else ReaderTheme.PAPER
    private val all = HashMap<UiPart, Int>()
    operator fun get(p: UiPart): Int = chosen[p] ?: all.getOrPut(p) { auto(p) }

    private fun step(t: Float) = blend(this[UiPart.BG], this[UiPart.TEXT], t)
    private fun auto(p: UiPart): Int = when (p) {
        UiPart.BG -> usual.bg
        UiPart.TEXT -> readableColor(usual.text, this[UiPart.BG], 7.0)
        UiPart.SOFT -> soft(this[UiPart.BG], this[UiPart.TEXT])
        UiPart.ACCENT -> readableColor(if (night) 0xFFB2CCEF.toInt() else 0xFF2B5690.toInt(), this[UiPart.BG])
        UiPart.ON_ACCENT -> over(this[UiPart.ACCENT])
        UiPart.HERE -> step(0.2f)
        UiPart.HERE_TEXT -> readableColor(this[UiPart.TEXT], this[UiPart.HERE])
        UiPart.LINE -> step(0.55f)
        UiPart.TRACK -> step(0.15f)
        UiPart.WINDOW -> step(0.11f)
        UiPart.MENU -> step(0.07f)
        UiPart.SHEET -> step(0.04f)
        UiPart.WINDOW_TEXT -> readableColor(this[UiPart.TEXT], this[UiPart.WINDOW], 7.0)
        UiPart.MENU_TEXT -> readableColor(this[UiPart.TEXT], this[UiPart.MENU], 7.0)
        UiPart.SHEET_TEXT -> readableColor(this[UiPart.TEXT], this[UiPart.SHEET], 7.0)
        UiPart.WINDOW_ACCENT -> readableColor(this[UiPart.ACCENT], this[UiPart.WINDOW])
        UiPart.SHEET_ACCENT -> readableColor(this[UiPart.ACCENT], this[UiPart.SHEET])
        UiPart.SNACK -> this[UiPart.TEXT]
        UiPart.SNACK_TEXT -> readableColor(this[UiPart.BG], this[UiPart.SNACK])
        UiPart.ERROR -> readableColor(if (night) 0xFFF2B8B5.toInt() else 0xFFB3261E.toInt(), this[UiPart.BG])
        UiPart.ERROR_BOX -> blend(this[UiPart.BG], this[UiPart.ERROR], 0.25f)
    }
    private fun over(c: Int) = if (darkBg(c)) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
    /** Пояснения: текст, приглушенный в сторону фона, пока его еще видно. */
    private fun soft(bg: Int, text: Int) = blend(text, bg, 0.25f).let { if (contrast(it, bg) >= 4.5) it else text }

    /** Краски одной поверхности в порядке [SURFACES]. Подобранное подгоняется под ее фон, выбранное остается каким выбрали. */
    private fun surface(on: UiPart, ink: UiPart, accent: Int): List<Int> {
        val bg = this[on]; val text = this[ink]
        fun own(p: UiPart, else_: () -> Int) = chosen[p] ?: else_()
        // в окнах цветом пояснений Material пишет и сами строки: выбрали там текст - он у всех. А выбранный для экрана на фоне другой яркости пропал бы
        val soft = if (on != UiPart.BG && ink in chosen) text else chosen[UiPart.SOFT]?.takeIf { contrast(it, bg) >= 3 } ?: soft(bg, text)
        val here = own(UiPart.HERE) { blend(bg, text, 0.2f) }
        val line = own(UiPart.LINE) { blend(bg, text, 0.55f) }; val error = own(UiPart.ERROR) { readableColor(this[UiPart.ERROR], bg) }
        return listOf(bg, text, soft, accent, if (accent == this[UiPart.ACCENT]) this[UiPart.ON_ACCENT] else over(accent), here, own(UiPart.HERE_TEXT) { readableColor(text, here) }, line, blend(bg, line, 0.45f), own(UiPart.TRACK) { blend(bg, text, 0.15f) }, error, over(error))
    }

    /** Чем подменить пустышки values/ui_own.xml. */
    fun resources(): Map<Int, Int> {
        val box = blend(this[UiPart.BG], this[UiPart.ACCENT], 0.25f); val bad = this[UiPart.ERROR_BOX]
        val all = listOf(surface(UiPart.BG, UiPart.TEXT, this[UiPart.ACCENT]), surface(UiPart.WINDOW, UiPart.WINDOW_TEXT, this[UiPart.WINDOW_ACCENT]),
            surface(UiPart.MENU, UiPart.MENU_TEXT, readableColor(this[UiPart.ACCENT], this[UiPart.MENU])), surface(UiPart.SHEET, UiPart.SHEET_TEXT, this[UiPart.SHEET_ACCENT]))
        return SURFACES.zip(all).flatMap { (ids, c) -> ids.asList().zip(c) }.toMap() + mapOf(
            R.color.own_box to box, R.color.own_box_text to readableColor(this[UiPart.ACCENT], box), R.color.own_error_box to bad, R.color.own_error_box_text to readableColor(this[UiPart.TEXT], bad),
            R.color.own_snack to this[UiPart.SNACK], R.color.own_snack_text to this[UiPart.SNACK_TEXT])
    }

    /** Надписи, которые на своем фоне видно плохо. */
    fun faint(): List<UiPart> = UiPart.entries.filter { p -> p.on?.let { contrast(this[p], this[it]) < 4.5 } == true }

    fun with(p: UiPart, c: Int?) = UiColors(night, if (c == null) chosen - p else chosen + (p to c))
    override fun equals(other: Any?) = other is UiColors && other.night == night && other.chosen == chosen
    override fun hashCode() = 31 * chosen.hashCode() + night.hashCode()
    override fun toString() = chosen.entries.sortedBy { it.key }.joinToString(";") { (k, v) -> "$k=%06X".format(v and 0xFFFFFF) }

    companion object {
        fun parse(night: Boolean, s: String) = UiColors(night, s.split(';').mapNotNull { e ->
            val p = UiPart.entries.firstOrNull { it.name == e.substringBefore('=') }; val c = hex(e.substringAfter('=', "")); if (p == null || c == null) null else p to c
        }.toMap())
        /** Готовая тема как начало: фон, текст, у контрастных и кнопки; остальное подберется. */
        fun of(night: Boolean, t: ReaderTheme) = UiColors(night, mapOf(UiPart.BG to t.bg, UiPart.TEXT to t.text) + if (t.outline) mapOf(UiPart.ACCENT to t.text) else emptyMap())
        /** "#FAF7F0" или без решетки. */
        fun hex(s: String): Int? = s.trim().removePrefix("#").takeIf { it.length == 6 && it.all { c -> c in '0'..'9' || c.lowercaseChar() in 'a'..'f' } }?.toInt(16)?.or(0xFF shl 24)

        private val SURFACES = listOf(
            intArrayOf(R.color.own_screen_bg, R.color.own_screen_text, R.color.own_screen_soft, R.color.own_screen_accent, R.color.own_screen_on_accent, R.color.own_screen_here, R.color.own_screen_here_text, R.color.own_screen_line, R.color.own_screen_line_soft, R.color.own_screen_track, R.color.own_screen_error, R.color.own_screen_on_error),
            intArrayOf(R.color.own_window_bg, R.color.own_window_text, R.color.own_window_soft, R.color.own_window_accent, R.color.own_window_on_accent, R.color.own_window_here, R.color.own_window_here_text, R.color.own_window_line, R.color.own_window_line_soft, R.color.own_window_track, R.color.own_window_error, R.color.own_window_on_error),
            intArrayOf(R.color.own_menu_bg, R.color.own_menu_text, R.color.own_menu_soft, R.color.own_menu_accent, R.color.own_menu_on_accent, R.color.own_menu_here, R.color.own_menu_here_text, R.color.own_menu_line, R.color.own_menu_line_soft, R.color.own_menu_track, R.color.own_menu_error, R.color.own_menu_on_error),
            intArrayOf(R.color.own_sheet_bg, R.color.own_sheet_text, R.color.own_sheet_soft, R.color.own_sheet_accent, R.color.own_sheet_on_accent, R.color.own_sheet_here, R.color.own_sheet_here_text, R.color.own_sheet_line, R.color.own_sheet_line_soft, R.color.own_sheet_track, R.color.own_sheet_error, R.color.own_sheet_on_error))
    }
}
