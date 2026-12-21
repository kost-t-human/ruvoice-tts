package ru.kost.ruvoice.reader

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Typeface
import android.text.Layout
import androidx.annotation.StringRes
import ru.kost.ruvoice.R
import java.io.File

/** Тема страницы. [accent] 0 - акцент берется из Material (день/ночь по [dark]). [outline]: подсветка читаемого
 *  контуром вместо заливки (CONTRAST, без серого). */
enum class ReaderTheme(@StringRes val label: Int, val bg: Int, val text: Int, val dark: Boolean, val accent: Int = 0, val outline: Boolean = false) {
    WHITE(R.string.reader_theme_white, 0xFFFFFFFF.toInt(), 0xFF1B1B1B.toInt(), false),
    PAPER(R.string.reader_theme_paper, 0xFFFAF7F0.toInt(), 0xFF1B1B1B.toInt(), false),
    SEPIA(R.string.reader_theme_sepia, 0xFFF1E4C8.toInt(), 0xFF4B3A26.toInt(), false),
    GRAY(R.string.reader_theme_gray, 0xFF3A3A3C.toInt(), 0xFFD6D6D6.toInt(), true),
    BLACK(R.string.reader_theme_black, 0xFF000000.toInt(), 0xFFC8C8C8.toInt(), true),
    /** День или ночь по системе: цвета PAPER или BLACK, см. [resolve]. */
    SYSTEM(R.string.reader_theme_system, 0xFFFAF7F0.toInt(), 0xFF1B1B1B.toInt(), false),
    /** Крупно: 28 sp, межстрочный 1.4, жирнее (см. ReadingPrefs.eff*). */
    LARGE(R.string.reader_theme_large, 0xFFFFFFFF.toInt(), 0xFF000000.toInt(), false),
    CONTRAST(R.string.reader_theme_contrast, 0xFFFFFFFF.toInt(), 0xFF000000.toInt(), false, accent = 0xFF000000.toInt(), outline = true);

    fun resolve(systemNight: Boolean): ReaderTheme = if (this == SYSTEM) (if (systemNight) BLACK else PAPER) else this
}

/** Пресеты цвета подсветки читаемого. 0 - как в теме (акцент Material, у CONTRAST черный). */
val HIGHLIGHT_COLORS = intArrayOf(0, 0xFFE0A100.toInt(), 0xFF2E9D4F.toInt(), 0xFF3F7FD6.toInt(), 0xFFD6485B.toInt())
val HIGHLIGHT_LABELS = intArrayOf(R.string.reader_hl_theme, R.string.reader_hl_amber, R.string.reader_hl_green, R.string.reader_hl_blue, R.string.reader_hl_red)

enum class Hyphenation(@StringRes val label: Int, val frequency: Int) {
    NONE(R.string.reader_hyph_none, Layout.HYPHENATION_FREQUENCY_NONE),
    NORMAL(R.string.reader_hyph_normal, Layout.HYPHENATION_FREQUENCY_NORMAL),
    FULL(R.string.reader_hyph_full, Layout.HYPHENATION_FREQUENCY_FULL)
}

/** Применяет хозяин экрана чтения (план 5). */
enum class ScreenOrientation { SYSTEM, PORTRAIT, LANDSCAPE, LOCKED }
enum class KeepScreenOn { WHILE_READING, ALWAYS, NEVER }

/** Настройки чтения (prefs "reading"). Значения читаются при каждой верстке, поэтому после смены нужен relayout.
 *  Диапазоны зажимаются при записи. Яркость окна, ориентацию, keepScreenOn и кнопки громкости применяет хозяин. */
class ReadingPrefs internal constructor(private val appCtx: Context?, private val sp: SharedPreferences) {
    constructor(ctx: Context) : this(ctx.applicationContext, ctx.applicationContext.getSharedPreferences("reading", Context.MODE_PRIVATE))

    val ctx: Context get() = appCtx!!  // null только в unit-тестах, где контекст не нужен

    private fun putF(k: String, v: Float) = sp.edit().putFloat(k, v).apply()
    private fun putI(k: String, v: Int) = sp.edit().putInt(k, v).apply()
    private fun putB(k: String, v: Boolean) = sp.edit().putBoolean(k, v).apply()
    private inline fun <reified E : Enum<E>> enumOf(k: String, d: E): E = sp.getString(k, null)?.let { n -> enumValues<E>().firstOrNull { it.name == n } } ?: d

