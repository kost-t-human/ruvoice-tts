package ru.kost.ruvoice.reader

import android.content.Context
import android.content.SharedPreferences
import android.graphics.LightingColorFilter
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.view.inspector.WindowInspector
import android.text.Layout
import androidx.annotation.StringRes
import android.content.res.Configuration
import androidx.appcompat.app.AppCompatDelegate
import androidx.annotation.VisibleForTesting
import ru.kost.ruvoice.R
import ru.kost.ruvoice.player.BooksFile
import ru.kost.ruvoice.player.Place
import java.io.File

/** Цвета страницы: готовой темы или своей ([ReadingPrefs.colors]). [paper] - картинка вместо ровного фона, [bg] тогда ее цвет в среднем. */
class ThemeColors(val bg: Int, val text: Int, val dark: Boolean, val accent: Int = 0, val outline: Boolean = false, val paper: Paper.Look? = null)

/** Тема страницы. [accent] 0 - акцент берется из Material (день/ночь по [dark]). [outline]: подсветка читаемого
 *  контуром вместо заливки, без серого. */
enum class ReaderTheme(@StringRes val label: Int, val bg: Int, val text: Int, val dark: Boolean, val accent: Int = 0, val outline: Boolean = false) {
    WHITE(R.string.reader_theme_white, 0xFFFFFFFF.toInt(), 0xFF1B1B1B.toInt(), false),
    PAPER(R.string.reader_theme_paper, 0xFFFAF7F0.toInt(), 0xFF1B1B1B.toInt(), false),
    SEPIA(R.string.reader_theme_sepia, 0xFFF1E4C8.toInt(), 0xFF4B3A26.toInt(), false),
    GRAY(R.string.reader_theme_gray, 0xFF3A3A3C.toInt(), 0xFFD6D6D6.toInt(), true),
    BLACK(R.string.reader_theme_black, 0xFF000000.toInt(), 0xFFC8C8C8.toInt(), true),
    /** День или ночь по системе: цвета PAPER или BLACK, см. [resolve]. */
    SYSTEM(R.string.reader_theme_system, 0xFFFAF7F0.toInt(), 0xFF1B1B1B.toInt(), false),
    /** Прежняя тема "Крупно": белая с черным и [ReadingPrefs.large]. Осталась у тех, кто ее выбрал, другим не предлагается. */
    LARGE(R.string.reader_theme_large, 0xFFFFFFFF.toInt(), 0xFF000000.toInt(), false),
    CONTRAST(R.string.reader_theme_contrast, 0xFFFFFFFF.toInt(), 0xFF000000.toInt(), false, accent = 0xFF000000.toInt(), outline = true),
    WHITE_ON_BLACK(R.string.reader_theme_white_on_black, 0xFF000000.toInt(), 0xFFFFFFFF.toInt(), true, accent = 0xFFFFFFFF.toInt(), outline = true),
    YELLOW_ON_BLACK(R.string.reader_theme_yellow_on_black, 0xFF000000.toInt(), 0xFFFFFF00.toInt(), true, accent = 0xFFFFFF00.toInt(), outline = true),
    /** Цвета выбирает человек, они в [ReadingPrefs.ownBg] и рядом; здесь - с чего он начинает. */
    OWN(R.string.reader_theme_own, 0xFFFAF7F0.toInt(), 0xFF1B1B1B.toInt(), false);

    val colors = ThemeColors(bg, text, dark, accent, outline)

    fun resolve(systemNight: Boolean): ReaderTheme = if (this == SYSTEM) (if (systemNight) BLACK else PAPER) else this
}

/** Пресеты цвета подсветки читаемого. 0 - как в теме (акцент Material, у CONTRAST черный). */
val HIGHLIGHT_COLORS = intArrayOf(0, 0xFFE0A100.toInt(), 0xFF2E9D4F.toInt(), 0xFF3F7FD6.toInt(), 0xFFD6485B.toInt())
val HIGHLIGHT_LABELS = intArrayOf(R.string.reader_hl_theme, R.string.reader_hl_amber, R.string.reader_hl_green, R.string.reader_hl_blue, R.string.reader_hl_red, R.string.reader_hl_plain)
/** Подсветка без своего цвета: прозрачный цвет текста, на светлой странице темнее фона, на темной светлее. */
const val HIGHLIGHT_PLAIN = 5

enum class Hyphenation(@StringRes val label: Int, val frequency: Int) {
    NONE(R.string.reader_hyph_none, Layout.HYPHENATION_FREQUENCY_NONE),
    NORMAL(R.string.reader_hyph_normal, Layout.HYPHENATION_FREQUENCY_NORMAL),
    FULL(R.string.reader_hyph_full, Layout.HYPHENATION_FREQUENCY_FULL)
}

/** Размер заголовков и подзаголовков относительно текста. */
enum class Headings(val title: Float, val subtitle: Float) { NORMAL(1.3f, 1.1f), LARGER(1.6f, 1.35f), TEXT(1f, 1f) }

/** Как видно читаемое: заливка предложения и слова (из 255), у тем с контуром - во сколько раз он толще. У [STRONG] заливка обычная, а
 *  сверху рамка: гуще заливка - на темных темах слова под ней не прочесть. [LINE] - черта под строками вместо заливки. */
