package ru.kost.ruvoice.reader

import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.hardware.Sensor
import android.hardware.SensorManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.TextPaint
import android.util.AttributeSet
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.VisibleForTesting
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.MenuItemCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.color.DynamicColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import com.google.android.material.tabs.TabLayout
import ru.kost.ruvoice.Packs
import ru.kost.ruvoice.Prefs
import ru.kost.ruvoice.R
import ru.kost.ruvoice.ScreenReaders
import ru.kost.ruvoice.SettingsActivity
import ru.kost.ruvoice.SileroModels
import ru.kost.ruvoice.Speaker
import ru.kost.ruvoice.Voices
import ru.kost.ruvoice.asButton
import ru.kost.ruvoice.asSwitchRow
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.book.Chapter
import ru.kost.ruvoice.book.Para
import ru.kost.ruvoice.book.ParaKind
import ru.kost.ruvoice.clickLabel
import ru.kost.ruvoice.errorText
import ru.kost.ruvoice.player.Ahead
import ru.kost.ruvoice.player.AheadJob
import ru.kost.ruvoice.player.BookFiles
import ru.kost.ruvoice.player.Haptics
import ru.kost.ruvoice.player.HeadsetAct
import ru.kost.ruvoice.player.HeadsetKey
import ru.kost.ruvoice.player.MotionListener
import ru.kost.ruvoice.player.NoVoiceException
import ru.kost.ruvoice.player.PlayerPrefs
import ru.kost.ruvoice.player.PlayerRules
import ru.kost.ruvoice.player.STIR_GAP_MS
import ru.kost.ruvoice.player.PlayerService
import ru.kost.ruvoice.say
import ru.kost.ruvoice.snack
import ru.kost.ruvoice.uiLocale
import ru.kost.ruvoice.wholeTitle
import java.io.File
import kotlin.concurrent.thread
import kotlin.math.roundToInt

/** Ближайшее к [v] значение, на которое ползунок может встать: с чужим он падает при разметке. */
internal fun snap(v: Float, from: Float, to: Float, step: Float): Float = (from + ((v - from) / step).roundToInt() * step).coerceIn(from, to)

/** Название и значение над ползунком: рядом, а если вместе не помещаются, значение под названием. */
class TitleValue(ctx: Context, attrs: AttributeSet?) : LinearLayout(ctx, attrs) {
    /** Ширина самого длинного значения: решать по нынешнему - строка прыгала бы под пальцем. */
    var widest = 0f
    override fun onMeasure(w: Int, h: Int) {
        val title = getChildAt(0) as TextView; val lp = title.layoutParams as LayoutParams
        val under = title.paint.measureText(title.text.toString()) + lp.marginEnd + widest > MeasureSpec.getSize(w)
        if (under != (orientation == VERTICAL)) {
            orientation = if (under) VERTICAL else HORIZONTAL
            lp.width = if (under) LayoutParams.MATCH_PARENT else 0; lp.weight = if (under) 0f else 1f
        }
        super.onMeasure(w, h)
    }
}

/**
 * Настройки плеера книг по вкладкам ([tabs]); у вида страницы сверху живой образец. Кнопки "Сохранить" нет, каждая строка пишет
 * свое значение сразу, и книга, которую сейчас читают вслух, берет его на ходу. Вкладка длиннее двух экранов прячет редкое под
 * "Дополнительно".
 */
class PlayerSettingsActivity : AppCompatActivity() {
    private val player by lazy { PlayerPrefs(this) }
    private val look by lazy { ReadingPrefs(this) }
    /** Держит плеер, пока экран открыт: после остановки таймером он выгрузился бы, и новый темп прошел бы мимо книги. */
    private val link by lazy { PlayerLink(applicationContext) }
    private val rows: LinearLayout by lazy { findViewById(R.id.rows) }
    private val main = Handler(Looper.getMainLooper())

    /** Вкладки и их строки. */
    private val tabs = listOf(R.string.ps_tab_voice to ::voiceRows, R.string.ps_tab_timer to ::timerRows, R.string.ps_tab_control to ::controlRows,
        R.string.ps_tab_text to ::textRows, R.string.ps_tab_screen to ::screenRows)
    private var tab = 0
    /** Вкладка про вид страницы: с образцом. */
    private val seen get() = tab >= 3
    /** Раскрыто ли "Дополнительно". */
    private var more = false
    /** Куда добавляются строки: сам список или блок "Дополнительно" под ним. */
    private lateinit var into: LinearLayout
    /** По одному на строку: показать нынешнее значение. Строки зависят друг от друга, поэтому после каждой правки все. */
    private val syncs = ArrayList<() -> Unit>()
    private var syncing = false
    @VisibleForTesting internal var dialog: Dialog? = null
        set(v) { field = v; v?.window?.decorView?.dim(look) }
    /** Датчик открытой пробы или измерения силы. */
    @VisibleForTesting internal var probe: MotionListener? = null

    private val fontPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { if (it != null) addFont(it) }

    /** Экран строится заново из-за темы: вернуть чтеца на ее строку. */
    private var themed = false
    override fun attachBaseContext(base: Context) { nightWithBook(base); super.attachBaseContext(base) }