    var fontSizeSp: Float get() = sp.getFloat("fontSizeSp", 20f); set(v) = putF("fontSizeSp", v.coerceIn(12f, 64f))
    /** "serif" | "sans" | "mono" | путь к ttf в filesDir/fonts */
    var typeface: String get() = sp.getString("typeface", "serif") ?: "serif"; set(v) { sp.edit().putString("typeface", v).apply() }
    var lineSpacing: Float get() = sp.getFloat("lineSpacing", 1.15f); set(v) = putF("lineSpacing", v.coerceIn(0.9f, 2f))
    var paraSpacingEm: Float get() = sp.getFloat("paraSpacingEm", 0.3f); set(v) = putF("paraSpacingEm", v.coerceIn(0f, 1f))
    /** Боковые поля. */
    var marginDp: Int get() = sp.getInt("marginDp", 16); set(v) = putI("marginDp", v.coerceIn(0, 64))
    var marginTopDp: Int get() = sp.getInt("marginTopDp", 16); set(v) = putI("marginTopDp", v.coerceIn(0, 64))
    var marginBottomDp: Int get() = sp.getInt("marginBottomDp", 16); set(v) = putI("marginBottomDp", v.coerceIn(0, 64))
    var redLineEm: Float get() = sp.getFloat("redLineEm", 1.5f); set(v) = putF("redLineEm", v.coerceIn(0f, 3f))
    var justify: Boolean get() = sp.getBoolean("justify", true); set(v) = putB("justify", v)
    var bold: Boolean get() = sp.getBoolean("bold", false); set(v) = putB("bold", v)
    /** Не оставлять первую строку абзаца одну внизу страницы и последнюю одну вверху. */
    var widows: Boolean get() = sp.getBoolean("widows", true); set(v) = putB("widows", v)

    /** Старый ключ hyphenate (Boolean): false -> NONE. */
    var hyphenation: Hyphenation
        get() {
            if (sp.contains("hyphenation") || !sp.contains("hyphenate")) return enumOf("hyphenation", Hyphenation.NORMAL)
            return if (sp.getBoolean("hyphenate", true)) Hyphenation.NORMAL else Hyphenation.NONE
        }
        set(v) { sp.edit().putString("hyphenation", v.name).apply() }

    /** Вместо старого night: true -> BLACK (ключ night переносится при первом чтении). */
    var theme: ReaderTheme
        get() {
            if (sp.contains("theme")) return enumOf("theme", ReaderTheme.PAPER)
            if (!sp.contains("night")) return ReaderTheme.PAPER
            val t = if (sp.getBoolean("night", false)) ReaderTheme.BLACK else ReaderTheme.PAPER
            sp.edit().putString("theme", t.name).remove("night").apply()
            return t
        }
        set(v) { sp.edit().putString("theme", v.name).apply() }

    /** Индекс в [HIGHLIGHT_COLORS]. */
    var highlightColor: Int get() = sp.getInt("highlightColor", 0).coerceIn(0, HIGHLIGHT_COLORS.size - 1)
        set(v) = putI("highlightColor", v.coerceIn(0, HIGHLIGHT_COLORS.size - 1))

    /** -1 по системе; 0.01..1 яркость окна (ставит хозяин); -0.6..0 (не включая) затемнение поверх страницы при
     *  минимуме яркости, как в AlReader. */
    var brightness: Float get() = sp.getFloat("brightness", -1f)
        set(v) = putF("brightness", if (v <= -1f) -1f else if (v < 0f) v.coerceAtLeast(-0.6f) else v.coerceIn(0.01f, 1f))

    /** Прозрачность черного слоя поверх страницы, 0 - слоя нет. Полной темноты нет: максимум 200 из 255. */
    fun dimAlpha(): Int = brightness.let { if (it < 0f && it > -1f) (-it / 0.6f * 200f).toInt().coerceAtLeast(1) else 0 }

    var orientation: ScreenOrientation get() = enumOf("orientation", ScreenOrientation.SYSTEM)
        set(v) { sp.edit().putString("orientation", v.name).apply() }
    var keepScreenOn: KeepScreenOn get() = enumOf("keepScreenOn", KeepScreenOn.WHILE_READING)
        set(v) { sp.edit().putString("keepScreenOn", v.name).apply() }
    /** Листание кнопками громкости, только когда книга не читается вслух. */
    var volumeKeysTurnPages: Boolean get() = sp.getBoolean("volumeKeysTurnPages", true); set(v) = putB("volumeKeysTurnPages", v)
    /** Левая треть листает вперед, правая назад (для левши). */
    var tapZonesMirrored: Boolean get() = sp.getBoolean("tapZonesMirrored", false); set(v) = putB("tapZonesMirrored", v)

    /** Значения с учетом темы LARGE (28 sp, межстрочный 1.4, жирнее): их берет верстка. */
    val effFontSizeSp: Float get() = if (theme == ReaderTheme.LARGE) 28f else fontSizeSp
    val effLineSpacing: Float get() = if (theme == ReaderTheme.LARGE) 1.4f else lineSpacing
    val effBold: Boolean get() = bold || theme == ReaderTheme.LARGE

    fun resolveTypeface(): Typeface = when (val t = typeface) {
        "serif" -> Typeface.SERIF
        "sans" -> Typeface.SANS_SERIF
        "mono" -> Typeface.MONOSPACE
        else -> synchronized(fonts) { fonts.getOrPut(t) { try { Typeface.createFromFile(File(t)) } catch (e: Exception) { Typeface.SERIF } } }
    }
    private companion object { val fonts = HashMap<String, Typeface>() }
}
