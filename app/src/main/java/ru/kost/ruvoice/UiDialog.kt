package ru.kost.ruvoice

import android.content.Intent
import android.text.SpannableString
import android.text.style.LocaleSpan
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.core.widget.NestedScrollView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import ru.kost.ruvoice.reader.Fonts
import ru.kost.ruvoice.reader.ReaderTheme
import java.util.Locale

/** «Язык и тема»: из меню настроек движка и из настроек плеера. Применяется по кнопке, не по выбору - смена языка или темы пересоздаёт окно,
 * диалог на полпути закрылся бы. */
fun AppCompatActivity.showUiDialog(): androidx.appcompat.app.AlertDialog {
    val pad = (24 * resources.displayMetrics.density).toInt()
    val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad / 3, pad, 0) }
    val syncs = ArrayList<() -> Unit>(); val sync = { syncs.forEach { it() } }
    fun row(layout: Int, title: Int) = layoutInflater.inflate(layout, box, false).also { box.addView(it); it.id = title; it.findViewById<TextView>(R.id.title).setText(title) }
    fun choice(title: Int, names: List<CharSequence>, on: () -> Boolean = { true }, at: () -> Int, set: (Int) -> Unit) = row(R.layout.item_picker, title).run {
        asButton(); clickLabel(getString(R.string.ps_change)); val value = findViewById<TextView>(R.id.hint)
        syncs += { value.text = names[at()]; isEnabled = on(); alpha = if (on()) 1f else 0.4f }
        setOnClickListener {
            if (on()) MaterialAlertDialogBuilder(this@showUiDialog).setTitle(title).setSingleChoiceItems(names.toTypedArray(), at()) { d, i -> d.dismiss(); set(i); sync() }.setNegativeButton(R.string.cancel, null).show()
        }
    }
    val was = UiLook.get(this); var now = was; val night = App.nightMode(this); var newNight = night

    // название языка - с его локалью: TalkBack прочтёт «中文» китайским голосом, а не голосом системы
    val tags = listOf("", "ru", "en", "zh")
    val langs = listOf(R.string.ui_language_system, R.string.ui_language_ru, R.string.ui_language_en, R.string.ui_language_zh).mapIndexed { i, name ->
        SpannableString(getString(name)).apply { if (i > 0) setSpan(LocaleSpan(Locale.forLanguageTag(tags[i])), 0, length, 0) }
    }
    val lang = tags.indexOf(AppCompatDelegate.getApplicationLocales().toLanguageTags().substringBefore('-')).coerceAtLeast(0); var newLang = lang
    choice(R.string.ui_language, langs, at = { newLang }) { newLang = it }

    val modes = listOf(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM, AppCompatDelegate.MODE_NIGHT_NO, AppCompatDelegate.MODE_NIGHT_YES)
    val themes = (listOf(R.string.ui_theme_system, R.string.ui_theme_light, R.string.ui_theme_dark) + UiLook.THEMES.map { it.label } + listOf(R.string.uc_own).filter { UiLook.canOwn }).map { getString(it) }
    choice(R.string.ui_theme, themes, { !now.likeBook }, { now.theme?.let { 3 + if (it == ReaderTheme.OWN) UiLook.THEMES.size else UiLook.THEMES.indexOf(it) } ?: modes.indexOf(newNight).coerceAtLeast(0) }) { i ->
        if (i == 3 + UiLook.THEMES.size) { now = now.copy(theme = ReaderTheme.OWN); return@choice }   // день и ночь у своих цветов выбирают на их экране
        now = now.copy(theme = UiLook.THEMES.getOrNull(i - 3)); newNight = modes.getOrNull(i) ?: if (now.theme!!.dark) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
    }
    row(R.layout.item_rule, R.string.ui_like_book).run {
        findViewById<TextView>(R.id.hint).setText(R.string.ui_like_book_hint)
        val sw = findViewById<MaterialSwitch>(R.id.toggle); asSwitchRow(sw); sw.isChecked = now.likeBook
        sw.setOnCheckedChangeListener { _, on -> now = now.copy(likeBook = on); sync() }
    }
    choice(R.string.ui_accent, UiLook.ACCENTS.map { getString(it) }, at = { now.accent }) { now = now.copy(accent = it) }

    val fonts = listOf("" to getString(R.string.ui_font_system), "serif" to getString(R.string.ps_font_serif)) + Fonts.list(Fonts.dir(this)).map { it.path to Fonts.name(it.path) }
    choice(R.string.ps_font, fonts.map { it.second }, at = { fonts.indexOfFirst { it.first == now.font }.coerceAtLeast(0) }) { now = now.copy(font = fonts[it].first) }

    row(R.layout.item_slider, R.string.ui_size).run {
        fun percent(x: Float) = getString(R.string.books_percent, x.toInt())
        val s = findViewById<Slider>(R.id.slider); val value = findViewById<TextView>(R.id.value)
        s.valueFrom = UiLook.SIZE_MIN.toFloat(); s.valueTo = UiLook.SIZE_MAX.toFloat(); s.stepSize = UiLook.SIZE_STEP.toFloat(); s.value = (now.size / UiLook.SIZE_STEP * UiLook.SIZE_STEP).toFloat()
        s.contentDescription = getString(R.string.ui_size); s.spoken(::percent); value.text = percent(s.value)
        s.addOnChangeListener { _, x, _ -> value.text = percent(x); now = now.copy(size = x.toInt()) }
        for ((id, name, by) in listOf(Triple(R.id.less, R.string.ps_less, -UiLook.SIZE_STEP), Triple(R.id.greater, R.string.ps_greater, UiLook.SIZE_STEP))) findViewById<View>(id).run {
            contentDescription = getString(name, getString(R.string.ui_size))
            setOnClickListener { s.value = (s.value + by).coerceIn(s.valueFrom, s.valueTo); announceForAccessibility(percent(s.value)) }
        }
        (this as ViewGroup).addView(TextView(context, null, 0, R.style.RowHint).apply { setText(R.string.ui_size_hint) })
    }
    lateinit var d: androidx.appcompat.app.AlertDialog
    fun save() {
        // сначала язык: если тема пересоздаст окно раньше, смена языка до него не доходит (A32, Android 13)
        if (newLang != lang) AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(tags[newLang]))
        UiLook.put(this, now)
        App.setNightMode(this, newNight)
        UiLook.refresh(this)
    }
    row(R.layout.item_picker, R.string.uc_title).run {
        asButton(); findViewById<TextView>(R.id.hint).setText(R.string.uc_title_hint)
        setOnClickListener { save(); d.dismiss(); startActivity(Intent(context, UiColorsActivity::class.java)) }
    }
    sync()
    d = MaterialAlertDialogBuilder(this)
        .setTitle(R.string.ui_title)
        .setView(NestedScrollView(this).apply { addView(box) })
        .setPositiveButton(R.string.ui_apply) { _, _ -> save() }
        .setNegativeButton(R.string.cancel, null)
        .show()
    return d
}