/** Порядок закладок в оглавлении: по ходу книги, с конца, сначала новые, сначала старые. */
enum class MarkOrder(@StringRes val label: Int) {
    BOOK(R.string.marks_book), BACK(R.string.marks_back), NEW(R.string.marks_new), OLD(R.string.marks_old);

    fun sort(all: List<Place>): List<Place> = when (this) { BOOK -> all.sortedBy { it.offset }; BACK -> all.sortedByDescending { it.offset }; NEW -> all.sortedByDescending { it.at }; OLD -> all.sortedBy { it.at } }
}
enum class Marking(val sentence: Int, val word: Int, val thick: Float) { WEAK(20, 51, 0.67f), NORMAL(38, 89, 1f), STRONG(38, 89, 1.6f), LINE(0, 0, 1f) }

/** Что стоит в шапке книги: вместо номера страницы подписи в этом порядке, а [MARK] - кнопка справа. */
enum class HeadPart(@StringRes val label: Int) {
    PERCENT(R.string.ps_head_percent), PAGE(R.string.ps_head_page), INSIDE(R.string.ps_head_inside), CHAPTER(R.string.ps_head_chapter), BOOK(R.string.ps_head_book), MARK(R.string.ps_head_mark);

    companion object {
        fun join(parts: Collection<HeadPart>): String = parts.distinct().sorted().joinToString(",") { it.name }
        /** Записанное [join]; "" - ничего, null - там что-то другое. */
        fun parse(s: String): List<HeadPart>? = s.split(',').filter { it.isNotEmpty() }.map { n -> entries.firstOrNull { it.name == n } ?: return null }.distinct().sorted()
    }
}

/** Применяет хозяин экрана чтения (план 5). */
enum class ScreenOrientation { SYSTEM, PORTRAIT, LANDSCAPE, LOCKED }
enum class KeepScreenOn { WHILE_READING, ALWAYS, NEVER }

/** Что делает касание страницы посередине и по бокам. */
enum class TapCenter { PLAY, PANEL, NOTHING, /** Меню слова под пальцем, мимо слова - читать и пауза. */ WORD, /** Читающую книгу остановить, а пускают ее только кнопкой. */ PAUSE, /** Остановить одним касанием, пустить двумя. */ TWICE; /** Пускает ли оно чтение. */ val starts get() = this == PLAY || this == WORD || this == TWICE }
enum class TapSides { TURN, FORWARD, NOTHING, /** То же, что середина. */ CENTER }
/** Что делает касание полосы у верха и у низа страницы, во всю ее ширину: ничего своего, листать, то же, что середина. */
enum class TapBand { SAME, NEXT, PREV, CENTER, /** Как везде, но чтение не пускать. */ REST, NOTHING, /** Свернуть книгу. */ AWAY, /** Быстрое меню. */ QUICK; val turns get() = this == NEXT || this == PREV }
/** Долгое нажатие на слово: меню, читать отсюда, исправить произношение. */
enum class HoldText { MENU, READ, FIX, PLAY }
/** Короткое касание двумя пальцами: ничего, во весь экран, спрятать шапку и кнопки внизу, то и другое, быстрое меню. */
enum class TwoFingers { NOTHING, FULL, CONTROLS, BOTH, QUICK; /** Прячет шапку и кнопки. */ val hides get() = this == CONTROLS || this == BOTH }
/** Когда свиток едет за голосом: строка дошла до низа или на каждой строке, и она всегда посередине. */
enum class ScrollFollow { EDGE, CENTER }
/** Как сменяются страницы: сразу, обе едут вбок, прежняя съезжает с новой, лист загибается, новая проступает. */
enum class TurnLook { NONE, SLIDE, COVER, DIM, CURL, BEND, TILT, FADE }
/** Где номер страницы и кнопки книги: вверху или внизу, над кнопками чтения или под ними. */
enum class HeaderPlace { TOP, ABOVE, BELOW }
/** У какого края страницы палец меняет яркость. */
enum class EdgeLight { BOTH, LEFT, RIGHT, NONE }

/** Настройки чтения (prefs "reading"). Значения читаются при каждой верстке, поэтому после смены нужен relayout.
 *  Диапазоны зажимаются при записи. Яркость окна, ориентацию, keepScreenOn и кнопки громкости применяет хозяин. */
class ReadingPrefs internal constructor(private val appCtx: Context?, private val sp: SharedPreferences, private val fontDir: File? = appCtx?.let(Fonts::dir)) {
    constructor(ctx: Context) : this(ctx.applicationContext, ctx.applicationContext.getSharedPreferences("reading", Context.MODE_PRIVATE))

    val ctx: Context get() = appCtx!!  // null только в unit-тестах, где контекст не нужен

    init {  // один раз здесь, а не в геттерах: их зовет и поток верстки
        if (!sp.contains("theme") && sp.contains("night"))
            sp.edit().putString("theme", if (sp.getBoolean("night", false)) ReaderTheme.BLACK.name else ReaderTheme.PAPER.name).remove("night").apply()
        if (!sp.contains("hyphenation") && sp.contains("hyphenate"))
            sp.edit().putString("hyphenation", (if (sp.getBoolean("hyphenate", true)) Hyphenation.NORMAL else Hyphenation.NONE).name).remove("hyphenate").apply()
        val moved = BooksFile.RENAMED.filterValues(sp::contains)   // цвет и сила были одни на светлые и темные темы: обеим прежнее
        if (moved.isNotEmpty()) sp.edit().run {
            for ((new, old) in moved) if (!sp.contains(new)) when (val v = sp.all[old]) { is Int -> putInt(new, v); is String -> putString(new, v) }
            moved.values.forEach(::remove); apply()
        }
    }

