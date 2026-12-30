package ru.kost.ruvoice

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.VisibleForTesting
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import ru.kost.ruvoice.reader.ColorDialog
import ru.kost.ruvoice.reader.Paper
import ru.kost.ruvoice.reader.ReaderTheme
import ru.kost.ruvoice.reader.contrast
import java.lang.ref.WeakReference

/** Свои цвета и картинка настроек, библиотеки и меню ([UiLook], [UiColors]). Выбранное действует сразу: экран перестраивается с новым видом. */
class UiColorsActivity : AppCompatActivity() {
    private lateinit var rows: LinearLayout
    private lateinit var sample: UiSample
    private lateinit var note: TextView
    /** Какой набор правят: он может быть и не тот, что сейчас на экране. */
    private var night = false
    /** Строка, которую меняли: после перестройки экрана чтец возвращается к ней. */
    private var pressed = 0
    @VisibleForTesting internal var dialog: android.app.Dialog? = null
    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { if (it != null) addPicture(it, night) }

    override fun attachBaseContext(base: Context) = super.attachBaseContext(UiLook.attach(this, base, UiLook.By.ENGINE))

    override fun onCreate(savedInstanceState: Bundle?) {
        UiLook.paint(this)
        super.onCreate(savedInstanceState)
        UiLook.edges(this)
        setContentView(R.layout.activity_ui_colors)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { v, insets ->
            insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()).let { v.setPadding(it.left, it.top, it.right, it.bottom) }
            insets
        }
        findViewById<MaterialToolbar>(R.id.toolbar).run { setNavigationOnClickListener { finish() }; wholeTitle() }
        night = savedInstanceState?.getBoolean("night") ?: (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK == android.content.res.Configuration.UI_MODE_NIGHT_YES)
        pressed = savedInstanceState?.getInt("pressed") ?: 0
        last = WeakReference(this)
        rows = findViewById(R.id.rows); sample = UiSample(this); note = TextView(this, null, 0, R.style.SectionHint).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        fill()
        if (pressed != 0) rows.post { rows.findViewById<View>(pressed)?.run { requestFocus(); performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null) } }
    }

    override fun onSaveInstanceState(out: Bundle) { super.onSaveInstanceState(out); out.putBoolean("night", night); out.putInt("pressed", pressed) }
    override fun onDestroy() { dialog?.dismiss(); super.onDestroy() }

    private fun change(row: Int, to: UiLook.Set, mode: Int = App.nightMode(this)) {
        pressed = row; UiLook.put(this, to); if (mode != App.nightMode(this)) App.setNightMode(this, mode)
        if (!UiLook.refresh(this)) fill()
    }

    // --- строки ---

    private fun section(title: Int) = rows.addView(TextView(this, null, 0, R.style.Section).apply { setText(title); asHeading() })
    private fun row(layout: Int, title: Int) = layoutInflater.inflate(layout, rows, false).also { rows.addView(it); it.id = title; it.findViewById<TextView>(R.id.title).setText(title) }
    private fun pick(title: Int, value: String, color: Int? = null, press: () -> Unit) = row(R.layout.item_picker, title).run {
        asButton(); clickLabel(getString(R.string.ps_change)); setOnClickListener { press() }
        findViewById<TextView>(R.id.hint).run {
            text = value
            if (color != null) {
                val d = resources.displayMetrics.density; val side = (20 * d).toInt()
                setCompoundDrawablesRelative(GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color); setStroke(d.toInt().coerceAtLeast(1), android.graphics.Color.GRAY); setBounds(0, 0, side, side) }, null, null, null)
                compoundDrawablePadding = (8 * d).toInt()
            }
        }
    }
    private fun choice(title: Int, names: List<Int>, at: Int, set: (Int) -> Unit) = pick(title, getString(names[at])) { ask(title, names, at, set) }
    private fun ask(title: Int, names: List<Int>, at: Int, set: (Int) -> Unit) {
        dialog = MaterialAlertDialogBuilder(this).setTitle(title).setSingleChoiceItems(names.map { getString(it) }.toTypedArray(), at) { d, i -> d.dismiss(); set(i) }.setNegativeButton(R.string.cancel, null).show()
    }
    private fun toggle(title: Int, hint: Int, on: Boolean, set: (Boolean) -> Unit) = row(R.layout.item_rule, title).run {
        findViewById<TextView>(R.id.hint).setText(hint); val sw = findViewById<MaterialSwitch>(R.id.toggle); asSwitchRow(sw); sw.isChecked = on
        sw.setOnCheckedChangeListener { _, v -> set(v) }
    }
    private fun button(title: Int, press: () -> Unit) = rows.addView(MaterialButton(this, null, com.google.android.material.R.attr.borderlessButtonStyle).apply { setText(title); id = title; setOnClickListener { press() } })

    private fun fill() {
        val s = UiLook.get(this); val own = s.theme == ReaderTheme.OWN && !s.likeBook; val top = findViewById<LinearLayout>(R.id.top)
        rows.removeAllViews(); top.removeAllViews()
        // стоя образец не уезжает с экрана, лежа и с крупным шрифтом едет вместе со строками
        if (own) resources.configuration.run { if (screenHeightDp >= 560 && fontScale <= 1.3f) top else rows }.run { addView(sample); addView(note) }

        if (UiLook.canOwn) toggle(R.string.uc_own, R.string.uc_own_hint, own) { on -> change(R.string.uc_own, s.copy(theme = if (on) ReaderTheme.OWN else null, likeBook = false)) }
        else rows.addView(TextView(this, null, 0, R.style.SectionHint).apply { setText(R.string.uc_old) })
        choice(R.string.uc_always, listOf(R.string.uc_always_page, R.string.uc_always_mine), if (s.always) 1 else 0) { change(R.string.uc_always, s.copy(always = it == 1)) }
        if (own) {
            val modes = listOf(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM, AppCompatDelegate.MODE_NIGHT_NO, AppCompatDelegate.MODE_NIGHT_YES)
            choice(R.string.uc_when, listOf(R.string.uc_when_system, R.string.uc_when_day, R.string.uc_when_night), modes.indexOf(App.nightMode(this)).coerceAtLeast(0)) { if (it > 0) night = it == 2; change(R.string.uc_when, s, modes[it]) }
        }
        section(R.string.uc_set)
        choice(R.string.uc_edit, listOf(R.string.uc_edit_day, R.string.uc_edit_night), if (night) 1 else 0) { night = it == 1; pressed = R.string.uc_edit; fill() }
        if (own) colors(s)
        picture(s)
    }

    private fun colors(s: UiLook.Set) {
        val c = s.own(night); sample.show(c)
        note.text = c.faint().let { if (it.isEmpty()) getString(R.string.uc_fine) else getString(R.string.uc_faint, it.joinToString(", ") { p -> getString(p.label).lowercase(uiLocale) }) }
        pick(R.string.uc_from, getString(R.string.uc_from_hint)) {
            val all = listOf(ReaderTheme.WHITE, *UiLook.THEMES.toTypedArray()).filter { it.dark == night }
            ask(R.string.uc_from, all.map { it.label }, -1) { change(R.string.uc_from, s.with(UiColors.of(night, all[it]))) }
        }
        for (p in UiPart.entries) {
            val name = ColorDialog.name(this, c[p])
            pick(p.label, if (p in c.chosen) name else getString(R.string.uc_auto, name), c[p]) {
                dialog = ColorDialog(this, p.label, c[p], { v, x -> preview(v, c.with(p, x), p) }, { change(p.label, s.with(c.with(p, null))) }.takeIf { p in c.chosen }) { change(p.label, s.with(c.with(p, it))) }.dialog
            }
        }
        button(R.string.uc_reset) {
            dialog = MaterialAlertDialogBuilder(this).setTitle(if (night) R.string.uc_reset_night else R.string.uc_reset_day)
                .setPositiveButton(R.string.ps_reset_do) { _, _ -> change(R.string.uc_reset, s.with(UiColors(night, emptyMap()))) }.setNegativeButton(R.string.cancel, null).show()
        }
    }

    /** Образец в окне цвета: меняемое [p] вместе с парой, текст на своем фоне или фон со своим текстом. */
    private fun preview(v: TextView, c: UiColors, p: UiPart): String {
        val text = if (p.on != null) p else UiPart.entries.firstOrNull { it.on == p }; val bg = text?.on ?: UiPart.BG
        v.setText(p.label); v.setBackgroundColor(c[bg]); v.setTextColor(c[text ?: UiPart.TEXT])
        if (text == null) { v.background = GradientDrawable().apply { setColor(if (p == UiPart.ERROR_BOX) c[p] else c[UiPart.BG]); setStroke((3 * resources.displayMetrics.density).toInt(), c[p]) }; return "" }
        return getString(if (contrast(c[text], c[bg]) < 4.5) R.string.ps_own_faint else R.string.ps_own_fine)
    }

    // --- картинка ---

    private fun picture(s: UiLook.Set) {
        section(R.string.uc_picture)
        val there = Paper.file(UiLook.pictures(this), s.picture(night)) != null
        fun find() { rows.picks { picker.launch(arrayOf("image/*")) } }
        fun put(name: String) = if (night) s.copy(picNight = name) else s.copy(picDay = name)
        pick(if (night) R.string.uc_pic_night else R.string.uc_pic_day, getString(if (there) R.string.ps_paper_own else R.string.ps_warn_none)) {
            if (!there) find() else dialog = MaterialAlertDialogBuilder(this).setTitle(R.string.uc_picture).setItems(arrayOf(getString(R.string.ps_warn_none), getString(R.string.ps_paper_pick))) { _, i ->
                if (i == 1) find() else change(R.string.uc_picture, put(""))
            }.setNegativeButton(R.string.cancel, null).show()
        }
        rows.addView(TextView(this, null, 0, R.style.RowHint).apply { setText(R.string.uc_picture_hint) })
        if (!there) return
        row(R.layout.item_slider, R.string.ps_paper_veil).run {
            fun percent(x: Float) = getString(R.string.books_percent, x.toInt())
            val v = findViewById<Slider>(R.id.slider); val value = findViewById<TextView>(R.id.value); v.valueFrom = 0f; v.valueTo = 95f; v.stepSize = 5f; v.value = (s.picVeil / 5 * 5).toFloat()
            v.contentDescription = getString(R.string.ps_paper_veil); v.spoken(::percent); value.text = percent(v.value)
            // экран строится заново, поэтому не на каждый шаг: палец отпустили или прошло полсекунды
            val save = Runnable { change(R.string.ps_paper_veil, UiLook.get(context).copy(picVeil = v.value.toInt())) }
            v.addOnChangeListener { _, x, _ -> value.text = percent(x); v.removeCallbacks(save); v.postDelayed(save, 500) }
            for ((id, name, by) in listOf(Triple(R.id.less, R.string.ps_less, -5), Triple(R.id.greater, R.string.ps_greater, 5))) findViewById<View>(id).run {
                contentDescription = getString(name, getString(R.string.ps_paper_veil)); setOnClickListener { v.value = (v.value + by).coerceIn(0f, 95f); announceForAccessibility(percent(v.value)) }
            }
            (this as ViewGroup).addView(TextView(context, null, 0, R.style.RowHint).apply { setText(R.string.ps_paper_veil_hint) })
        }
        toggle(R.string.ps_paper_tile, R.string.ps_paper_tile_hint, s.picTile) { change(R.string.ps_paper_tile, s.copy(picTile = it)) }
    }

    @VisibleForTesting internal fun addPicture(uri: Uri, night: Boolean) {
        val app = applicationContext
        Paper.queue {
            val r = runCatching {
                val s = UiLook.get(app); val name = Paper.add(app, UiLook.pictures(app), uri, setOf(s.picDay, s.picNight))
                UiLook.put(app, UiLook.get(app).let { if (night) it.copy(picNight = name) else it.copy(picDay = name) })
            }
            // экран за это время могли повернуть или закрыть
            Handler(Looper.getMainLooper()).post { last?.get()?.takeIf { !it.isDestroyed }?.run { r.onSuccess { if (!UiLook.refresh(this)) fill() }.onFailure { snack(rows, errorText(it)) } } }
        }
    }

    private companion object { var last: WeakReference<UiColorsActivity>? = null }
}
