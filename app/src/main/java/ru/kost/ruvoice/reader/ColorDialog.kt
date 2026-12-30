package ru.kost.ruvoice.reader

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.SpannableString
import android.text.style.BackgroundColorSpan
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.EditText
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.annotation.VisibleForTesting
import androidx.appcompat.app.AlertDialog
import androidx.core.graphics.ColorUtils
import androidx.core.widget.NestedScrollView
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.Slider
import ru.kost.ruvoice.R
import ru.kost.ruvoice.UiColors
import ru.kost.ruvoice.spoken
import kotlin.math.roundToInt

/** Выбор цвета: готовые образцы, три ползунка и код. Сверху образец, каким все выйдет: его красит [look] и отвечает, хорошо ли видно; сливаться
 * цветам не запрещено, но об этом сказано. [auto] - "Подобрать самому", null - такого нет; [set] - "Готово". */
internal class ColorDialog(private val ctx: Context, title: Int, start: Int, private val look: (TextView, Int) -> String, auto: (() -> Unit)? = null, set: (Int) -> Unit) {
    /** Цвет своей темы страницы ([ReaderTheme.OWN]): образцом строка книги. */
    constructor(ctx: Context, prefs: ReadingPrefs, what: Part, set: (Int) -> Unit) :
        this(ctx, what.title, when (what) { Part.BG -> prefs.ownBg; Part.TEXT -> prefs.ownText; Part.MARK -> prefs.ownMark }, { v, c -> page(v, prefs, what, c) }, null, set)

    enum class Part(@StringRes val title: Int) { BG(R.string.ps_own_bg), TEXT(R.string.ps_own_text), MARK(R.string.ps_own_mark) }

    /** Выбранное. Образец точнее ползунков, поэтому цвет не считается из них обратно. */
    private var color = start
    private val d = ctx.resources.displayMetrics.density
    private val sample = TextView(ctx).apply {
        maxLines = 2; textSize = 20f; setPadding(dp(12), dp(10), dp(12), dp(10))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO   // то же словами говорит [note]
    }
    @VisibleForTesting internal val note = TextView(ctx, null, 0, R.style.SectionHint).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
    private val chips = ChipGroup(ctx).apply { isSingleSelection = true }
    private var filling = false
    private val code: EditText
    private val hue: Slider; private val satur: Slider; private val light: Slider
    val dialog: AlertDialog