    /** Настройки, какие они сейчас: дальше их меняют, а эти прежние. Глава верстается долго и в другом потоке, и вид в ней должен быть один. */
    fun still() = ReadingPrefs(appCtx, Still(sp), fontDir)
    private class Still(sp: SharedPreferences) : SharedPreferences by sp {
        private val m = sp.all
        override fun getString(k: String, d: String?) = m[k] as String? ?: d
        override fun getInt(k: String, d: Int) = m[k] as Int? ?: d
        override fun getFloat(k: String, d: Float) = m[k] as Float? ?: d
        override fun getBoolean(k: String, d: Boolean) = m[k] as Boolean? ?: d
        override fun contains(k: String) = k in m
    }

    // умолчания - в [BooksFile.READING_DEFAULTS]
    private fun getF(k: String, lo: Float, hi: Float): Float = (BooksFile.READING_DEFAULTS.getValue(k) as Float).let { d -> sp.getFloat(k, d).let { if (it.isNaN()) d else it.coerceIn(lo, hi) } }
    private fun getI(k: String, lo: Int, hi: Int): Int = sp.getInt(k, BooksFile.READING_DEFAULTS.getValue(k) as Int).coerceIn(lo, hi)
    private fun getB(k: String): Boolean = sp.getBoolean(k, BooksFile.READING_DEFAULTS.getValue(k) as Boolean)
    private fun putF(k: String, v: Float) = sp.edit().putFloat(k, v).apply()
    private fun putI(k: String, v: Int) = sp.edit().putInt(k, v).apply()
    private fun putB(k: String, v: Boolean) = sp.edit().putBoolean(k, v).apply()
    private inline fun <reified E : Enum<E>> enumOf(k: String): E = sp.getString(k, null)?.let { n -> enumValues<E>().firstOrNull { it.name == n } } ?: enumValueOf(BooksFile.READING_DEFAULTS.getValue(k) as String)

    var fontSizeSp: Float get() = getF("fontSizeSp", 12f, 64f); set(v) = putF("fontSizeSp", v.coerceIn(12f, 64f))
    /** "serif" | "sans" | "mono" | путь к ttf в filesDir/fonts; любой другой путь - "serif" */
    var typeface: String get() = sp.getString("typeface", null)?.takeIf { Fonts.known(fontDir, it) } ?: BooksFile.READING_DEFAULTS.getValue("typeface") as String; set(v) { sp.edit().putString("typeface", v).apply() }
    var lineSpacing: Float get() = getF("lineSpacing", 0.9f, 2f); set(v) = putF("lineSpacing", v.coerceIn(0.9f, 2f))
    var paraSpacingEm: Float get() = getF("paraSpacingEm", 0f, 1f); set(v) = putF("paraSpacingEm", v.coerceIn(0f, 1f))
    /** Просвет после названия главы сверх обычного между абзацами. */
    /** Название главы под ее номером, с новой строки: "Глава 4." и "Хозяйка острова". */
    var headBreak: Boolean get() = getB("headBreak"); set(v) = putB("headBreak", v)
    var headGapEm: Float get() = getF("headGapEm", 0f, 4f); set(v) = putF("headGapEm", v.coerceIn(0f, 4f))
    /** Боковые поля. */
    var marginDp: Int get() = getI("marginDp", 0, 64); set(v) = putI("marginDp", v.coerceIn(0, 64))
    var marginTopDp: Int get() = getI("marginTopDp", 0, 64); set(v) = putI("marginTopDp", v.coerceIn(0, 64))
    var marginBottomDp: Int get() = getI("marginBottomDp", 0, 64); set(v) = putI("marginBottomDp", v.coerceIn(0, 64))
    var redLineEm: Float get() = getF("redLineEm", 0f, 3f); set(v) = putF("redLineEm", v.coerceIn(0f, 3f))
    var justify: Boolean get() = getB("justify"); set(v) = putB("justify", v)
    /** И там, где в строке мало букв ([ChapterLayout.shortLines]). */
    var justifyShort: Boolean get() = getB("justifyShort"); set(v) = putB("justifyShort", v)
    var bold: Boolean get() = getB("bold"); set(v) = putB("bold", v)
    /** Крупный шрифт: не мельче 28 sp, межстрочный от 1.4, жирнее (см. eff*). */
    var large: Boolean get() = theme == ReaderTheme.LARGE || getB("largeText")
        set(v) { putB("largeText", v); if (!v && theme == ReaderTheme.LARGE) theme = ReaderTheme.WHITE }
    /** Расстояние между буквами, доля размера шрифта. */
    var letterSpacingEm: Float get() = getF("letterSpacingEm", 0f, 0.12f); set(v) = putF("letterSpacingEm", v.coerceIn(0f, 0.12f))
    /** Не оставлять первую строку абзаца одну внизу страницы и последнюю одну вверху. */
    var widows: Boolean get() = getB("widows"); set(v) = putB("widows", v)

