package ru.kost.ruvoice.reader

import android.content.Context
import android.graphics.Typeface
import java.io.File

/** Настройки чтения (prefs "reading"). Значения читаются при каждой верстке, поэтому после смены нужен relayout. */
class ReadingPrefs(ctx: Context) {
    val ctx: Context = ctx.applicationContext
    private val sp = this.ctx.getSharedPreferences("reading", Context.MODE_PRIVATE)

    var fontSizeSp: Float get() = sp.getFloat("fontSizeSp", 20f); set(v) { sp.edit().putFloat("fontSizeSp", v).apply() }
    /** "serif" | "sans" | "mono" | путь к ttf в filesDir/fonts */
    var typeface: String get() = sp.getString("typeface", "serif") ?: "serif"; set(v) { sp.edit().putString("typeface", v).apply() }
    var lineSpacing: Float get() = sp.getFloat("lineSpacing", 1.15f); set(v) { sp.edit().putFloat("lineSpacing", v).apply() }
    var paraSpacingEm: Float get() = sp.getFloat("paraSpacingEm", 0.3f); set(v) { sp.edit().putFloat("paraSpacingEm", v).apply() }
    var marginDp: Int get() = sp.getInt("marginDp", 16); set(v) { sp.edit().putInt("marginDp", v).apply() }
    var redLineEm: Float get() = sp.getFloat("redLineEm", 1.5f); set(v) { sp.edit().putFloat("redLineEm", v).apply() }
    var justify: Boolean get() = sp.getBoolean("justify", true); set(v) { sp.edit().putBoolean("justify", v).apply() }
    var hyphenate: Boolean get() = sp.getBoolean("hyphenate", true); set(v) { sp.edit().putBoolean("hyphenate", v).apply() }
    /** Не оставлять первую строку абзаца одну внизу страницы и последнюю одну вверху. */
    var widows: Boolean get() = sp.getBoolean("widows", true); set(v) { sp.edit().putBoolean("widows", v).apply() }
    var night: Boolean get() = sp.getBoolean("night", false); set(v) { sp.edit().putBoolean("night", v).apply() }

    fun resolveTypeface(): Typeface = when (val t = typeface) {
        "serif" -> Typeface.SERIF
        "sans" -> Typeface.SANS_SERIF
        "mono" -> Typeface.MONOSPACE
        else -> synchronized(fonts) { fonts.getOrPut(t) { try { Typeface.createFromFile(File(t)) } catch (e: Exception) { Typeface.SERIF } } }
    }
    private companion object { val fonts = HashMap<String, Typeface>() }
}