    override fun onCreate(savedInstanceState: Bundle?) {
        DynamicColors.applyToActivityIfAvailable(this)
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_player_settings)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        findViewById<MaterialToolbar>(R.id.toolbar).run {
            setNavigationOnClickListener { finish() }
            wholeTitle()
            // словом: шестеренка в самих настройках ничего бы не сказала
            menu.add(0, R.id.engine_settings, 0, R.string.ps_engine).run {
                setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                MenuItemCompat.setContentDescription(this, getString(R.string.ps_synth))
                setOnMenuItemClickListener { startActivity(Intent(this@PlayerSettingsActivity, SettingsActivity::class.java)); true }
            }
        }
        savedInstanceState?.let { tab = it.getInt("tab"); more = it.getBoolean("more") }
        layOutSample()
        findViewById<TabLayout>(R.id.tabs).run {
            for ((i, t) in tabs.withIndex()) addTab(newTab().setText(t.first), i == tab)
            addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
                override fun onTabSelected(t: TabLayout.Tab) { tab = t.position; more = false; fill(); this@PlayerSettingsActivity.findViewById<View>(R.id.scroll).scrollTo(0, 0) }
                override fun onTabUnselected(t: TabLayout.Tab) {}
                override fun onTabReselected(t: TabLayout.Tab) {}
            })
        }
        fill()
        if (savedInstanceState?.getBoolean("themed") == true) focusRow(R.string.ps_theme)
    }

    override fun onSaveInstanceState(out: Bundle) { super.onSaveInstanceState(out); out.putInt("tab", tab); out.putBoolean("more", more); out.putBoolean("themed", themed) }

    override fun onStart() { super.onStart(); if (PlayerService.doc != null) link.run {} }
    /** Пока нас не было, голос могли сменить в настройках RuVoice, а темп на экране книги или в шторке. */
    override fun onRestart() { super.onRestart(); tempo = null; sync() }

    override fun onStop() {
        if (probe != null || tuning) dialog?.dismiss()
        trial?.run { if (isChangingConfigurations) { close(); goOn() } else leave() }   // поворот закроет окно, и книга продолжит
        if (untold) { main.removeCallbacks(tell); tell.run() }
        link.release()
        super.onStop()
    }

    override fun onDestroy() { dialog?.dismiss(); pages?.close(); super.onDestroy() }

    /** Кто настраивает, тот не спит. */
    override fun dispatchTouchEvent(e: MotionEvent): Boolean { if (e.actionMasked == MotionEvent.ACTION_DOWN) PlayerService.awake(); return super.dispatchTouchEvent(e) }
    override fun dispatchGenericMotionEvent(e: MotionEvent): Boolean {   // под чтецом вместо касания наведение
        if (e.actionMasked == MotionEvent.ACTION_HOVER_ENTER) PlayerService.awake()
        return super.dispatchGenericMotionEvent(e)
    }

    // --- строки ---

    private fun fill() {
        rows.removeAllViews(); syncs.clear(); into = rows
        findViewById<View>(R.id.sample).visibility = if (seen) View.VISIBLE else View.GONE
        tabs[tab].second()
        sync(); window.bright(look)
        if (seen) relayout()
    }

    private fun sync() { syncing = true; syncs.forEach { it() }; syncing = false }

    /** Человек сменил настройку: записать, показать и отдать чтению или образцу. */
    private fun change(set: () -> Unit) {
        if (syncing) return
        set(); sync(); apply()
    }
    private fun apply() {
        if (seen) { relayout(); window.bright(look); themed = nightWithBook() } else { untold = true; main.removeCallbacks(tell); main.postDelayed(tell, 300) }
    }

    /** Чтению - через 300 мс после последней правки: ползунок шлет их на каждый шаг, а датчик и речь пришлось бы начинать заново. */
    private var untold = false
    private val tell = Runnable { untold = false; sendTempo(); PlayerService.prefsChanged() }

    private fun row(layout: Int, title: Int, visible: () -> Boolean): View = layoutInflater.inflate(layout, into, false).also {
        it.findViewById<TextView>(R.id.title).setText(title)
        it.tag = title
        syncs += { it.visibility = if (visible()) View.VISIBLE else View.GONE }
        into.addView(it)
    }

    /** [idle] - почему строка сейчас ничего не меняет: текст вместо подсказки, сама она неактивна; 0 - действует. */
    private fun toggle(title: Int, hint: Int, get: () -> Boolean, visible: () -> Boolean = { true }, idle: () -> Int = { 0 }, set: (Boolean) -> Unit) {
        val v = row(R.layout.item_rule, title, visible)
        val about = v.findViewById<TextView>(R.id.hint)
        val sw = v.findViewById<MaterialSwitch>(R.id.toggle)
        v.asSwitchRow(sw); v.setOnClickListener { if (v.isEnabled) sw.toggle() }   // как в pick
        syncs += {
            val why = idle(); val text = if (why != 0) why else hint
            if (text == 0) about.visibility = View.GONE else about.setText(text)
            for (x in listOf(v, v.findViewById(R.id.title), sw)) x.isEnabled = why == 0
            sw.isChecked = get()
        }
        sw.setOnCheckedChangeListener { _, on -> change { set(on) } }
    }

    /** [note] - пояснение под значением, чтец говорит его вместе со строкой. */
    private fun pick(title: Int, value: () -> String, visible: () -> Boolean = { true }, note: (() -> String)? = null, click: () -> Unit) {
        val v = row(R.layout.item_picker, title, visible)
        v.asButton(); v.clickLabel(getString(R.string.ps_change)); v.setOnClickListener { if (v.isEnabled) click() }   // двойной тап чтеца доходит и до неактивной
        val hint = v.findViewById<TextView>(R.id.hint)
        syncs += { hint.text = value() }
        if (note != null) TextView(this, null, 0, R.style.SectionHint).let { (hint.parent as ViewGroup).addView(it); syncs += { it.text = note() } }
    }

    /** Строка с выбором из списка; [at] - номер нынешнего в [names]. */
    private fun choice(title: Int, names: List<String>, at: () -> Int, visible: () -> Boolean = { true }, set: (Int) -> Unit) =
        pick(title, { names[at()] }, visible) { choose(title, names, at(), set) }

    private inline fun <reified E : Enum<E>> choice(title: Int, names: List<Int>, noinline get: () -> E, noinline set: (E) -> Unit) =
        choice(title, names.map { getString(it) }, { get().ordinal }) { set(enumValues<E>()[it]) }

    private fun choose(title: Int, names: List<String>, at: Int, set: (Int) -> Unit, also: MaterialAlertDialogBuilder.() -> Unit = {}) {
        dialog = MaterialAlertDialogBuilder(this).setTitle(title)
            .setSingleChoiceItems(names.toTypedArray(), at) { d, i -> d.dismiss(); change { set(i) } }
            .setNegativeButton(R.string.cancel, null).apply(also).show()
    }

    /** Ползунок: у TalkBack это один элемент "название, значение". Его жест на длинных ползунках прыгает через несколько
     * значений (так решает Material), поэтому по бокам кнопки на один шаг. [from] бывает разным: у крупного шрифта свои нижние границы. */
    private fun slider(title: Int, from: () -> Float, to: Float, step: Float, format: (Float) -> String, get: () -> Float,
                       visible: () -> Boolean = { true }, set: (Float) -> Unit) {
        val v = row(R.layout.item_slider, title, visible)
        val s = v.findViewById<Slider>(R.id.slider); val value = v.findViewById<TextView>(R.id.value)
        v.findViewById<TitleValue>(R.id.head).widest = maxOf(value.paint.measureText(format(from())), value.paint.measureText(format(to)))
        s.contentDescription = getString(title)
        s.setLabelFormatter { format(it) }
        s.valueFrom = from(); s.valueTo = to; s.stepSize = step; s.value = s.valueFrom
        syncs += {
            val at = snap(get(), from(), to, step)
            s.valueFrom = from(); s.value = at
            value.text = format(at)
        }
        s.addOnChangeListener { _, x, _ -> if (!syncing) { set(x); sync(); apply() } }
        for ((id, name, by) in listOf(Triple(R.id.less, R.string.ps_less, -step), Triple(R.id.greater, R.string.ps_greater, step))) v.findViewById<View>(id).run {
            contentDescription = getString(name, getString(title))
            setOnClickListener { s.value = snap(s.value + by, s.valueFrom, to, step); announceForAccessibility(format(s.value)) }
        }
    }

    private fun number(v: Float) = ReaderRules.tempo(v, uiLocale)
    private fun sentences(n: Float) = n.toInt().let { resources.getQuantityString(R.plurals.ps_sentences, it, it) }

    /** Все строки из [add] - под кнопкой "Дополнительно". */
    private fun rare(add: () -> Unit) {
        val block = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val b = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            setText(R.string.ps_more); setIconResource(R.drawable.ic_arrow_drop_down)
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_END
            id = R.id.more_settings
        }
        fun show() {
            block.visibility = if (more) View.VISIBLE else View.GONE
            b.say(getString(if (more) R.string.state_expanded else R.string.state_collapsed))
        }
        b.setOnClickListener { more = !more; show() }
        rows.addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) })
        rows.addView(block)
        into = block; add(); into = rows
        show()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()
    private fun snack(text: String) { snack(findViewById(R.id.root), text) }

    // --- строки вкладок ---

    private fun voiceRows() {
        val p = player
        pick(R.string.ps_voice, ::voiceName) { pickVoice() }
        if (ScreenReaders.anyActive(this)) into.addView(TextView(this, null, 0, R.style.SectionHint).apply { setText(R.string.ps_voice_tip) })
        slider(R.string.reader_tempo, { 0.5f }, 3f, 0.05f, ::number, { tempo ?: p.tempo }, set = ::setTempo)
        into.addView(ChipGroup(this).apply {
            for (v in TEMPOS) addView(Chip(context).apply {
                text = number(v); contentDescription = getString(R.string.reader_tempo_desc, text)
                setOnClickListener { change { setTempo(v) }; announceForAccessibility(contentDescription) }
            })
        })
        into.addView(TextView(this, null, 0, R.style.SectionHint).apply {
            syncs += { text = ReaderSheets.total(context, tempo ?: p.tempo); visibility = if (text.isEmpty()) View.GONE else View.VISIBLE }
        })
        slider(R.string.ps_loud, { 1f }, 3f, 0.25f, { "×${number(it)}" }, p::loudness) { p.loudness = it }
        into.addView(TextView(this, null, 0, R.style.SectionHint).apply { setText(R.string.ps_loud_hint) })
        toggle(R.string.ps_clear, R.string.ps_clear_hint, p::clearVoice) { p.clearVoice = it }
        toggle(R.string.reader_read_notes, 0, p::footnotes) { p.footnotes = it; PlayerService.notesChanged() }
        toggle(R.string.ps_tidy, R.string.ps_tidy_hint, look::tidySpaces) { look.tidySpaces = it; PlayerService.notesChanged() }
        val on = { p.aheadMinutes > 0 }
        toggle(R.string.ps_ahead, R.string.ps_ahead_hint, on) { p.aheadMinutes = if (it) 60 else 0; AheadJob.changed(this) }
        choice(R.string.ps_ahead_term, AHEAD.map { if (it < 60) resources.getQuantityString(R.plurals.ps_minutes, it, it) else resources.getQuantityString(R.plurals.ps_hours, it / 60, it / 60) },
            { AHEAD.indexOfLast { it <= p.aheadMinutes }.coerceAtLeast(0) }, on) { p.aheadMinutes = AHEAD[it]; AheadJob.changed(this) }
        into.addView(TextView(this, null, 0, R.style.SectionHint).apply {
            tag = R.string.ps_ahead_ready
            var asked = false   // файлов бывают тысячи: считать не на каждый шаг ползунка
            syncs += {
                visibility = if (on()) View.VISIBLE else View.GONE
                if (on() && !asked) thread { val t = Ahead.total(Ahead.root(applicationContext)); main.post { text = getString(R.string.ps_ahead_ready, t.ms / 60_000, t.bytes / 1_000_000) } }
                asked = on()
            }
        })
    }

    private fun timerRows() {
        val p = player
        pick(R.string.ps_timer, { ReaderSheets.term(this, p.timerMinutes) }) {
            // несколько глав заводят в листе таймера; здесь они, только если уже выбраны: длинный список теснил бы кнопки окна
            val terms = p.timerTerms + setOf(-1, p.timerMinutes).filter { it < 0 }
            choose(R.string.ps_timer, terms.map { ReaderSheets.term(this, it) }, terms.indexOf(p.timerMinutes), { p.timerMinutes = terms[it] }) {
                setNeutralButton(R.string.ps_terms_edit) { _, _ -> dialog = ReaderSheets.terms(this@PlayerSettingsActivity, p, ::sync) }
            }
        }
        toggle(R.string.ps_timer_every, 0, p::timerEveryStart) { p.timerEveryStart = it }
        toggle(R.string.ps_night, R.string.ps_night_hint, p::timerNight, idle = { if (p.timerEveryStart) R.string.ps_night_idle else 0 }) { p.timerNight = it }
        val night = { p.timerNight && !p.timerEveryStart }; val hours = (0..23).map { "$it:00" }
        choice(R.string.ps_night_from, hours, p::timerNightFrom, night) { p.timerNightFrom = it }
        choice(R.string.ps_night_to, hours, p::timerNightTo, night) { p.timerNightTo = it }
        toggle(R.string.ps_timer_seconds, R.string.ps_timer_seconds_hint, p::timerSeconds) { p.timerSeconds = it }
        choice(R.string.ps_warn, listOf(R.string.ps_warn_none, R.string.ps_warn_voice, R.string.ps_warn_fade).map { getString(it) }, { p.timerWarning.coerceIn(0, 2) }) { p.timerWarning = it }
        choice(R.string.ps_fire, listOf(R.string.ps_fire_stop, R.string.ps_fire_pause).map { getString(it) }, { if (p.timerPause) 1 else 0 }) { p.timerPause = it == 1 }
        val sensor = getSystemService(SensorManager::class.java)?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null
        val shakes = { sensor && p.motion }
        val stirs = { sensor && p.stirThreshold > 0 }
        val from = { listOf(getString(if (stirs()) R.string.ps_from_quiet else if (shakes()) R.string.ps_from_touch_shake else R.string.ps_from_touch), getString(R.string.ps_from_stop)) }
        pick(R.string.ps_from, { from()[if (p.resumeFromAsleep) 0 else 1] }, note = {
            val min = p.asleepBackMin
            val back = if (min > 0) getString(R.string.ps_from_back_hint, resources.getQuantityString(R.plurals.ps_minutes_back, min, min))
                else if (p.asleepBack > 0) getString(R.string.ps_from_back_hint, sentences(p.asleepBack.toFloat())) else ""
            (if (p.resumeFromAsleep) getString(if (stirs()) R.string.ps_from_quiet_hint else if (shakes()) R.string.ps_from_shake_hint else R.string.ps_from_touch_hint, back) else getString(R.string.ps_from_stop_hint)) +
                "\n" + getString(R.string.ps_from_other_hint, getString(R.string.reader_asleep))
        }) { choose(R.string.ps_from, from(), if (p.resumeFromAsleep) 0 else 1, { p.resumeFromAsleep = it == 0 }) }
        slider(R.string.ps_asleep_back, { 0f }, 10f, 1f, ::sentences, { p.asleepBack.toFloat() }, { p.resumeFromAsleep && p.asleepBackMin == 0 }) { p.asleepBack = it.toInt() }
        val mins = listOf(0, 1, 3, 5, 10); val names = mins.map { if (it == 0) getString(R.string.ps_warn_none) else ReaderSheets.term(this, it) }
        val chosen = { mins.indexOfLast { it <= p.asleepBackMin } }
        pick(R.string.ps_asleep_back_min, { names[chosen()] }, p::resumeFromAsleep, { getString(R.string.ps_asleep_back_min_hint) }) {
            choose(R.string.ps_asleep_back_min, names, chosen(), { p.asleepBackMin = mins[it] })
        }
        toggle(R.string.ps_shake, R.string.ps_shake_hint, p::motion, { sensor }) { p.motion = it }
        pick(R.string.ps_power, { power(POWERS, p.motionThreshold) }, shakes) {
            tryPower(R.string.ps_power, POWERS, R.string.ps_power_try, player.motionMode == 1, p::motionThreshold) { p.motionThreshold = it }
        }
        choice(R.string.ps_mode, listOf(R.string.ps_mode_any, R.string.ps_mode_window).map { getString(it) }, { p.motionMode.coerceIn(0, 1) }, shakes) { p.motionMode = it }
        toggle(R.string.ps_vibrate, 0, p::motionVibrate, shakes) { p.motionVibrate = it }
        toggle(R.string.ps_stir, R.string.ps_stir_hint, { p.stirThreshold > 0 }, { sensor }) { p.stirThreshold = if (it) PlayerPrefs.STIR else 0f }
        pick(R.string.ps_stir_power, { power(STIRS, p.stirThreshold) }, stirs) {
            // сильнее встряхивания ворочание не бывает
            tryPower(R.string.ps_stir_power, STIRS.filterIndexed { i, s -> i == 0 || !p.motion || s.second < p.motionThreshold }, R.string.ps_stir_try, false, p::stirThreshold) { p.stirThreshold = it }
        }
        pick(R.string.ps_tune, { if (stirs()) getString(R.string.ps_tune_values, number(p.stirThreshold), number(p.motionThreshold)) else getString(R.string.ps_tune_value, number(p.motionThreshold)) }, shakes) { measure() }
    }

    private fun controlRows() {
        val p = player; val r = look
        slider(R.string.ps_skip_short, { 1f }, 20f, 1f, ::sentences, { p.skipShort.toFloat() }) { p.skipShort = it.toInt() }
        slider(R.string.ps_skip_long, { 2f }, 50f, 1f, ::sentences, { p.skipLong.toFloat() }) { p.skipLong = it.toInt() }
        toggle(R.string.ps_music, R.string.ps_music_hint, p::withMusic) { p.withMusic = it }
        // без фокуса о подсказках книга не знает
        val speaks = listOf(R.string.ps_navigator_quiet, R.string.ps_navigator_pause).map { getString(it) }; val spoken = { if (p.navigatorPause) 1 else 0 }
        pick(R.string.ps_navigator, { speaks[spoken()] }, { !p.withMusic }, { getString(R.string.ps_navigator_hint) }) { choose(R.string.ps_navigator, speaks, spoken(), { p.navigatorPause = it == 1 }) }
        toggle(R.string.ps_volume, R.string.ps_volume_hint, r::volumeKeysTurnPages) { r.volumeKeysTurnPages = it }
        toggle(R.string.ps_mirror, R.string.ps_mirror_hint, r::tapZonesMirrored) { r.tapZonesMirrored = it }
        row(R.layout.item_rule, R.string.ps_gestures) { true }.run {   // только пояснение
            findViewById<TextView>(R.id.hint).setText(R.string.ps_gestures_hint); findViewById<View>(R.id.toggle).visibility = View.GONE
            ViewCompat.setScreenReaderFocusable(this, true)
        }
        toggle(R.string.ps_art, R.string.ps_art_hint, p::illustrationArtwork) { p.illustrationArtwork = it }
        toggle(R.string.ps_keep_books, R.string.ps_keep_books_hint, p::keepBooks, { Build.VERSION.SDK_INT >= 26 }) { p.keepBooks = it }
        toggle(R.string.ps_keep_filter, R.string.ps_keep_filter_hint, p::keepFilter) { p.keepFilter = it }
        into.addView(TextView(this, null, 0, R.style.Section).apply { setText(R.string.ps_headset); setPadding(0, dp(24), 0, dp(4)); ViewCompat.setAccessibilityHeading(this, true) })
        into.addView(TextView(this, null, 0, R.style.SectionHint).apply { setText(R.string.ps_headset_hint) })
        headsetRow(R.string.ps_headset_next, HeadsetKey.NEXT)
        headsetRow(R.string.ps_headset_previous, HeadsetKey.PREVIOUS)
        toggle(R.string.ps_headset_sound, R.string.ps_headset_sound_hint, p::headsetMarkSound, { HeadsetAct.MARK in p.headset.values }) { p.headsetMarkSound = it }
        toggle(R.string.ps_second, R.string.ps_second_hint, p::secondPress) { p.secondPress = it }
        val secs = listOf(5, 10, 20, 30)
        choice(R.string.ps_second_sec, secs.map { resources.getQuantityString(R.plurals.ps_seconds, it, it) }, { secs.indexOfLast { it <= p.secondPressSec }.coerceAtLeast(0) }, p::secondPress) { p.secondPressSec = secs[it] }
        rare {
            headsetRow(R.string.ps_headset_stop, HeadsetKey.STOP)
            headsetRow(R.string.ps_headset_forward, HeadsetKey.FAST_FORWARD)
            headsetRow(R.string.ps_headset_rewind, HeadsetKey.REWIND)
        }
    }

    private fun headsetRow(title: Int, key: HeadsetKey) {
        fun steps(plural: Int, n: Int) = resources.getQuantityString(plural, n, n)
        fun name(a: HeadsetAct) = when (a) {
            HeadsetAct.FORWARD -> steps(R.plurals.player_forward, player.skipShort)
            HeadsetAct.BACK -> steps(R.plurals.player_back, player.skipShort)
            HeadsetAct.LONG_FORWARD -> steps(R.plurals.player_forward, player.skipLong)
            HeadsetAct.LONG_BACK -> steps(R.plurals.player_back, player.skipLong)
            HeadsetAct.NEXT_CHAPTER -> getString(R.string.reader_next_chapter)
            HeadsetAct.PREVIOUS_CHAPTER -> getString(R.string.reader_prev_chapter)
            HeadsetAct.MARK -> getString(R.string.player_mark)
            HeadsetAct.TIMER -> getString(R.string.ps_headset_timer)
            HeadsetAct.PAUSE -> getString(R.string.player_pause)
            HeadsetAct.NOTHING -> getString(R.string.ps_headset_nothing)
        }
        pick(title, { name(player.headset.getValue(key)) }) {
            choose(title, HeadsetAct.entries.map(::name), player.headset.getValue(key).ordinal, { player.headset += key to HeadsetAct.entries[it] })
        }
    }

    private fun textRows() {
        val r = look
        pick(R.string.ps_font, { BUILT_IN[r.typeface]?.let { getString(it) } ?: Fonts.name(r.typeface) }) { pickFont() }
        val own = { r.typeface !in BUILT_IN }
        into.addView(MaterialButton(this, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
            setText(R.string.ps_font_delete)
            setOnClickListener { askDeleteFont() }
            syncs += { visibility = if (own()) View.VISIBLE else View.GONE }
        })
        slider(R.string.ps_size, { if (r.large) 28f else 12f }, 64f, 1f, ::number, r::effFontSizeSp) { r.fontSizeSp = it }
        toggle(R.string.ps_large, R.string.ps_large_hint, r::large) { r.large = it }
        toggle(R.string.ps_bold, 0, r::bold, { !r.large }) { r.bold = it }
        slider(R.string.ps_lines, { if (r.large) 1.4f else 0.9f }, 2f, 0.05f, ::number, r::effLineSpacing) { r.lineSpacing = it }
        slider(R.string.ps_letters, { 0f }, 0.12f, 0.02f, ::number, r::letterSpacingEm) { r.letterSpacingEm = it }
        slider(R.string.ps_sides, { 0f }, 64f, 2f, ::number, { r.marginDp.toFloat() }) { r.marginDp = it.toInt() }
        toggle(R.string.ps_page_notes, R.string.ps_page_notes_hint, r::pageNotes) { r.pageNotes = it }
        rare {
            slider(R.string.ps_top, { 0f }, 64f, 2f, ::number, { r.marginTopDp.toFloat() }) { r.marginTopDp = it.toInt() }
            slider(R.string.ps_bottom, { 0f }, 64f, 2f, ::number, { r.marginBottomDp.toFloat() }) { r.marginBottomDp = it.toInt() }
            slider(R.string.ps_para, { 0f }, 1f, 0.1f, ::number, r::paraSpacingEm) { r.paraSpacingEm = it }
            slider(R.string.ps_red, { 0f }, 3f, 0.25f, ::number, r::redLineEm) { r.redLineEm = it }
            toggle(R.string.ps_justify, 0, r::justify, { Build.VERSION.SDK_INT >= 26 }) { r.justify = it }
            choice(R.string.ps_hyphens, Hyphenation.entries.map { it.label }, r::hyphenation) { r.hyphenation = it }
            toggle(R.string.ps_widows, R.string.ps_widows_hint, r::widows) { r.widows = it }
        }
    }

    private fun screenRows() {
        val r = look; val p = player
        val themes = ReaderTheme.entries.filter { it != ReaderTheme.LARGE || r.theme == it }
        // с прежней темы "Крупно" уходят на другую: шрифт остается крупным
        choice(R.string.ps_theme, themes.map { getString(it.label) }, { themes.indexOf(r.theme).coerceAtLeast(0) }) { val big = r.large; r.theme = themes[it]; r.large = big }
        toggle(R.string.ps_bright_system, 0, { r.brightness <= -1f }) {
            r.brightness = if (it) -1f else (Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128) / 255f)
        }
        slider(R.string.ps_bright, { -60f }, 100f, 5f, { if (it < 0) getString(R.string.ps_bright_dim, -it.toInt()) else getString(R.string.ps_bright_value, it.toInt().coerceAtLeast(1)) },
            { r.brightness * 100 }, { r.brightness > -1f }) { r.brightness = it / 100 }
        choice(R.string.ps_highlight, listOf(R.string.ps_highlight_none, R.string.ps_highlight_sentence, R.string.ps_highlight_word).map { getString(it) },
            { if (!r.highlight) 0 else if (p.highlightWord) 2 else 1 }) { r.highlight = it > 0; p.highlightWord = it == 2 }
        choice(R.string.ps_color, HIGHLIGHT_LABELS.map { getString(it) }, r::highlightColor, r::highlight) { r.highlightColor = it }
        choice(R.string.ps_turn, listOf(R.string.reader_theme_system, R.string.ps_turn_portrait, R.string.ps_turn_landscape, R.string.ps_turn_locked), r::orientation) { r.orientation = it }
        choice(R.string.ps_screen, listOf(R.string.ps_screen_reading, R.string.ps_screen_always, R.string.ps_screen_never), r::keepScreenOn) { r.keepScreenOn = it }
        toggle(R.string.ps_dim_images, 0, r::dimImagesAtNight) { r.dimImagesAtNight = it }
    }

    // --- голос, темп, движение ---

    /** Темп, который выбрали здесь; плееру он уходит в [tell]. */
    private var tempo: Float? = null
    private var unsent = false
    private fun setTempo(v: Float) { tempo = ReaderRules.snapTempo(v); unsent = true }
    private fun sendTempo() {
        if (!unsent) return
        unsent = false
        PlayerService.tempo(this, tempo!!)
    }

    // пак могли поставить, пока экран стоял в фоне
    private fun packs() = Packs.installed(filesDir)
    private fun voices() = Speaker.names(SileroModels.speakers(this), packs())
    private fun mainVoice() = Speaker.currentName(Prefs(this).voice, SileroModels.speakers(this), packs())

    private fun voiceName(): String {
        val base = Speaker.label(mainVoice() ?: return getString(R.string.reader_no_voice))
        val own = PlayerService.ownVoice; val v = own.ifEmpty { player.voice }
        return if (v.isEmpty()) getString(R.string.ps_voice_main, base)
            else if (!Speaker.exists(v, SileroModels.speakers(this), packs())) getString(R.string.ps_voice_missing, Speaker.label(v), PlayerService.bookVoice(this)?.let { Speaker.label(it) } ?: base)
            else if (own.isEmpty()) Speaker.label(v) else getString(R.string.ps_voice_own, Speaker.label(v))
    }

    private fun pickVoice() {
        val base = mainVoice() ?: run { startActivity(Intent(this, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_SHOW_PACKS, true)); return }
        val all = listOf("") + voices()
        val only = if (PlayerService.doc == null) null else MaterialCheckBox(this).apply {
            setText(R.string.ps_voice_only); isChecked = PlayerService.ownVoice.isNotEmpty(); minHeight = dp(48)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        fun at() = all.indexOf(if (only?.isChecked == true) PlayerService.ownVoice.ifEmpty { player.voice } else player.voice)
        // с галкой первая строка ведет себя иначе: дает книге нынешний голос насовсем, и дальше он от общего не зависит
        fun first() = getString(if (only?.isChecked == true) R.string.ps_voice_pin else R.string.ps_voice_main, Speaker.label(base))
        val names = all.map { if (it.isEmpty()) first() else Speaker.label(it) }.toTypedArray()
        lateinit var list: VoiceList; lateinit var t: SoundTrial; var picked = false
        fun sound(row: Int) { (dialog as? AlertDialog)?.listView?.let { list.sound(it, row) } }
        t = SoundTrial(this, PlayerService::giveWay, PlayerService::goOn) { sound(-1) }
        dialog = MaterialAlertDialogBuilder(this).run {
            list = VoiceList(context, names) { i -> if (list.sounding == i) t.stop() else if (tryVoice(t, all[i].ifEmpty { base })) sound(i) }
            if (only == null) setTitle(R.string.ps_voice) else setCustomTitle(titled(context, R.string.ps_voice, only))
            setSingleChoiceItems(list, at()) { d, i ->
                picked = true; d.dismiss(); t.close()
                change {
                    if (only?.isChecked == true) PlayerService.setOwnVoice(all[i].ifEmpty { base })
                    else { player.voice = all[i]; PlayerService.setOwnVoice("") }
                    PlayerService.refresh(t::goOn)   // книга ждала - дальше уже новым голосом
                }
            }
            setNegativeButton(R.string.cancel, null).setOnDismissListener { trial = null; t.close(); if (!picked) t.goOn() }.show()
        }
        trial = t
        if (only == null) return
        dialog!!.setTitle(R.string.ps_voice)   // свой заголовок окну имени не дает, а чтец называет окно по нему
        only.setOnCheckedChangeListener { _, _ -> (dialog as AlertDialog).listView.run { names[0] = first(); (adapter as BaseAdapter).notifyDataSetChanged(); val i = at(); if (i < 0) { clearChoices(); invalidateViews() } else setItemChecked(i, true) } }
    }

    /** Звук окна "Голос книги". */
    @VisibleForTesting internal var trial: SoundTrial? = null

    /** Прочитать голосом [name] предложение с нынешнего места книги, а без него готовую фразу; false - не звучит, и сказано почему. */
    private fun tryVoice(t: SoundTrial, name: String): Boolean {
        fun say(text: String) { Toast.makeText(this, text, Toast.LENGTH_LONG).show() }
        val absent = getString(R.string.voice_absent, Speaker.label(name))
        t.silence()
        if (!Voices.known(this, name)) { t.stop(); say(absent); return false }
        if (!t.take()) { t.stop(); say(getString(R.string.reader_trouble_focus)); return false }
        var at = 0; PlayerService.watch { at = ReaderRules.place(it) }()   // нынешнее состояние приходит сразу
        val doc = PlayerService.doc
        val text = doc?.let { d -> PlayerService.phrases(at).firstOrNull()?.let { ReaderRules.sample(d, it) } }
        val book = if (text != null) SoundTrial.one(text, doc.lang) else SoundTrial.one(getString(R.string.ps_sample).substringBefore('\n'), "ru")
        t.play(t.reader(book, voice = { name }) { say(if (it is NoVoiceException) absent else getString(R.string.reader_trouble_failed)) })
        return true
    }

    /** Заголовок окна, а под ним [under]: в самом списке строка сдвинула бы номера. */
    private fun titled(ctx: Context, title: Int, under: View) = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(20), dp(24), dp(4))
        addView(TextView(context, null, com.google.android.material.R.attr.materialAlertDialogTitleTextStyle).apply { setText(title); ViewCompat.setAccessibilityHeading(this, true) })
        addView(under)
    }

    /** Кнопка исчезла из-под фокуса чтеца - поставить его на строку [title]. */
    private fun focusRow(title: Int) =
        rows.findViewWithTag<View>(title).run { postDelayed({ performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null) }, 500) }

    /** Датчик для окна: [hit] - движение сильнее [threshold], [size] - сила каждого. Частота та же, что при чтении: от нее зависят
     * числа. [window] - встряхивание полсекунды, [stir] - ворочание. */
    private fun listener(threshold: Float, window: Boolean, stir: Boolean, size: ((Float) -> Unit)? = null, hit: () -> Unit = {}) =
        MotionListener(this, threshold, hit, size, window, gapMs = if (stir) STIR_GAP_MS else 0)

    private fun power(names: List<Pair<Int, Float>>, v: Float) = names.firstOrNull { it.second == v }?.let { getString(it.first) } ?: getString(R.string.ps_power_own, number(v))

    /** Сила [title] словами из [names]; выбранную тут же можно попробовать, как - [ask]. */
    private fun tryPower(title: Int, names: List<Pair<Int, Float>>, ask: Int, window: Boolean, get: () -> Float, set: (Float) -> Unit) {
        val say = TextView(this, null, 0, R.style.SectionHint).apply {
            setPadding(dp(24), dp(12), dp(24), 0); setText(ask)
            ViewCompat.setAccessibilityLiveRegion(this, ViewCompat.ACCESSIBILITY_LIVE_REGION_POLITE)
        }
        val back = Runnable { say.setText(ask) }
        fun attempt() {
            probe?.stop()
            probe = listener(get(), window, stir = title == R.string.ps_stir_power) { Haptics.tick(this); say.setText(R.string.ps_power_hit); say.removeCallbacks(back); say.postDelayed(back, 2000) }.also { it.start() }
        }
        dialog = MaterialAlertDialogBuilder(this).setTitle(title)
            .setSingleChoiceItems(names.map { getString(it.first) }.toTypedArray(), names.indexOfFirst { it.second == get() }) { _, i ->
                change { set(names[i].second) }; attempt()
            }
            .setPositiveButton(R.string.ps_done, null)
            .setOnDismissListener { probe?.stop(); probe = null }.create()
            // строкой списка, а не отдельным видом под ним: крупный шрифт прокручивается, кнопка остается на месте
            .also { it.listView.addFooterView(say, null, false); it.show() }
        attempt()
    }

    /** Пороги числами: 10 секунд ворочаются, потом 10 секунд встряхивают. Начало и конец шага - вибрацией: телефон в это время лежит
     * в кровати. */
    private fun measure() {
        val say = TextView(this, null, 0, R.style.SectionHint).apply { setPadding(dp(24), dp(12), dp(24), 0) }
        var stir = 0f; var toss = 0f; var shake = 0f; var found: Pair<Float, Float>? = null
        val steps = Any()
        fun later(ms: Long, f: () -> Unit) = main.postAtTime(f, steps, SystemClock.uptimeMillis() + ms)
        fun quiet() { main.removeCallbacksAndMessages(steps); probe?.stop(); probe = null; weak?.stop(); weak = null }
        fun save() = (dialog as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE)
        // сами числа чтец не бубнит, только задание и итог
        fun live(on: Boolean) = ViewCompat.setAccessibilityLiveRegion(say, if (on) ViewCompat.ACCESSIBILITY_LIVE_REGION_POLITE else ViewCompat.ACCESSIBILITY_LIVE_REGION_NONE)
        fun meter(text: Int, size: (Float) -> Float) = listener(Float.MAX_VALUE, player.motionMode == 1, stir = false, { m -> val max = size(m); live(false)
            say.text = getString(text) + "\n\n" + getString(R.string.ps_tune_now, number(m), number(max)) })
        fun end() {
            quiet(); Haptics.tick(this)
            found = PlayerRules.tuned(stir, toss, shake)
            live(true); say.text = found?.let { (low, high) -> getString(R.string.ps_tune_end, number(low), number(high)) } ?: getString(R.string.ps_tune_wrong)
            save().isEnabled = found != null
        }
        fun shaking() {
            quiet(); Haptics.tick(this)
            live(true); say.setText(R.string.ps_tune_shake)
            probe = meter(R.string.ps_tune_shake) { shake = maxOf(shake, it); shake }
            later(BUZZ_MS) { probe?.start() }; later(BUZZ_MS + MEASURE_MS, ::end)
        }
        fun run() {
            quiet(); stir = 0f; toss = 0f; shake = 0f; found = null; save().isEnabled = false
            live(true); say.setText(R.string.ps_tune_toss)
            later(LAY_MS) {
                Haptics.tick(this)
                probe = meter(R.string.ps_tune_toss) { toss = maxOf(toss, it); toss }
                weak = listener(Float.MAX_VALUE, false, stir = true, { stir = maxOf(stir, it) })
                later(BUZZ_MS) { probe?.start(); weak?.start() }; later(BUZZ_MS + MEASURE_MS, ::shaking)
            }
        }
        dialog = MaterialAlertDialogBuilder(this).setTitle(R.string.ps_tune).setView(ScrollView(this).apply { addView(say) })
            .setPositiveButton(R.string.save) { _, _ -> found?.let { (low, high) -> change { if (player.stirThreshold > 0) player.stirThreshold = low; player.motionThreshold = high } } }
            .setNeutralButton(R.string.ps_tune_again, null).setNegativeButton(R.string.cancel, null)
            .setOnDismissListener { quiet(); tuning = false }.show().also { tuning = true; it.keepButtons() }
            .also { it.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { run() } }
        run()
    }
    /** Второй датчик точной настройки: ворочание меряется реже встряхивания. */
    @VisibleForTesting internal var weak: MotionListener? = null
    private var tuning = false

    // --- свой шрифт ---

    private val fonts by lazy { Fonts.dir(this) }

    private fun pickFont() {
        val all = BUILT_IN.entries.map { it.key to getString(it.value) } + Fonts.list(fonts).map { it.path to Fonts.name(it.path) }
        choose(R.string.ps_font, all.map { it.second }, all.indexOfFirst { it.first == look.typeface }, { look.typeface = all[it].first }) {
            setNeutralButton(R.string.ps_font_add) { _, _ ->
                // шрифтам файловые менеджеры дают какой угодно тип
                try { fontPicker.launch(arrayOf("*/*")) } catch (e: ActivityNotFoundException) { snack(getString(R.string.books_no_picker)) }
            }
        }
    }

    @VisibleForTesting internal fun addFont(uri: Uri) {
        val app = applicationContext
        Thread {
            val r = runCatching { (app.contentResolver.openInputStream(uri) ?: throw java.io.FileNotFoundException()).use { Fonts.add(fonts, BookFiles.name(app, uri), it) } }
            main.post {
                // под этим именем раньше мог быть другой шрифт; экран за время копии могли повернуть, выбор все равно не теряется
                r.onSuccess { look.forgetTypeface(it.path); look.typeface = it.path }
                if (isDestroyed) return@post
                r.onSuccess { f -> change {}; snack(getString(R.string.ps_font_added, Fonts.name(f.path))) }.onFailure { snack(errorText(it)) }
            }
        }.start()
    }

    private fun askDeleteFont() {
        val path = look.typeface
        dialog = MaterialAlertDialogBuilder(this).setTitle(getString(R.string.ps_font_delete_ask, Fonts.name(path)))
            .setPositiveButton(R.string.delete) { _, _ ->
                change { look.typeface = "serif" }; if (Fonts.own(fonts, path)) File(path).delete()
                focusRow(R.string.ps_font)
            }
            .setNegativeButton(R.string.cancel, null).show()
    }

    // --- образец ---

    private val pv by lazy { PageView(this) }
    private var pages: BookPages? = null

    /** Стоя образец над списком, лежа рядом: сверху он съел бы половину экрана. */
    private fun layOutSample() {
        val box = findViewById<FrameLayout>(R.id.sample)
        if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) {
            findViewById<LinearLayout>(R.id.body).orientation = LinearLayout.HORIZONTAL
            for (v in listOf(box, findViewById(R.id.scroll))) v.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
        } else {
            box.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(resources.configuration.screenHeightDp * 28 / 100))
            findViewById<View>(R.id.scroll).layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        pv.isFocusable = false; pv.isClickable = false   // только смотреть
        pv.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob -> if (r - l != or - ol || b - t != ob - ot) pv.post(::relayout) }
        box.addView(pv)
    }

    /** Сверстать образец по нынешним настройкам тем же кодом, что страницы книги. */
    private fun relayout() {
        if (pv.width == 0 || isDestroyed) return
        val b = pages
        if (b != null) b.relayout(pv.textWidth, pv.textHeight)
        else pages = BookPages(sample, pv.textWidth, pv.textHeight, look, TextPaint(), ::shown).also { it.pageAt(0) }
        pv.invalidate()
    }

    private fun shown() {
        val b = pages ?: return
        if (pv.book !== b) pv.book = b
        pv.turn(b.pageAt(0), byVoice = true)
        val t = sample.chapters[0].paras[0].text
        val from = t.indexOf(". ") + 2; val word = t.indexOf(' ', from) + 1
        pv.highlight(from..t.indexOf('.', from), if (look.highlight && player.highlightWord) word until t.indexOf(' ', word) else null)
    }

    private val sample: BookDoc by lazy {
        var at = 0
        val paras = getString(R.string.ps_sample).split('\n').map { t -> Para(ParaKind.TEXT, t, emptyList(), emptyList(), at).also { at += t.length + 1 } }
        BookDoc("", "", "ru", listOf(Chapter("", paras)), emptyMap(), null)
    }

    companion object {
        /** Насколько вперед готовить звук, минут. */
        private val AHEAD = listOf(30, 60, 180, 480)
        private val TEMPOS = listOf(0.8f, 1f, 1.25f, 1.5f, 2f)
        /** Порог изменения оси, м/с2. "Обычно" как у AlReaderX, остальные две на глаз: на людях не мерили. */
        private val POWERS = listOf(R.string.ps_power_light to 0.4f, R.string.ps_power_normal to 0.75f, R.string.ps_power_strong to 2.5f)
        private val STIRS = listOf(R.string.ps_stir_faint to 0.2f, R.string.ps_stir_light to PlayerPrefs.STIR, R.string.ps_stir_plain to 0.75f)
        private const val MEASURE_MS = 10_000L
        /** Положить телефон в кровать. */
        private const val LAY_MS = 5000L
        /** Своя вибрация в счет не идет. */
        private const val BUZZ_MS = 300L
        private val BUILT_IN = linkedMapOf("serif" to R.string.ps_font_serif, "sans" to R.string.ps_font_sans, "mono" to R.string.ps_font_mono)

        /** Открыть с экрана книги [from]. Сменилось то, что он читает один раз при создании, - он строится заново; остальное
         * он и чтение берут на ходу, а от лишней перестройки чтец теряет фокус. */
        fun open(from: ComponentActivity) {
            val look = ReadingPrefs(from); val player = PlayerPrefs(from)
            fun seen() = listOf(HashMap(from.getSharedPreferences("reading", Context.MODE_PRIVATE).all), look.layoutKey, player.skipShort, player.skipLong)
            val before = seen()
            var l: ActivityResultLauncher<Intent>? = null
            // имя каждый раз новое: под прежним мог остаться ответ, которого не дождался пересозданный экран
            l = from.activityResultRegistry.register("player-settings-${SystemClock.elapsedRealtimeNanos()}", ActivityResultContracts.StartActivityForResult()) {
                l?.unregister()
                if (seen() != before) from.recreate()
            }
            l.launch(Intent(from, PlayerSettingsActivity::class.java))
        }
    }
}