    /** Старый ключ hyphenate (Boolean) переносится в init: false -> NONE. */
    var hyphenation: Hyphenation
        get() = enumOf("hyphenation")
        set(v) { sp.edit().putString("hyphenation", v.name).apply() }

    var headings: Headings get() = enumOf("headings"); set(v) { sp.edit().putString("headings", v.name).apply() }

    /** Вместо старого night: true -> BLACK (ключ night переносится в init). */
    var theme: ReaderTheme
        get() = enumOf("theme")
        set(v) { sp.edit().putString("theme", v.name).apply() }

    /** Цвета темы [ReaderTheme.OWN]. Прозрачных не бывает. */
    var ownBg: Int get() = own("ownBg"); set(v) = putI("ownBg", v)
    var ownText: Int get() = own("ownText"); set(v) = putI("ownText", v)
    /** Подсветка читаемого и кнопки. */
    var ownMark: Int get() = own("ownMark"); set(v) = putI("ownMark", v)
    private fun own(k: String) = getI(k, Int.MIN_VALUE, Int.MAX_VALUE) or (0xFF shl 24)

    /** Картинки под страницей ([Paper]) у светлых и у темных тем, "" - нет. [paperVeil] - насколько приглушена, %. */
    var paperDay: String get() = getS("paperDay"); set(v) = sp.edit().putString("paperDay", v).apply()
    var paperNight: String get() = getS("paperNight"); set(v) = sp.edit().putString("paperNight", v).apply()
    var paperTile: Boolean get() = getB("paperTile"); set(v) = putB("paperTile", v)
    var paperVeil: Int get() = getI("paperVeil", 0, 95); set(v) = putI("paperVeil", v)
    private fun getS(k: String) = sp.getString(k, null) ?: BooksFile.READING_DEFAULTS.getValue(k) as String

    /** Чем рисовать: [systemNight] - что сейчас у "как в системе". Картинка под страницей меняет фон, а текст подгоняется, чтобы на ней
     * читался; у тем с контуром фон всегда ровный. */
    fun colors(systemNight: Boolean, of: ReaderTheme = theme): ThemeColors {
        val t = plain(systemNight, of)
        val name = if (t.dark) paperNight else paperDay; val tones = Paper.tones(name)
        if (t.outline || tones == null) return t
        val bg = blend(tones.mid, t.bg, paperVeil / 100f)
        return ThemeColors(bg, readableColor(t.text, bg), darkBg(bg), t.accent, paper = Paper.Look(name, paperTile, (paperVeil * 255 / 100 shl 24) or (t.bg and 0xFFFFFF)))
    }
    /** Есть ли на картинке места, где буквы видно плохо. */
    fun faint(systemNight: Boolean): Boolean {
        val t = colors(systemNight); val p = t.paper ?: return false; val bg = plain(systemNight).bg
        return Paper.tones(p.name)!!.run { listOf(low, high) }.any { contrast(t.text, blend(it, bg, paperVeil / 100f)) < 4.5 }
    }
    fun night(systemNight: Boolean) = plain(systemNight).dark

    /** Цвета самой темы. Своя темная, если на ее фоне белое виднее черного. */
    private fun plain(systemNight: Boolean, of: ReaderTheme = theme): ThemeColors =
        if (of == ReaderTheme.OWN) ownBg.let { ThemeColors(it, ownText, darkBg(it), accent = ownMark) } else of.resolve(systemNight).colors
    /** Темная ли выбранная тема; "как в системе" - нет. */
    val dark: Boolean get() = night(false)

    /** Ночь или день одной кнопкой: с дневной темы на последнюю ночную и обратно; [systemNight] - что сейчас у "как в системе". */
    fun toggleNight(systemNight: Boolean) {
        val now = theme; val dark = plain(systemNight, now).dark
        sp.edit().putString(if (dark) "nightTheme" else "dayTheme", now.name).apply()
        val back = enumOf<ReaderTheme>(if (dark) "dayTheme" else "nightTheme")
        theme = if (plain(systemNight, back).dark != dark) back else if (dark) ReaderTheme.PAPER else ReaderTheme.BLACK
    }

    /** Все, от чего зависит разбивка на страницы: сменилось - нужен BookPages.relayout. Время файла - на случай другого шрифта под прежним именем. */
    val layoutKey: List<Any> get() = listOf(effFontSizeSp, typeface, File(typeface).lastModified(), effLineSpacing, paraSpacingEm, marginDp, marginTopDp, marginBottomDp, redLineEm, justify, effBold, widows, hyphenation) +
        listOf(letterSpacingEm).filter { it > 0 } + listOf("head$headGapEm").filter { headGapEm > 0 } + listOf("headBreak").filter { headBreak } + listOf("notes").filter { notesBelow } + listOf("tidy").filter { tidySpaces } + listOf(headings).filter { it != Headings.NORMAL } + listOf("short").filter { justify && justifyShort } + listOf("hyphens").filter { Hyphens.borrowed("ru") && hyphenation != Hyphenation.NONE } +
        listOf("notes$noteSize").filter { notesBelow && noteSize != BooksFile.READING_DEFAULTS["noteSize"] }   // без них ключ прежний: страницы прочитанных книг пересчитывать незачем