    init {
        val rows = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(24), 0, dp(24), dp(8)); addView(chips) }
        for ((name, c) in COLORS) chips.addView((LayoutInflater.from(ctx).inflate(R.layout.item_chip, chips, false) as Chip).apply {
            id = View.generateViewId(); tag = c; setText(name); isChipIconVisible = true
            chipIcon = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(c); setStroke(dp(1), Color.GRAY); setSize(dp(18), dp(18)) }
            setOnClickListener { color = c; fill(); show() }
        })
        fun percent(v: Float) = ctx.getString(R.string.ps_bright_value, v.toInt())
        hue = slider(rows, R.string.ps_own_hue, 355f, 5f) { ctx.getString(R.string.ps_own_degrees, it.toInt()) }
        satur = slider(rows, R.string.ps_own_satur, 100f, 2f, ::percent)
        light = slider(rows, R.string.ps_own_light, 100f, 2f, ::percent)
        code = LayoutInflater.from(ctx).inflate(R.layout.item_hex, rows, false).also(rows::addView).findViewById(R.id.hex)
        fill(); show()
        code.doAfterTextChanged { s -> if (!filling) UiColors.hex(s.toString())?.let { color = it; fill(typed = true); show() } }
        val view = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            // лежа и с крупным шрифтом образец едет вместе с ползунками: иначе им не осталось бы места
            val low = ctx.resources.configuration.run { screenHeightDp < 360 + 120 * fontScale }; var at = 0
            fun side(v: View) = (if (low) rows else this).addView(v, if (low) at++ else -1, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { if (!low) { marginStart = dp(24); marginEnd = dp(24) }; topMargin = dp(8) })
            side(sample); side(note)
            addView(NestedScrollView(ctx).apply { addView(rows) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        dialog = MaterialAlertDialogBuilder(ctx).setTitle(title).setView(view)
            .setPositiveButton(R.string.ps_done) { _, _ -> set(color) }.setNegativeButton(R.string.cancel, null)
            .apply { if (auto != null) setNeutralButton(R.string.uc_auto_do) { _, _ -> auto() } }.show()
        dialog.keepButtons()
    }

    private fun dp(v: Int) = (v * d).roundToInt()

    private fun slider(rows: LinearLayout, title: Int, to: Float, step: Float, format: (Float) -> String): Slider {
        val v = LayoutInflater.from(ctx).inflate(R.layout.item_slider, rows, false); rows.addView(v)
        val s = v.findViewById<Slider>(R.id.slider); val value = v.findViewById<TextView>(R.id.value)
        s.tag = title
        v.findViewById<TextView>(R.id.title).setText(title)
        v.findViewById<TitleValue>(R.id.head).widest = value.paint.measureText(format(to))
        s.contentDescription = ctx.getString(title); s.spoken { format(it) }
        s.valueFrom = 0f; s.valueTo = to; s.stepSize = step; s.value = 0f; value.text = format(0f)
        s.addOnChangeListener { _, x, _ ->
            value.text = format(x)
            if (!filling) { color = Color.HSVToColor(floatArrayOf(hue.value, satur.value / 100, light.value / 100)); spell(); show() }
        }
        for ((id, name, by) in listOf(Triple(R.id.less, R.string.ps_less, -step), Triple(R.id.greater, R.string.ps_greater, step))) v.findViewById<View>(id).run {
            contentDescription = ctx.getString(name, ctx.getString(title))
            setOnClickListener { s.value = snap(s.value + by, 0f, to, step); announceForAccessibility(format(s.value)) }
        }
        return s
    }

    private fun spell() { val was = filling; filling = true; code.setText("#%06X".format(color and 0xFFFFFF)); filling = was }
    /** [typed] - код пишут прямо сейчас, трогать его нельзя. */
    private fun fill(typed: Boolean = false) {
        val hsv = FloatArray(3).also { Color.colorToHSV(color, it) }
        filling = true
        hue.value = snap(hsv[0], 0f, 355f, 5f); satur.value = snap(hsv[1] * 100, 0f, 100f, 2f); light.value = snap(hsv[2] * 100, 0f, 100f, 2f); if (!typed) spell()
        filling = false
    }

    private fun show() {
        for (i in 0 until chips.childCount) (chips.getChildAt(i) as Chip).let { it.isChecked = it.tag == color }
        val say = look(sample, color)
        if (note.text.toString() != say) note.text = say   // чтец говорит, только когда стало иначе
        note.visibility = if (say.isEmpty()) View.GONE else View.VISIBLE
    }

    companion object {
        private fun page(v: TextView, prefs: ReadingPrefs, what: Part, color: Int): String {
            val ctx = v.context; val b = if (what == Part.BG) color else prefs.ownBg; val text = if (what == Part.TEXT) color else prefs.ownText
            v.setBackgroundColor(b); v.setTextColor(text)
            val line = ctx.getString(R.string.ps_sample).substringBefore('\n'); val word = line.split(' ').take(3).joinToString(" ")
            v.text = SpannableString(line).apply { setSpan(BackgroundColorSpan(ColorUtils.setAlphaComponent(if (what == Part.MARK) color else prefs.ownMark, Marking.NORMAL.word)), 0, word.length, 0) }
            return if (what == Part.MARK) markNote(ctx, color, b) else textNote(ctx, text, b)
        }

        internal val COLORS = listOf(
            R.string.ps_color_white to 0xFFFFFFFF.toInt(), R.string.ps_color_paper to ReaderTheme.PAPER.bg, R.string.ps_color_sepia to ReaderTheme.SEPIA.bg,
            R.string.ps_color_mint to 0xFFE3F1E0.toInt(), R.string.ps_color_sky to 0xFFDFEDF7.toInt(), R.string.ps_color_light_gray to 0xFFD6D6D6.toInt(),
            R.string.ps_color_yellow to 0xFFFFFF00.toInt(), R.string.reader_hl_amber to HIGHLIGHT_COLORS[1], R.string.reader_hl_green to HIGHLIGHT_COLORS[2],
            R.string.reader_hl_blue to HIGHLIGHT_COLORS[3], R.string.reader_hl_red to HIGHLIGHT_COLORS[4], R.string.ps_color_brown to ReaderTheme.SEPIA.text,
            R.string.ps_color_dark_gray to ReaderTheme.GRAY.bg, R.string.ps_color_night to 0xFF14213A.toInt(), R.string.ps_color_almost_black to ReaderTheme.PAPER.text, R.string.ps_color_black to 0xFF000000.toInt())

        /** Название образца, у прочих цветов - код. */
        fun name(ctx: Context, c: Int): String = COLORS.firstOrNull { it.second == c }?.let { ctx.getString(it.first) } ?: ctx.getString(R.string.ps_own_other, "#%06X".format(c and 0xFFFFFF))

        /** 4,5 - граница WCAG для обычного текста. */
        fun textNote(ctx: Context, text: Int, bg: Int): String = ctx.getString(if (contrast(text, bg) < 4.5) R.string.ps_own_faint else R.string.ps_own_fine)
        /** Заливка полупрозрачная, поэтому близкий к фону цвет на странице пропадает совсем. */
        fun markNote(ctx: Context, mark: Int, bg: Int): String = if (contrast(mark, bg) < 1.5) ctx.getString(R.string.ps_own_mark_faint) else ""
    }
}