    /** [layoutKey] и страница [page] (размер, шрифт системы) строкой: ее хеш лежит на диске рядом с числом страниц, а у строки
     *  он в каждом запуске один (у enum - разный). */
    fun look(vararg page: Any): String = (layoutKey + page).joinToString("|")

    /** Подсвечивать читаемое предложение; слово внутри него - PlayerPrefs.highlightWord. */
    var highlight: Boolean get() = getB("highlight"); set(v) = putB("highlight", v)
    /** Цвет подсветки у светлых и у темных тем: индекс в [HIGHLIGHT_COLORS] или [HIGHLIGHT_PLAIN]. */
    var highlightDay: Int get() = getI("highlightDay", 0, HIGHLIGHT_PLAIN); set(v) = putI("highlightDay", v.coerceIn(0, HIGHLIGHT_PLAIN))
    var highlightNight: Int get() = getI("highlightNight", 0, HIGHLIGHT_PLAIN); set(v) = putI("highlightNight", v.coerceIn(0, HIGHLIGHT_PLAIN))
    fun highlightColor(dark: Boolean) = if (dark) highlightNight else highlightDay
    /** Цвет выделенного пальцем на странице и в окнах (UiLook.tint): 0 - сам, дальше как у подсветки. */
    var selectDay: Int get() = getI("selectDay", 0, HIGHLIGHT_PLAIN); set(v) = putI("selectDay", v.coerceIn(0, HIGHLIGHT_PLAIN))
    var selectNight: Int get() = getI("selectNight", 0, HIGHLIGHT_PLAIN); set(v) = putI("selectNight", v.coerceIn(0, HIGHLIGHT_PLAIN))
    fun selectColor(dark: Boolean) = if (dark) selectNight else selectDay
    var head: List<HeadPart>
        get() = sp.getString("head", null)?.let(HeadPart::parse) ?: HeadPart.parse(BooksFile.READING_DEFAULTS.getValue("head") as String)!!
        set(v) { sp.edit().putString("head", HeadPart.join(v)).apply() }
    var markingDay: Marking get() = enumOf("markingDay"); set(v) { sp.edit().putString("markingDay", v.name).apply() }
    var markingNight: Marking get() = enumOf("markingNight"); set(v) { sp.edit().putString("markingNight", v.name).apply() }
    /** Вложенные главы оглавления свернуты: последний выбор кнопки "Свернуть все". */
    var tocFolded: Boolean get() = getB("tocFolded"); set(v) = putB("tocFolded", v)
    var markOrder: MarkOrder get() = enumOf("markOrder"); set(v) { sp.edit().putString("markOrder", v.name).apply() }
    /** Найденное до места чтения: ближнее первым, а не по ходу книги. */
    var searchNear: Boolean get() = getB("searchNear"); set(v) = putB("searchNear", v)
    fun marking(dark: Boolean) = if (dark) markingNight else markingDay

    /** -1 по системе; 0.01..1 яркость окна (ставит хозяин); -0.6..0 (не включая) затемнение всего окна при
     *  минимуме яркости, как в AlReader ([bright], [dim]). */
    var brightness: Float get() = getF("brightness", -1f, 1f).let { if (it <= -1f) -1f else if (it < 0f) it.coerceAtLeast(-0.6f) else it.coerceIn(0.01f, 1f) }
        set(v) = putF("brightness", if (v <= -1f) -1f else if (v < 0f) v.coerceAtLeast(-0.6f) else v.coerceIn(0.01f, 1f))

    /** Непрозрачность черного поверх окна, 0 - затемнения нет. Полной темноты нет: максимум 200 из 255. */
    fun dimAlpha(b: Float = brightness): Int = b.let { if (it < 0f && it > -1f) (-it / 0.6f * 200f).toInt().coerceAtLeast(1) else 0 }

    var orientation: ScreenOrientation get() = enumOf("orientation")
        set(v) { sp.edit().putString("orientation", v.name).apply() }
    var keepScreenOn: KeepScreenOn get() = enumOf("keepScreenOn")
        set(v) { sp.edit().putString("keepScreenOn", v.name).apply() }
    /** Сколько минут после касания или кнопки экран не гаснет, когда его не держит [keepScreenOn]; 0 - сколько держит телефон. */
    var screenMinutes: Int get() = getI("screenMinutes", 0, 120); set(v) = putI("screenMinutes", v)
    /** Автолистание: слов в минуту. */
    var autoSpeed: Int get() = getI("autoSpeed", 60, 800); set(v) = putI("autoSpeed", v)
    /** Листание кнопками громкости, только когда книга не читается вслух. */
    var volumeKeysTurnPages: Boolean get() = getB("volumeKeysTurnPages"); set(v) = putB("volumeKeysTurnPages", v)
    /** Во время чтения вслух они громкость или шаг по книге. */
    var volumeKeysAloud: VolumeAloud get() = enumOf("volumeKeysAloud"); set(v) { sp.edit().putString("volumeKeysAloud", v.name).apply() }
    /** Оба - и при включенном экранном чтеце. */
    var volumeKeysWithReader: Boolean get() = getB("volumeKeysWithReader"); set(v) = putB("volumeKeysWithReader", v)
    /** Картинки на темных темах (GRAY, BLACK) притушены до 85 %, как "Снижать яркость изображений" у AlReaderX. */
    var dimImagesAtNight: Boolean get() = getB("dimImagesAtNight"); set(v) = putB("dimImagesAtNight", v)
    /** Текст сносок внизу страницы, на которой стоят их метки. Вслух они читаются или нет - PlayerPrefs.footnotes. */
    var pageNotes: Boolean get() = getB("pageNotes"); set(v) = putB("pageNotes", v)
    /** То же, если у страницы есть низ: у свитка его нет. */
    val notesBelow: Boolean get() = pageNotes && !scroll
    /** Их размер, % от текста. */
    var noteSize: Int get() = getI("noteSize", 70, 100); set(v) = putI("noteSize", v.coerceIn(70, 100))
    /** Полоса на левом поле у куска, прозвучавшего, пока слушатель, может быть, спал, и метка, где завели таймер. */
    var sleptBar: Boolean get() = getB("sleptBar"); set(v) = putB("sleptBar", v)
    /** Заметки к закладкам: видны и правятся в списке закладок, места закладок отмечены на полях страницы. Выключено - заметки лежат в файле. */
    var markNotes: Boolean get() = getB("markNotes"); set(v) = putB("markNotes", v)
    /** Пунктир под словами, которые изменили свои строки словарей и правки книги. */
    var markFixes: Boolean get() = getB("markFixes"); set(v) = putB("markFixes", v)
    /** "Словарь или переводчик" последним в меню слова вместо "Найти или перевести": к программам для выделенного текста добавляются
     * те, что отвечают на "объяснить" и "перевести". */
    var wordApps: Boolean get() = getB("wordApps"); set(v) = putB("wordApps", v)
    /** На чем стоит "Где действует" в окне "Как читать": 0 - как в прошлый раз, иначе [Pronounce.Scope] с единицы. */
    var fixScope: Int get() = getI("fixScope", 0, 3); set(v) = putI("fixScope", v)
    /** С чем сохранили в прошлый раз: не настройка, в копию не идет. */
    var fixLast: Pronounce.Scope get() = Pronounce.Scope.entries.getOrNull(sp.getInt("fixLast", 0)) ?: Pronounce.Scope.PARA; set(v) = putI("fixLast", v.ordinal)
    fun scope(): Pronounce.Scope = if (fixScope == 0) fixLast else Pronounce.Scope.entries[fixScope - 1]
    /** "Прочитать по буквам" в меню слова и в действиях чтеца. */
    var spellWord: Boolean get() = getB("spellWord"); set(v) = putB("spellWord", v)
    /** Лишних пробелов книги ([ru.kost.ruvoice.book.Spaces]) нет ни на странице, ни в голосе. */
    var tidySpaces: Boolean get() = getB("tidySpaces"); set(v) = putB("tidySpaces", v)
    /** Кнопки внизу экрана книги спрятаны; [panelTold] - как их вернуть, уже сказано. */
    var panelHidden: Boolean get() = getB("panelHidden"); set(v) = putB("panelHidden", v)
    var panelTold: Boolean get() = getB("panelTold"); set(v) = putB("panelTold", v)
    /** Размер шрифта щипком по странице; с экранным чтецом жеста нет. */
    var pinchFont: Boolean get() = getB("pinchFont"); set(v) = putB("pinchFont", v)
    /** Про жесты и справку при первой книге сказано. */
    var helpTold: Boolean get() = getB("helpTold"); set(v) = putB("helpTold", v)
    /** Уже спросили, не пускать ли чтение касанием: его дважды тут же останавливали. */
    var tapAsked: Boolean get() = getB("tapAsked"); set(v) = putB("tapAsked", v)
    /** Касание середины страницы; с экранным чтецом это всегда чтение и пауза. */
    var tapCenter: TapCenter get() = enumOf("tapCenter"); set(v) { sp.edit().putString("tapCenter", v.name).apply() }
    var tapSides: TapSides get() = enumOf("tapSides"); set(v) { sp.edit().putString("tapSides", v.name).apply() }
    /** Полосы у верха и у низа; [tapBand] - каждая такая доля высоты страницы: 3 - треть, 5 - пятая часть. */
    var tapTop: TapBand get() = enumOf("tapTop"); set(v) { sp.edit().putString("tapTop", v.name).apply() }
    var tapBottom: TapBand get() = enumOf("tapBottom"); set(v) { sp.edit().putString("tapBottom", v.name).apply() }
    var tapBand: Int get() = getI("tapBand", 3, 5); set(v) = putI("tapBand", v)
    /** Коснуться слова дважды - то же, что удержать его; касание текста тогда ждет второго. */
    var doubleTap: Boolean get() = getB("doubleTap"); set(v) = putB("doubleTap", v)
    /** Сколько удерживать, мс; 0 - как в телефоне. */
    var holdMs: Int get() = sp.getInt("holdMs", BooksFile.READING_DEFAULTS.getValue("holdMs") as Int).let { if (it <= 0) 0 else it.coerceIn(150, 1500) }; set(v) = putI("holdMs", v)
    var holdText: HoldText get() = enumOf("holdText"); set(v) { sp.edit().putString("holdText", v.name).apply() }
    var edgeLight: EdgeLight get() = enumOf("edgeLight"); set(v) { sp.edit().putString("edgeLight", v.name).apply() }
    /** Сколько третей края сверху слушаются яркости: ниже большой палец прокручивает текст. */
    var edgeThirds: Int get() = getI("edgeThirds", 1, 3); set(v) = putI("edgeThirds", v)
    var twoFingers: TwoFingers get() = enumOf("twoFingers"); set(v) { sp.edit().putString("twoFingers", v.name).apply() }
    /** Сейчас шапка и кнопки спрятаны касанием двумя пальцами, поверх остальных настроек вида. */
    var textOnly: Boolean get() = getB("textOnly"); set(v) = putB("textOnly", v)
    /** Книга свитком: движение вверх и вниз прокручивает ее сплошь, через главы. */
    var scroll: Boolean get() = getB("scroll"); set(v) = putB("scroll", v)
    var scrollFollow: ScrollFollow get() = enumOf("scrollFollow"); set(v) { sp.edit().putString("scrollFollow", v.name).apply() }
    /** Свиток доезжает до места на глазах, а не сразу. */
    var scrollSmooth: Boolean get() = getB("scrollSmooth"); set(v) = putB("scrollSmooth", v)
    /** Свиток стоит - строк, видных не целиком, нет. */
    var scrollWhole: Boolean get() = getB("scrollWhole"); set(v) = putB("scrollWhole", v)
    /** Движение при листании страницами, [turnMs] - сколько длится, [turnVoice] - и когда листает голос. */
    var turnLook: TurnLook get() = enumOf("turnLook"); set(v) { sp.edit().putString("turnLook", v.name).apply() }
    var turnMs: Int get() = getI("turnMs", 50, 1500); set(v) = putI("turnMs", v)
    var turnVoice: Boolean get() = getB("turnVoice"); set(v) = putB("turnVoice", v)
    /** Книга во весь экран: без строки состояния и кнопок телефона. */
    var fullScreen: Boolean get() = getB("fullScreen"); set(v) = putB("fullScreen", v)
    /** Вместе с кнопками внизу прячется и шапка; [headerTold] - как ее вернуть, уже сказано. */
    var hideHeader: Boolean get() = getB("hideHeader"); set(v) = putB("hideHeader", v)
    var headerPlace: HeaderPlace get() = enumOf("headerPlace"); set(v) { sp.edit().putString("headerPlace", v.name).apply() }
    /** Размер номера в шапке: sp, а с [headOwn] dp, и тогда шрифт системы его не меняет. */
    var headSize: Int get() = getI("headSize", 12, 26); set(v) = putI("headSize", v.coerceIn(12, 26))
    var headBold: Boolean get() = getB("headBold"); set(v) = putB("headBold", v)
    var headOwn: Boolean get() = getB("headOwn"); set(v) = putB("headOwn", v)
    /** Значок картинки, когда она на странице. */
    var headImage: Boolean get() = getB("headImage"); set(v) = putB("headImage", v)
    /** Кнопки шапки по порядку. Раньше выбирали только закладку, среди подписей. */
    var headButtons: List<BookAct>
        get() = sp.getString("headButtons", null)?.let(BookAct::parse) ?: BookAct.parse(BooksFile.READING_DEFAULTS.getValue("headButtons") as String).let { if (HeadPart.MARK in head) it.toMutableList().apply { add(size - 1, BookAct.MARK) } else it }
        set(v) { sp.edit().putString("headButtons", BookAct.join(v)).apply() }
    /** Быстрое меню по порядку. */
    var quick: List<BookAct>
        get() = BookAct.parse(sp.getString("quick", null) ?: BooksFile.READING_DEFAULTS.getValue("quick") as String) - BookAct.QUICK
        set(v) { sp.edit().putString("quick", BookAct.join(v)).apply() }
    /** Колонтитул: строка мелким у края страницы. С [footAlways] - и рядом с шапкой, иначе только без нее. */
    var footPlace: FootPlace get() = enumOf("footPlace"); set(v) { sp.edit().putString("footPlace", v.name).apply() }
    var footAlways: Boolean get() = getB("footAlways"); set(v) = putB("footAlways", v)
    var footSize: Int get() = getI("footSize", 8, 24); set(v) = putI("footSize", v.coerceIn(8, 24))
    /** Поля над и под строкой колонтитула, dp. */
    var footPad: Int get() = getI("footPad", 0, 16); set(v) = putI("footPad", v.coerceIn(0, 16))
    /** Отступ колонтитула от края экрана, dp: у каждого места свой. */
    var footTop: Int get() = getI("footTop", 0, 48); set(v) = putI("footTop", v.coerceIn(0, 48))
    var footBottom: Int get() = getI("footBottom", 0, 48); set(v) = putI("footBottom", v.coerceIn(0, 48))
    var footBold: Boolean get() = getB("footBold"); set(v) = putB("footBold", v)
    var footLine: FootLine get() = enumOf("footLine"); set(v) { sp.edit().putString("footLine", v.name).apply() }
    var foot: List<FootPart>
        get() = FootPart.parse(sp.getString("foot", null) ?: BooksFile.READING_DEFAULTS.getValue("foot") as String)
        set(v) { sp.edit().putString("foot", FootPart.join(v)).apply() }
    var headerTold: Boolean get() = getB("headerTold"); set(v) = putB("headerTold", v)
    /** Движение вниз посередине прячет кнопки внизу, вверх возвращает. */
    var swipePanel: Boolean get() = getB("swipePanel"); set(v) = putB("swipePanel", v)
    /** "Читать отсюда" начинает с самого слова, а не с начала его предложения. */
    var readFromWord: Boolean get() = getB("readFromWord"); set(v) = putB("readFromWord", v)
    var swipeUp: Boolean get() = getB("swipeUp"); set(v) = putB("swipeUp", v)
    /** Боковая полоса - такая доля ширины страницы: 3 - треть, 4 - четверть. */
    var tapEdge: Int get() = getI("tapEdge", 3, 4); set(v) = putI("tapEdge", v)
    /** Левая полоса листает вперед, правая назад (для левши); только с [TapSides.TURN]. */
    var tapZonesMirrored: Boolean get() = getB("tapZonesMirrored"); set(v) = putB("tapZonesMirrored", v)

    /** Значения с учетом [large]: их берет верстка. */
    val effFontSizeSp: Float get() = if (large) maxOf(fontSizeSp, 28f) else fontSizeSp
    val effLineSpacing: Float get() = if (large) maxOf(lineSpacing, 1.4f) else lineSpacing
    val effBold: Boolean get() = bold || large

    fun resolveTypeface(): Typeface = when (val t = typeface) {
        "serif" -> SystemType.serif(ctx)
        "sans" -> Typeface.SANS_SERIF
        "mono" -> SystemType.mono(ctx)
        else -> synchronized(fonts) { fonts.getOrPut(t) { try { Typeface.createFromFile(File(t)) } catch (e: Exception) { SystemType.serif(ctx) } } }
    }
    /** Под этим путем теперь другой файл. */
    fun forgetTypeface(path: String) { synchronized(fonts) { fonts.remove(path) } }
    private companion object { val fonts = HashMap<String, Typeface>() }
}

/** Цвет метки сноски и контура подсветки: [c] темнеет на светлом фоне и светлеет на темном, пока контраст с [bg] не
 *  достигнет [min] (4.5; у CONTRAST метки черные, 7). Заливка подсветки остается исходным цветом пресета. */
fun readableColor(c: Int, bg: Int, min: Double = 4.5): Int {
    val toward = if (darkBg(bg)) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
    var out = c
    for (i in 1..20) {
        if (contrast(out, bg) >= min) return out
        out = blend(c, toward, i / 20f)
    }
    return toward
}

/** Белое на фоне [bg] виднее черного: у средних цветов граница далеко не посередине. */
fun darkBg(bg: Int): Boolean = luminance(bg) < 0.179

/** WCAG: чистая арифметика, без android.graphics.Color (в unit-тестах он заглушка). */
fun luminance(c: Int): Double {
    fun ch(v: Int): Double { val x = v / 255.0; return if (x <= 0.03928) x / 12.92 else Math.pow((x + 0.055) / 1.055, 2.4) }
    return 0.2126 * ch((c shr 16) and 255) + 0.7152 * ch((c shr 8) and 255) + 0.0722 * ch(c and 255)
}

fun contrast(a: Int, b: Int): Double {
    val la = luminance(a); val lb = luminance(b)
    return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
}

internal fun blend(a: Int, b: Int, t: Float): Int {
    fun m(sh: Int) = (((a shr sh) and 255) * (1 - t) + ((b shr sh) and 255) * t).toInt()
    return (0xFF shl 24) or (m(16) shl 16) or (m(8) shl 8) or m(0)
}

/** День или ночь у приложения, без темы самого экрана. */
fun Context.systemNight() = when (AppCompatDelegate.getDefaultNightMode()) {
    AppCompatDelegate.MODE_NIGHT_YES -> true
    AppCompatDelegate.MODE_NIGHT_NO -> false
    else -> applicationContext.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
}



/** Во сколько раз темнее делать окно. Меньше 1 только у тестов: прогон ночью не должен светить на всю комнату. */
@VisibleForTesting internal var glow = 1f

/** Яркость окна из [p]; темнее минимума - все окно вместе с шапкой и кнопками. */
fun Window.bright(p: ReadingPrefs, b: Float = p.brightness) {
    attributes = attributes.apply { screenBrightness = if (b <= -1f) WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE else (b * glow).coerceAtLeast(0.01f) }
    decorView.dim(p, b)
}

/** Затемнение окна целиком. Цвета множатся, а не закрываются черным: у окон с прозрачными краями не видно темного прямоугольника. */
fun View.dim(p: ReadingPrefs, b: Float = p.brightness) {
    val a = p.dimAlpha(b)
    if (a == 0) { if (layerType != View.LAYER_TYPE_NONE) setLayerType(View.LAYER_TYPE_NONE, null); return }
    val k = 255 - a
    setLayerType(View.LAYER_TYPE_HARDWARE, Paint().apply { colorFilter = LightingColorFilter(k shl 16 or (k shl 8) or k, 0) })
}

/** То же для только что открытого выпадающего меню: своего окна PopupMenu не отдает, до Android 10 оно остается ярким. */
fun dimPopup(p: ReadingPrefs) { if (Build.VERSION.SDK_INT >= 29) WindowInspector.getGlobalWindowViews().lastOrNull()?.dim(p) }
