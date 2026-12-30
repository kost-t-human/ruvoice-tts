package ru.kost.ruvoice.reader

import android.animation.ObjectAnimator
import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Rect
import android.hardware.Sensor
import android.hardware.SensorManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.SpannableString
import android.text.TextPaint
import android.text.style.ForegroundColorSpan
import android.util.AttributeSet
import android.view.Gravity
import android.view.MenuItem
import android.view.MotionEvent
import android.view.TouchDelegate
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.VisibleForTesting
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.view.MenuItemCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.children
import androidx.core.view.doOnPreDraw
import androidx.core.view.isVisible
import androidx.core.widget.NestedScrollView
import androidx.lifecycle.Lifecycle
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.tabs.TabLayout
import ru.kost.ruvoice.EnglishProxy
import ru.kost.ruvoice.Packs
import ru.kost.ruvoice.Prefs
import ru.kost.ruvoice.audio.AacFile
import ru.kost.ruvoice.audio.ChapterSound
import ru.kost.ruvoice.R
import ru.kost.ruvoice.UiLook
import ru.kost.ruvoice.showUiDialog
import ru.kost.ruvoice.ScreenReaders
import ru.kost.ruvoice.SettingsActivity
import ru.kost.ruvoice.SileroModels
import ru.kost.ruvoice.Speaker
import ru.kost.ruvoice.action
import ru.kost.ruvoice.Voices
import ru.kost.ruvoice.asButton
import ru.kost.ruvoice.asHeading
import ru.kost.ruvoice.asSwitchRow
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.book.Chapter
import ru.kost.ruvoice.book.NoteRef
import ru.kost.ruvoice.book.Para
import ru.kost.ruvoice.book.ParaKind
import ru.kost.ruvoice.clearActions
import ru.kost.ruvoice.clickLabel
import ru.kost.ruvoice.errorText
import ru.kost.ruvoice.patient
import ru.kost.ruvoice.player.Ahead
import ru.kost.ruvoice.player.AheadJob
import ru.kost.ruvoice.player.BookFiles
import ru.kost.ruvoice.player.BooksFile
import ru.kost.ruvoice.player.EffectSession
import ru.kost.ruvoice.player.Haptics
import ru.kost.ruvoice.player.HeadsetAct
import ru.kost.ruvoice.player.HeadsetKey
import ru.kost.ruvoice.player.MotionListener
import ru.kost.ruvoice.player.NoVoiceException
import ru.kost.ruvoice.player.PlacesFolder
import ru.kost.ruvoice.player.PlayerPrefs
import ru.kost.ruvoice.player.PlayerRules
import ru.kost.ruvoice.player.STIR_GAP_MS
import ru.kost.ruvoice.player.PlayerService
import ru.kost.ruvoice.player.ShadePart
import ru.kost.ruvoice.say
import ru.kost.ruvoice.snack
import ru.kost.ruvoice.text.Layers
import ru.kost.ruvoice.text.Signs
import ru.kost.ruvoice.tip
import ru.kost.ruvoice.uiLocale
import ru.kost.ruvoice.wholeTitle
import ru.kost.ruvoice.spoken
import java.io.File
import kotlin.concurrent.thread
import kotlin.math.roundToInt
import kotlin.reflect.KProperty0
import androidx.core.widget.TextViewCompat

/** Ближайшее к [v] значение, на которое ползунок может встать: с чужим он падает при разметке. */
internal fun snap(v: Float, from: Float, to: Float, step: Float): Float = (from + ((v - from) / step).roundToInt() * step).coerceIn(from, to)

/** Точка у названия строки, которую человек менял. */
private const val NOTIFY = "android.permission.POST_NOTIFICATIONS"
private const val DOT = "\u00A0●"

/** Название и значение над ползунком: рядом, а если вместе не помещаются, значение под названием. */
class TitleValue(ctx: Context, attrs: AttributeSet?) : LinearLayout(ctx, attrs) {
    /** Ширина самого длинного значения: решать по нынешнему - строка прыгала бы под пальцем. */
    var widest = 0f
    override fun onMeasure(w: Int, h: Int) {
        val title = getChildAt(0) as TextView; val lp = title.layoutParams as LayoutParams
        // с точкой, есть она или нет: от первого же шага ползунка строка не перестраивается
        val under = title.paint.measureText(title.text.removeSuffix(DOT).toString() + DOT) + lp.marginEnd + widest > MeasureSpec.getSize(w)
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

    /** Вкладка: название и ее строки; [seen] - она про вид страницы, с образцом. */
    private class Tab(val name: Int, val seen: Boolean, /** На экране "Шапка и колонтитул", а не в общем ряду. */ val bars: Boolean = false, val rows: () -> Unit)
    private val tabs = listOf(Tab(R.string.ps_tab_voice, false, rows = ::voiceRows), Tab(R.string.ps_tab_timer, false, rows = ::timerRows), Tab(R.string.ps_tab_control, false, rows = ::controlRows),
        Tab(R.string.ps_tab_text, true, rows = ::textRows), Tab(R.string.ps_tab_screen, true, rows = ::screenRows), Tab(R.string.ps_tab_books, false, rows = ::booksRows),
        Tab(R.string.ps_tab_head, true, true, ::headRows), Tab(R.string.ps_tab_foot, true, true, ::footRows), Tab(R.string.quick_title, false, true, ::quickRows))
    private var tab = 0
    private var bars = false
    /** Номера вкладок, которые сейчас в ряду. */
    private val shown by lazy { tabs.indices.filter { tabs[it].bars == bars } }
    private val seen get() = tabs[tab].seen
    /** Раскрыто ли "Дополнительно". */
    private var more = false

    /** Строки, которые сейчас собираются. */
    private class Page(var into: LinearLayout, val tab: Int, /** Только перечислить строки, не строя: для поиска. */ val dry: Boolean = false) {
        /** По одному на строку: показать нынешнее значение. Строки зависят друг от друга, поэтому после каждой правки все. */
        val syncs = ArrayList<() -> Unit>()
        val all = ArrayList<Row>()
        /** Строки под последним заголовком и он сам; 0 - заголовка не было. */
        var group = ArrayList<Row>()
        var head = 0
        /** Собирается "Дополнительно". */
        var rare = false
        var showMore = {}
    }
    /** Настройка на вкладке. [value] - нынешнее значение словами, [about] - пояснение под строкой, [back] - как вернуть умолчание; null -
     * отметки и возврата нет. */
    private class Row(val title: Int, val visible: If, val value: () -> String, val about: () -> String, val back: Back?, on: Page) { val tab = on.tab; val head = on.head; val rare = on.rare }

    /** Условие видимости: [ok], а если нет - поиск говорит [why] и ведет к строке [row], где это меняют (0 - менять нечего). */
    private class Need(val why: Int, val row: Int, val ok: () -> Boolean)
    /** Строка видна, когда выполнено все; без условий - всегда. */
    private class If(vararg val needs: Need) : () -> Boolean {
        fun miss() = needs.firstOrNull { !it.ok() }
        override fun invoke() = miss() == null
        operator fun plus(more: If) = If(*needs, *more.needs)
    }
    private fun on(row: Int, ok: () -> Boolean) = If(Need(R.string.ps_need_on, row, ok))
    private fun off(row: Int, on: () -> Boolean) = If(Need(R.string.ps_need_off, row) { !on() })
    private fun other(row: Int, ok: () -> Boolean) = If(Need(R.string.ps_need_other, row, ok))
    private fun android8() = If(Need(R.string.ps_need_android, 0) { Build.VERSION.SDK_INT >= 26 })
    /** Менял ли человек строку и как вернуть ее к исходному. */
    private class Back(val key: String?, val changed: () -> Boolean, val restore: () -> Unit) { constructor(changed: () -> Boolean, restore: () -> Unit) : this(null, changed, restore) }
    /** Строка, которая пишет только ключи [k]: вернуть - убрать их. */
    private fun keys(vararg k: String) = Back(k.singleOrNull(), { k.any { BooksFile.changed(it, now[it]) } }) { put(k.associateWith { null }) }
    /** То же для строки, которая читает свойство с именем ключа ([p::clearVoice]); у другого имени и у { } ключ называют сами. */
    private fun named(get: Function0<*>): Back? = (get as? KProperty0<*>)?.name?.takeIf { k -> stores.any { k in it.second } }?.let { keys(it) }

    private val stores by lazy { listOf("player" to BooksFile.PLAYER_DEFAULTS, "reading" to BooksFile.READING_DEFAULTS).map { (n, usual) -> getSharedPreferences(n, MODE_PRIVATE) to usual } }
    /** Все, что записано в настройках плеера и вида страницы. */
    private fun raw(): Map<String, Any?> = HashMap<String, Any?>().apply { for ((sp, usual) in stores) putAll(sp.all.filterKeys(usual::containsKey)) }
    private fun put(values: Map<String, Any?>) { for ((sp, usual) in stores) BooksFile.put(sp, values.filterKeys(usual::containsKey)) }
    /** [raw] на последний [sync]. */
    private var now = emptyMap<String, Any?>()
    private lateinit var page: Page
    /** Куда добавляются строки: сам список или блок "Дополнительно" под ним. */
    private val into get() = page.into
    private val syncs get() = page.syncs
    private var syncing = false
    @VisibleForTesting internal var dialog: Dialog? = null
        set(v) { field = v; v?.window?.decorView?.dim(look) }
    /** Датчик открытой пробы или измерения силы. */
    @VisibleForTesting internal var probe: MotionListener? = null

    private val fontPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { if (it != null) addFont(it) }
    private val dayPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { if (it != null) addPaper(it, night = false) }
    private val nightPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { if (it != null) addPaper(it, night = true) }
    private val places = PlacesDialog(this, ::snack) { sync() }
    /** Карточку плеера система показывает и без разрешения, а это уведомление нет. Отказали насовсем - окна уже не будет, только настройки. */
    private val notify = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (!ok && !ActivityCompat.shouldShowRequestPermissionRationale(this, NOTIFY)) openNotify()
    }
    private fun askNotify() {
        if (PlayerService.testMute || NotificationManagerCompat.from(this).areNotificationsEnabled()) return
        if (Build.VERSION.SDK_INT >= 33) notify.launch(NOTIFY) else openNotify()
    }
    private fun openNotify() {
        val i = if (Build.VERSION.SDK_INT >= 26) Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            else Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
        try { startActivity(i) } catch (e: ActivityNotFoundException) { snack(getString(R.string.ps_say_note_off)) }
    }
    private val soundPicker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { if (it.isNotEmpty()) addChapterSounds(it) }

    /** Строка темы или фона, из-за которой экран строится заново: вернуть на нее чтеца. */
    private var themed = 0
    /** Какой строкой сменили тему: их две. */
    private var pressed = 0
    override fun attachBaseContext(base: Context) = super.attachBaseContext(UiLook.attach(this, base, UiLook.By.BOOKS))

    override fun onCreate(savedInstanceState: Bundle?) {
        UiLook.paint(this)
        super.onCreate(savedInstanceState); last = this
        UiLook.edges(this)
        setContentView(R.layout.activity_player_settings)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        findViewById<MaterialToolbar>(R.id.toolbar).run {
            setNavigationOnClickListener { finish() }
            wholeTitle()
            menu.add(0, R.id.settings_search, 0, R.string.ps_find).setIcon(R.drawable.ic_search).setOnMenuItemClickListener { search(); true }.setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            // словом: шестеренка в самих настройках ничего бы не сказала
            menu.add(0, R.id.engine_settings, 0, R.string.ps_engine).run {
                setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                MenuItemCompat.setContentDescription(this, getString(R.string.ps_synth))
                setOnMenuItemClickListener { startActivity(Intent(this@PlayerSettingsActivity, SettingsActivity::class.java)); true }
            }
        }
        page = Page(rows, 0); val row = intent.getIntExtra("row", 0)
        bars = intent.getBooleanExtra("bars", false) || row != 0 && everyRow().firstOrNull { it.title == row }?.let { tabs[it.tab].bars } == true
        if (bars) findViewById<MaterialToolbar>(R.id.toolbar).setTitle(R.string.ps_bars)
        tab = shown[0]
        savedInstanceState?.let { tab = it.getInt("tab"); more = it.getBoolean("more") }
        layOutSample()
        findViewById<TabLayout>(R.id.tabs).run {
            for (i in shown) addTab(newTab().setText(tabs[i].name), i == tab)
            addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
                override fun onTabSelected(t: TabLayout.Tab) { tab = shown[t.position]; more = false; fill(); this@PlayerSettingsActivity.findViewById<View>(R.id.scroll).scrollTo(0, 0) }
                override fun onTabUnselected(t: TabLayout.Tab) {}
                override fun onTabReselected(t: TabLayout.Tab) {}
            })
        }
        fill()
        savedInstanceState?.getInt("themed")?.let { if (it != 0) focusRow(it) }
        @Suppress("UNCHECKED_CAST", "DEPRECATION") savedInstanceState?.getSerializable("undo")?.let { undo = it as HashMap<String, Any?>; undoRows = savedInstanceState.getIntArray("undoRows")!!; offerUndo() }
        if (savedInstanceState == null && row != 0) showRow(row, intent.getIntExtra("tab", -1))
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putInt("tab", tab); out.putBoolean("more", more); out.putInt("themed", themed); out.putSerializable("undo", undo); out.putIntArray("undoRows", undoRows)
    }

    override fun onStart() { super.onStart(); if (PlayerService.doc != null) link.run {} }
    /** Пока нас не было, голос могли сменить в настройках RuVoice, темп на экране книги или в шторке, а из файла настроек приходит и вид страницы. */
    override fun onRestart() { super.onRestart(); sync(); window.bright(look); UiLook.refresh(this); if (seen) relayout() }

    override fun onStop() {
        if (probe != null || tuning) dialog?.dismiss()
        trial?.run { if (isChangingConfigurations) { close(); goOn() } else leave() }   // поворот закроет окно, и книга продолжит
        sounding?.run { if (isChangingConfigurations) stop() else leave() }
        if (untold) { main.removeCallbacks(tell); tell.run() }
        link.release()
        super.onStop()
    }

    override fun onDestroy() { if (last === this) last = null; dialog?.dismiss(); pages?.close(); super.onDestroy() }

    /** Кто настраивает, тот не спит. */
    override fun dispatchTouchEvent(e: MotionEvent): Boolean { if (e.actionMasked == MotionEvent.ACTION_DOWN) PlayerService.awake(); return super.dispatchTouchEvent(e) }
    override fun dispatchGenericMotionEvent(e: MotionEvent): Boolean {   // под чтецом вместо касания наведение
        if (e.actionMasked == MotionEvent.ACTION_HOVER_ENTER) PlayerService.awake()
        return super.dispatchGenericMotionEvent(e)
    }

    // --- строки ---

    private fun fill() {
        rows.removeAllViews(); page = Page(rows, tab)
        findViewById<View>(R.id.sample).visibility = if (seen) View.VISIBLE else View.GONE
        tabs[tab].rows()
        into.addView(TextView(this, null, 0, R.style.SectionHint).apply { setText(R.string.ps_reset_hint); setPadding(0, dp(24), 0, 0) })
        into.addView(MaterialButton(this, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
            setText(R.string.ps_reset); tag = R.string.ps_reset; setOnClickListener { askReset() }
        })
        sync(); window.bright(look)
        if (seen) relayout()
    }

    private fun sync() { now = raw(); syncing = true; syncs.forEach { it() }; syncing = false }

    /** Сменили настройку: записать, показать и отдать чтению или образцу. Кому еще важен ключ, решается здесь, а не в строке: так
     * возврат к исходному и "Отменить" делают то же, что обычная смена. */
    private fun change(set: () -> Unit) {
        if (syncing) return
        pressed = R.string.ps_theme; val was = raw(); set(); val new = raw()
        fun moved(vararg k: String) = k.any { was[it] != new[it] }
        if (moved("timerMinutes", "timerTerms")) player.run { timerMinutes = PlayerRules.nearestTerm(timerMinutes, timerTerms) }
        if (moved("tempo")) unsent = true
        if (moved("footnotes", "tidySpaces", "noteWords", "imageWords", "skipBrackets", "breakPauses", "signPairs", "signMath", "signChess")) PlayerService.notesChanged()
        if (moved("aheadMinutes", "aheadMb", "aheadDays")) AheadJob.changed(this)
        sync()
        if (seen) relayout()
        // "Отменить" нажимают и на другой вкладке
        if (seen || moved("theme", "ownBg", "largeText", "brightness")) { window.bright(look); themed = if (!UiLook.refresh(this)) 0 else if (moved("ownBg") && !moved("theme")) R.string.ps_own_bg else pressed }
        if (!seen || moved(*BooksFile.PLAYER_DEFAULTS.keys.toTypedArray())) { untold = true; main.removeCallbacks(tell); main.postDelayed(tell, 300) }
    }

    /** Чтению - через 300 мс после последней правки: ползунок шлет их на каждый шаг, а датчик и речь пришлось бы начинать заново. */
    private var untold = false
    private val tell = Runnable { untold = false; sendTempo(); PlayerService.prefsChanged(); sync() }   // выключили общий темп - ползунок встает на свой у книги

    /** Каждая настройка проходит здесь: отсюда у нее отметка "изменено", возврат к исходному и место в поиске. null - вид не нужен, только
     * перечисляем. */
    private fun row(layout: Int, title: Int, visible: If, back: Back?, about: () -> String, value: () -> String): View? {
        val r = Row(title, visible, value, about, back, page); page.all += r; page.group += r
        return if (page.dry) null else layoutInflater.inflate(layout, into, false).also { fit(it, r) }
    }

    private fun fit(v: View, r: Row) {
        val title = r.title; val back = r.back
        val name = v.findViewById<TextView>(R.id.title); name.setText(title)
        if (Build.VERSION.SDK_INT >= 28) name.isFallbackLineSpacing = false   // точка из другого шрифта раздвигала бы строки
        v.tag = title
        syncs += { v.visibility = if (r.visible()) View.VISIBLE else View.GONE }
        into.addView(v)
        if (back == null) return
        // у ползунка жмут на название; чтецу оно не видно, а у самого ползунка своих действий не бывает - они у кнопок по бокам
        val head = v.findViewById<View>(R.id.head); val press = head ?: v
        press.setOnLongClickListener { restore(listOf(r)); true }; press.isLongClickable = false
        var shown = false
        syncs += {
            val own = back.changed()
            if (own != shown) {
                shown = own; press.isLongClickable = own
                name.text = if (own) SpannableString(getString(title) + DOT).apply { setSpan(ForegroundColorSpan(MaterialColors.getColor(name, com.google.android.material.R.attr.colorPrimary)), length - 1, length, 0) } else getString(title)
                name.contentDescription = if (own) getString(R.string.ps_changed, getString(title)) else null
                v.findViewById<View>(R.id.slider)?.contentDescription = name.contentDescription ?: getString(title)
                for (x in if (head == null) listOf(v) else listOf(v.findViewById(R.id.less), v.findViewById(R.id.greater))) if (own) x.action(getString(R.string.ps_back)) { restore(listOf(r)) } else x.clearActions()
            }
        }
    }

    // --- возврат к исходному ---

    /** Что было до возврата (null - ключа не было) и строки, которые вернули; переживает поворот и смену темы, пока видна плашка. */
    private var undo: HashMap<String, Any?>? = null
    private var undoRows = IntArray(0)

    private fun restore(which: List<Row>) {
        val was = raw(); change { which.forEach { it.back!!.restore() } }; val new = raw()
        undo = HashMap((was.keys + new.keys).filter { was[it] != new[it] }.associateWith { was[it] }); undoRows = which.map { it.title }.toIntArray()
        offerUndo()
    }

    private fun offerUndo() {
        val old = undo ?: return
        snack(findViewById(R.id.root), resources.getQuantityString(R.plurals.ps_restored, undoRows.size, undoRows.size)) {
            setTextMaxLines(4)
            // кнопка исчезнет из-под фокуса чтеца
            setAction(R.string.undo) { undo = null; change { put(old) }; focusRow(undoRows.singleOrNull() ?: R.string.ps_reset) }
            addCallback(object : Snackbar.Callback() { override fun onDismissed(s: Snackbar?, e: Int) { if (undo === old) undo = null } })
            patient()
        }
    }

    /** Окно со всем, что на вкладке меняли; галочку можно снять. Голоса и измеренной силы движений тут нет. */
    private fun askReset() {
        val own = page.all.filter { it.back?.changed?.invoke() == true }
        if (own.isEmpty()) { snack(getString(R.string.ps_reset_none)); return }
        val take = BooleanArray(own.size) { true }
        dialog = MaterialAlertDialogBuilder(this).setTitle(R.string.ps_reset_ask)
            .setMultiChoiceItems(own.map { "${getString(it.title)}: ${it.value()}" }.toTypedArray(), take) { _, i, on -> take[i] = on }
            .setPositiveButton(R.string.ps_reset_do) { _, _ -> own.filterIndexed { i, _ -> take[i] }.let { if (it.isNotEmpty()) restore(it) } }
            .setNegativeButton(R.string.cancel, null).show()
    }

    /** Заголовок группы: строки под ним до следующего заголовка. Все они скрыты - скрыт и он. */
    private fun section(title: Int) {
        val mine = ArrayList<Row>(); page.group = mine; page.head = title
        if (!page.dry) into.addView(TextView(this, null, 0, R.style.Section).apply {
            setText(title); setPadding(0, dp(16), 0, dp(4)); asHeading()
            syncs += { visibility = if (mine.any { it.visible() }) View.VISIBLE else View.GONE }
        })
    }

    /** [idle] - почему строка сейчас ничего не меняет: текст вместо подсказки, сама она неактивна; 0 - действует. [note] - тоже вместо
     * подсказки, но строка остается живой. */
    private fun toggle(title: Int, hint: Int, get: () -> Boolean, visible: If = If(), idle: () -> Int = { 0 }, back: Back? = named(get), note: () -> Int = { 0 }, set: (Boolean) -> Unit) {
        val v = row(R.layout.item_rule, title, visible, back, { words(hint) }) { getString(if (get()) R.string.state_on else R.string.state_off) } ?: return
        val about = v.findViewById<TextView>(R.id.hint)
        val sw = v.findViewById<MaterialSwitch>(R.id.toggle)
        v.asSwitchRow(sw); v.setOnClickListener { if (v.isEnabled) sw.toggle() }   // как в pick
        syncs += {
            val why = idle(); val text = listOf(why, note(), hint).firstOrNull { it != 0 } ?: 0
            about.visibility = if (text == 0) View.GONE else View.VISIBLE
            if (text != 0) about.setText(text)
            for (x in listOf(v, v.findViewById(R.id.title), sw)) x.isEnabled = why == 0
            sw.isChecked = get()
        }
        sw.setOnCheckedChangeListener { _, on -> change { set(on) } }
    }

    /** [note] - пояснение под значением, чтец говорит его вместе со строкой. */
    private fun pick(title: Int, value: () -> String, back: Back?, visible: If = If(), note: (() -> String)? = null, click: () -> Unit) {
        val v = row(R.layout.item_picker, title, visible, back, note ?: { "" }, value) ?: return
        v.asButton(); v.clickLabel(getString(R.string.ps_change)); v.setOnClickListener { if (v.isEnabled) click() }   // двойной тап чтеца доходит и до неактивной
        val hint = v.findViewById<TextView>(R.id.hint)
        syncs += { hint.text = value() }
        if (note != null) TextView(this, null, 0, R.style.RowHint).let { (hint.parent as ViewGroup).addView(it); syncs += { it.text = note(); it.visibility = if (it.text.isEmpty()) View.GONE else View.VISIBLE } }
    }

    /** Строка с выбором из списка; [at] - номер нынешнего в [names]. */
    private fun choice(title: Int, names: List<String>, at: () -> Int, visible: If = If(), back: Back? = named(at), hint: Int = 0, set: (Int) -> Unit) =
        pick(title, { names[at()] }, back, visible, if (hint == 0) null else ({ getString(hint) })) { choose(title, names, at(), set) }

    private inline fun <reified E : Enum<E>> choice(title: Int, names: List<Int>, noinline get: () -> E, hint: Int = 0, noinline set: (E) -> Unit) =
        choice(title, names.map { getString(it) }, { get().ordinal }, back = named(get), hint = hint) { set(enumValues<E>()[it]) }

    /** Одно из чисел [all] с пояснением [hint] под строкой; [words] - число словами. */
    private fun <T : Number> oneOf(title: Int, hint: Int, all: List<T>, words: (T) -> String, get: KProperty0<T>, visible: If = If(), set: (T) -> Unit) =
        pick(title, { words(get()) }, named(get), visible, { getString(hint) }) { choose(title, all.map(words), all.indexOf(get()), { set(all[it]) }) }

    /** В чем число и из каких границ его можно ввести. */
    private class Own(val unit: Int, val range: IntRange)
    private fun own(key: String, unit: Int) = Own(unit, BooksFile.OWN.getValue(key))

    /** Число настройки [key]: готовые [all] и свое, по кнопке окна. Свое стоит в списке среди готовых. */
    private fun amount(title: Int, key: String, unit: Int, all: List<Int>, words: (Int) -> String, get: () -> Int, visible: If = If(), note: (() -> String)? = null, back: Back? = keys(key), set: (Int) -> Unit) =
        pick(title, { words(get()) }, back, visible, note) {
            val now = get(); val own = own(key, unit)
            val at = all.indexOfLast { it in 1..now }.let { if (it < 0) all.indexOfFirst { n -> n > 0 } else it + 1 }
            val terms = if (now in all) all else all.take(at) + now + all.drop(at)
            choose(title, terms.map(words), terms.indexOf(now), { set(terms[it]) }) {
                setNeutralButton(R.string.ps_power_enter) { _, _ ->
                    val usual = ((BooksFile.PLAYER_DEFAULTS[key] ?: BooksFile.READING_DEFAULTS.getValue(key)) as Int).takeIf { it in own.range } ?: all.first { it > 0 }
                    dialog = ReaderSheets.number(context, title, own.unit, own.range.first.toFloat(), own.range.last.toFloat(), true, (now.takeIf { it in own.range } ?: usual).toFloat(), usual.toFloat()) { change { set(it.toInt()) } }
                }
            }
        }
    private fun seconds(n: Int) = resources.getQuantityString(R.plurals.ps_seconds, n, n)
    private fun minutes(n: Int) = resources.getQuantityString(R.plurals.ps_minutes, n, n)
    /** Ровные минуты и часы - ими, остальное как ввели. */
    private fun time(sec: Int) = if (sec < 60 || sec % 60 != 0) seconds(sec) else minutes(sec / 60)
    private fun hours(min: Int) = if (min < 60 || min % 60 != 0) minutes(min) else resources.getQuantityString(R.plurals.ps_hours, min / 60, min / 60)

    private fun choose(title: Int, names: List<String>, at: Int, set: (Int) -> Unit, also: MaterialAlertDialogBuilder.() -> Unit = {}) {
        dialog = MaterialAlertDialogBuilder(this).setTitle(title)
            .setSingleChoiceItems(names.toTypedArray(), at) { d, i -> d.dismiss(); change { set(i) } }
            .setNegativeButton(R.string.cancel, null).apply(also).show()
    }

    /** Ползунок: у TalkBack это один элемент "название, значение". Его жест на длинных ползунках прыгает через несколько
     * значений (так решает Material), поэтому по бокам кнопки на один шаг. [from] бывает разным: у крупного шрифта свои нижние границы.
     * [wide] - у какого деления самая длинная подпись, если не у края. [exact] - у ползунка с неровными делениями: значение как есть и
     * окно ввода. */
    private fun slider(title: Int, from: () -> Float, to: Float, step: Float, format: (Float) -> String, get: () -> Float, hint: Int = 0,
                       visible: If = If(), back: Back? = named(get), wide: Float = to, exact: Pair<() -> String, () -> Unit>? = null, set: (Float) -> Unit) {
        val v = row(R.layout.item_slider, title, visible, back, { words(hint) }) { exact?.first?.invoke() ?: format(get()) } ?: return
        if (hint != 0) (v as ViewGroup).addView(TextView(this, null, 0, R.style.RowHint).apply { setText(hint) })
        val s = v.findViewById<Slider>(R.id.slider); val value = v.findViewById<TextView>(R.id.value)
        v.findViewById<TitleValue>(R.id.head).widest = listOf(from(), to, wide).maxOf { value.paint.measureText(format(it)) }
        s.contentDescription = getString(title)
        s.spoken { format(it) }
        s.valueFrom = from(); s.valueTo = to; s.stepSize = step; s.value = s.valueFrom
        syncs += {
            s.valueFrom = from(); s.value = snap(get(), from(), to, step)
            value.text = exact?.first?.invoke() ?: format(get().coerceIn(from(), to))   // введенное числом бывает и между делениями
        }
        fun enter() {
            if (exact != null) { exact.second(); return }
            val whole = step % 1 == 0f; val lo = from(); val usual = usual(back)?.takeIf { it in lo..to }
            dialog = ReaderSheets.number(this, title, R.string.ps_num_value, lo, to, whole, get().coerceIn(lo, to), usual) { change { set(it) } }
        }
        // строка с числом ниже пальца: ловить касания и вокруг нее; ползунок и кнопки свои забирают раньше
        v.findViewById<View>(R.id.head).let { h -> h.setOnClickListener { enter() }; v.addOnLayoutChangeListener { _, l, _, r, _, _, _, _, _ -> v.touchDelegate = TouchDelegate(Rect(0, 0, r - l, maxOf(h.bottom, dp(48))), h) } }
        // действия у кнопок по бокам снимает и ставит отметка "изменено", наше - после нее
        var had: Boolean? = null
        syncs += {
            val own = back?.changed?.invoke() == true
            if (had == null || had == true && !own) for (id in listOf(R.id.less, R.id.greater)) v.findViewById<View>(id).action(getString(R.string.ps_power_enter)) { enter() }
            had = own
        }
        s.addOnChangeListener { _, x, _ -> change { set(x) } }
        for ((id, name, by) in listOf(Triple(R.id.less, R.string.ps_less, -step), Triple(R.id.greater, R.string.ps_greater, step))) v.findViewById<View>(id).run {
            contentDescription = getString(name, getString(title))
            setOnClickListener { s.value = snap(s.value + by, s.valueFrom, to, step); announceForAccessibility(format(s.value)) }
        }
    }

    /** Исходное число строки; у нескольких ключей и не у чисел - null. */
    private fun usual(back: Back?): Float? = back?.key?.let { k -> stores.firstNotNullOfOrNull { it.second[k] } as? Number }?.toFloat()

    private fun words(id: Int) = if (id == 0) "" else getString(id)
    private fun number(v: Float) = ReaderRules.tempo(v, uiLocale)
    private fun sentences(n: Float) = n.toInt().let { resources.getQuantityString(R.plurals.ps_sentences, it, it) }

    /** Все строки из [add] - под кнопкой "Дополнительно". */
    private fun rare(add: () -> Unit) {
        page.rare = true
        if (page.dry) { add(); page.rare = false; return }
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
        val top = into
        top.addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) })
        top.addView(block)
        page.into = block; add(); page.into = top; page.rare = false
        page.showMore = ::show
        show()
    }

    // --- поиск ---

    /** Строки всех вкладок из тех же функций, что их строят: второго списка настроек нет. */
    private fun everyRow(): List<Row> {
        val shown = page
        return tabs.flatMapIndexed { i, t -> page = Page(LinearLayout(this), i, dry = true); t.rows(); page.all }.also { page = shown }
    }

    private fun search() {
        dialog = SettingsSearch(this, everyRow().map { r ->
            val miss = r.visible.miss(); val to = if (miss == null) r.title else miss.row; val on = if (miss == null) r.tab else -1
            SettingsSearch.Item(getString(r.title),
                place = listOf(tabs[r.tab].name, r.head).filter { it != 0 }.joinToString(", ") { getString(it) },
                words = r.about() + " " + words(SettingsSearch.WORDS[r.title] ?: 0),
                why = miss?.let { getString(it.why, words(to)) },
                changed = r.back?.changed?.invoke() == true,
                go = if (to == 0) null else ({ showRow(to, on) }))
        }).dialog
    }

    /** Открыть вкладку со строкой [title] и показать ее глазам и чтецу. Одно название бывает и у шапки, и у колонтитула: [on] - на какой вкладке, -1 -
     * на первой такой. */
    private fun showRow(title: Int, on: Int = -1) {
        val r = everyRow().firstOrNull { it.title == title && (on < 0 || it.tab == on) } ?: return
        if (tabs[r.tab].bars != bars) { startActivity(Intent(this, PlayerSettingsActivity::class.java).putExtra("row", title).putExtra("tab", r.tab).putExtra("bars", !bars)); return }
        findViewById<TabLayout>(R.id.tabs).run { selectTab(getTabAt(shown.indexOf(r.tab))) }
        if (r.rare && !more) { more = true; page.showMore() }
        val v = rows.findViewWithTag<View>(title); val scroll = findViewById<NestedScrollView>(R.id.scroll)
        v.doOnPreDraw {
            val at = Rect(); scroll.offsetDescendantRectToMyCoords(v, at)
            scroll.scrollTo(0, at.top - dp(56))   // чтобы заголовок группы был виден
            ObjectAnimator.ofFloat(v, View.ALPHA, 1f, 0.2f, 1f, 0.2f, 1f).setDuration(1200).start()
        }
        v.requestLayout()
        focusRow(title)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()
    private fun snack(text: String) { snack(findViewById(R.id.root), text) }

    // --- строки вкладок ---

    private fun voiceRows() {
        val p = player
        pick(R.string.ps_voice, ::voiceName, back = null) { voicePick.voice() }
        // включен - голос выше только запасной; настройка общая с RuVoice, поэтому ведет туда
        pick(R.string.fe_title, { EnglishProxy.reader(this, Prefs(this), true)?.label ?: getString(if (Prefs(this).fgOn) R.string.fe_gone else R.string.fe_off) }, back = null, note = { getString(R.string.ps_fe_hint) }) {
            startActivity(Intent(this, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_TAB, SettingsActivity.TAB_VOICE))
        }
        if (ScreenReaders.anyActive(this)) into.addView(TextView(this, null, 0, R.style.SectionHint).apply { setText(R.string.ps_voice_tip) })
        slider(R.string.reader_tempo, { 0.5f }, PlayerRules.MAX_TEMPO, 0.05f, ::number, p::tempo) { p.tempo = Math.round(it * 100) / 100f }
        into.addView(ChipGroup(this).apply {
            var shown = emptyList<Float>()
            syncs += {
                val all = p.tempos
                if (all != shown) { shown = all; removeAllViews(); for (v in all) addView(Chip(context).apply {
                    text = number(v); contentDescription = getString(R.string.reader_tempo_desc, text)
                    setOnClickListener { change { p.tempo = v }; announceForAccessibility(contentDescription) }
                }) }
            }
        })
        into.addView(TextView(this, null, 0, R.style.SectionHint).apply {
            syncs += { text = ReaderSheets.total(context, p.tempo); visibility = if (text.isEmpty()) View.GONE else View.VISIBLE }
        })
        section(R.string.ps_group_sound)
        slider(R.string.ps_loud, { PlayerPrefs.LOUD_MIN }, 3f, 0.1f, { "×${number(it)}" }, p::loudness, R.string.ps_loud_hint) { p.loudness = Math.round(it * 10) / 10f }
        toggle(R.string.ps_clear, R.string.ps_clear_hint, p::clearVoice) { p.clearVoice = it }
        fun level(names: List<Int>, all: List<Int>, unit: Int) = { n: Int -> if (n == 0) getString(R.string.ps_warn_none) else getString(unit, n).let { s -> names.getOrNull(all.indexOf(n) - 1)?.let { "${getString(it)}, $s" } ?: s } }
        PlayerRules.ROOMS.let { all -> amount(R.string.ps_room, "room", R.string.ps_num_percent, all, level(listOf(R.string.ps_room_light, R.string.ps_room_medium, R.string.ps_room_strong), all, R.string.books_percent), p::room, note = { getString(R.string.ps_room_hint) }) { p.room = it } }
        pick(R.string.ps_equalizer, { getString(R.string.rec_open) }, null, equalizer, { getString(R.string.ps_equalizer_hint) }) { openEqualizer() }
        toggle(R.string.ps_tone, R.string.ps_tone_hint, p::engineTone) { p.engineTone = it }
        fun pause(title: Int, get: () -> Int, back: Back, set: (Int) -> Unit) =
            slider(title, { 0f }, PlayerPrefs.MAX_PAUSE.toFloat(), 50f, { getString(R.string.ps_ms, it.toInt()) }, { get().toFloat() }, visible = off(R.string.ps_tone, p::engineTone), back = back) { set(it.toInt()) }
        fun seconds(sec: Int) = resources.getQuantityString(R.plurals.ps_seconds, sec, sec)
        fun long(ms: Int) = if (ms > PlayerPrefs.MAX_PAUSE && ms % 1000 == 0) seconds(ms / 1000) else getString(R.string.ps_ms, ms)
        // ползунок ходит по делениям: короткие паузы точно, длинные по секунде
        fun longPause(title: Int, get: () -> Int, back: Back, set: (Int) -> Unit) =
            slider(title, { 0f }, PlayerRules.PAUSE_STEPS.toFloat(), 1f, { long(PlayerRules.pauseAt(it.toInt())) },
                { PlayerRules.pauseStep(get()).toFloat() }, visible = off(R.string.ps_tone, p::engineTone), back = back, wide = PlayerRules.PAUSE_FINE.toFloat(),
                exact = { long(get()) } to { dialog = ReaderSheets.number(this, title, R.string.ps_num_ms, 0f, PlayerPrefs.LONG_PAUSE.toFloat(), true, get().toFloat(), usual(back)) { change { set(it.toInt()) } } }) { set(PlayerRules.pauseAt(it.toInt())) }
        longPause(R.string.ps_pause_sentence, p::pauseSentence, keys("pauseSentence")) { p.pauseSentence = it }
        longPause(R.string.ps_pause_paragraph, p::pauseParagraph, keys("pauseParagraph")) { p.pauseParagraph = it }
        pause(R.string.ps_pause_comma, p::pauseComma, keys("pauseComma")) { p.pauseComma = it }
        pause(R.string.ps_pause_dash, p::pauseDash, keys("pauseDash")) { p.pauseDash = it }
        slider(R.string.ps_pitch, { 0.5f }, 2f, 0.05f, ::number, p::pitch, visible = off(R.string.ps_tone, p::engineTone)) { p.pitch = it }
        section(R.string.ps_group_aloud)
        toggle(R.string.reader_read_notes, 0, p::footnotes) { p.footnotes = it }
        pick(R.string.signs_book, { getString(R.string.signs_book_about) }, null, If(Need(R.string.ps_need_book, 0) { PlayerService.doc?.let { Layers.of(it.lang) === Layers.RU } == true })) {
            SignsDialog(this, PlayerService.signs, PlayerService.doc?.chess == true, PlayerService::setSigns, { showRow(R.string.signs_pairs) }) { dialog = it }
        }
        rare {
            section(R.string.ps_group_sound)
            PlayerRules.SOFTS.let { all -> amount(R.string.ps_soft, "softVoice", R.string.ps_num_db, all, level(listOf(R.string.ps_soft_light, R.string.ps_soft_strong), all, R.string.ps_db), p::softVoice, note = { getString(R.string.ps_soft_hint) }) { p.softVoice = it } }
            section(R.string.reader_tempo)
            pick(R.string.ps_tempos, { ReaderSheets.tempos(this, p.tempos) }, keys("tempos"), note = { getString(R.string.ps_tempos_about) }) { dialog = ReaderSheets.tempos(this, p, ::sync) }
            oneOf(R.string.ps_tempo_step, R.string.ps_tempo_step_hint, PlayerRules.TEMPO_STEPS, ::number, p::tempoStep) { p.tempoStep = it }
            toggle(R.string.ps_tempo_shared, R.string.ps_tempo_shared_hint, p::tempoShared) { p.tempoShared = it }
            section(R.string.ps_group_inside)
            toggle(R.string.ps_tidy, R.string.ps_tidy_hint, look::tidySpaces) { look.tidySpaces = it }
            fun words(title: Int, hint: Int, names: List<Int>, get: KProperty0<Int>, visible: If = If(), set: (Int) -> Unit) = oneOf(title, hint, names.indices.toList(), { getString(names[it]) }, get, visible, set)
            words(R.string.ps_note_words, R.string.ps_note_words_hint, listOf(R.string.ps_note_both, R.string.ps_note_start, R.string.ps_note_none), p::noteWords, on(R.string.reader_read_notes, p::footnotes)) { p.noteWords = it }
            val notes = on(R.string.reader_read_notes, p::footnotes)
            pick(R.string.ps_note_voice, ::noteVoiceName, keys("noteVoice"), notes, { getString(R.string.ps_note_voice_hint) }) { pickNoteVoice() }
            slider(R.string.ps_note_tempo, { 0.5f }, 2f, 0.05f, { "×${number(it)}" }, p::noteTempo, R.string.ps_note_tempo_hint, notes) { p.noteTempo = Math.round(it * 100) / 100f }
            slider(R.string.ps_note_pitch, { 0.5f }, 2f, 0.05f, { "×${number(it)}" }, p::notePitch, visible = notes) { p.notePitch = Math.round(it * 100) / 100f }
            if (!page.dry) into.addView(MaterialButton(this, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
                setText(R.string.ps_note_play); tag = R.string.ps_note_play; setOnClickListener { hearNote() }
                syncs += { visibility = if (p.footnotes) View.VISIBLE else View.GONE }
            })
            oneOf(R.string.ps_image_words, R.string.ps_image_words_hint, listOf(0, 3, 1, 2), { getString(listOf(R.string.ps_image_all, R.string.ps_image_word, R.string.ps_image_silent, R.string.ps_image_number)[it]) }, p::imageWords) { p.imageWords = it }
            words(R.string.ps_brackets, R.string.ps_brackets_hint, listOf(R.string.ps_brackets_none, R.string.ps_brackets_round, R.string.ps_brackets_square, R.string.ps_brackets_both), p::skipBrackets) { p.skipBrackets = it }
            section(R.string.signs_title)
            fun signs(title: Int, hint: Int, kinds: List<Pair<Int, Int>>, zero: () -> String, get: KProperty0<Int>, set: (Int) -> Unit) =
                oneOf(title, hint, (0..kinds.size).toList(), { if (it == 0) zero() else getString(kinds[it - 1].first) }, get) { set(it) }
            fun engine(kinds: List<Pair<Int, Int>>, get: (Signs) -> Int) = getString(R.string.signs_engine, getString(kinds[get(Signs.of(Prefs(this).rules())) - 1].first).replaceFirstChar { it.lowercase() })
            signs(R.string.signs_pairs, R.string.signs_pairs_hint, SignsDialog.PAIRS, { engine(SignsDialog.PAIRS) { it.pair } }, p::signPairs) { p.signPairs = it }
            signs(R.string.signs_math, R.string.signs_math_hint, SignsDialog.MATH, { engine(SignsDialog.MATH) { it.math } }, p::signMath) { p.signMath = it }
            signs(R.string.signs_chess, R.string.signs_chess_hint, SignsDialog.CHESS, { getString(R.string.signs_chess_auto) }, p::signChess) { p.signChess = it }
            section(R.string.ps_group_pauses)
            words(R.string.ps_breaks, R.string.ps_breaks_hint, listOf(R.string.ps_breaks_plain, R.string.ps_breaks_usual, R.string.ps_breaks_long), p::breakPauses) { p.breakPauses = it }
            pick(R.string.ps_chapter, { chapterSounds().let { all -> if (all.isEmpty()) getString(R.string.ps_warn_none) else if (player.chapterSound == ChapterSound.ALL) getString(R.string.ps_chapter_turns) else ChapterSound.name(all[0].name) } }, keys("chapterSound"), note = { getString(R.string.ps_chapter_hint) }) { pickChapterSound() }
            into.addView(MaterialButton(this, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
                setText(R.string.ps_chapter_play); setOnClickListener { chapterSounds().firstOrNull()?.let(::hearChapterSound) }
                syncs += { visibility = if (chapterSounds().size == 1) View.VISIBLE else View.GONE }
            })
            amount(R.string.ps_lead, "leadIn", R.string.ps_num_ms, PlayerRules.LEAD_INS, { if (it < 0) getString(R.string.ps_lead_auto) else if (it == 0) getString(R.string.ps_warn_none) else getString(R.string.ps_ms, it) }, p::leadIn, note = { getString(R.string.ps_lead_hint) }) { p.leadIn = it }
            pick(R.string.ps_lead_try, { getString(R.string.ps_lead_try_what) }, null) {
                LeadTrial(this, voicePick::sampleBook, { change { p.leadIn = it } }) { trial = null }.let { leading = it; dialog = it.dialog; trial = it.trial }
            }
        }
    }

    private val equalizer by lazy { val has = EffectSession.has(this); If(Need(R.string.ps_need_equalizer, 0) { has }) }
    private val equalizerPanel = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {}
    /** Окно чужое: удалили, пока экран открыт, или прошивка его не пускает - сказать, а не падать. */
    private fun openEqualizer() = try { equalizerPanel.launch(EffectSession.panel(this)) }
        catch (e: ActivityNotFoundException) { snack(getString(R.string.ps_need_equalizer)) }
        catch (e: SecurityException) { snack(getString(R.string.ps_equalizer_closed)) }

    private val sensor by lazy { val has = getSystemService(SensorManager::class.java)?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null; If(Need(R.string.ps_need_sensor, 0) { has }) }

    private fun timerRows() {
        val p = player
        // в своем списке обычного срока может не быть: тогда исходный - ближайший к нему
        val usual = Back({ p.timerMinutes != PlayerRules.nearestTerm(BooksFile.PLAYER_DEFAULTS.getValue("timerMinutes") as Int, p.timerTerms) }, keys("timerMinutes").restore)
        pick(R.string.ps_timer, { ReaderSheets.term(this, p.timerMinutes) }, usual) {
            // несколько глав заводят в листе таймера; здесь они, только если уже выбраны: длинный список теснил бы кнопки окна
            val terms = p.timerTerms + setOf(-1, p.timerMinutes).filter { it < 0 }
            choose(R.string.ps_timer, terms.map { ReaderSheets.term(this, it) }, terms.indexOf(p.timerMinutes), { p.timerMinutes = terms[it] }) {
                setNeutralButton(R.string.ps_terms_edit) { _, _ -> dialog = ReaderSheets.terms(this@PlayerSettingsActivity, p, ::sync) }
            }
        }
        section(R.string.ps_group_start)
        toggle(R.string.ps_timer_every, 0, p::timerEveryStart) { p.timerEveryStart = it }
        toggle(R.string.ps_night, R.string.ps_night_hint, p::timerNight, idle = { if (p.timerEveryStart) R.string.ps_night_idle else 0 }) { p.timerNight = it }
        val night = off(R.string.ps_timer_every, p::timerEveryStart) + on(R.string.ps_night, p::timerNight); val hours = (0..23).map { "$it:00" }
        choice(R.string.ps_night_from, hours, p::timerNightFrom, night) { p.timerNightFrom = it }
        choice(R.string.ps_night_to, hours, p::timerNightTo, night) { p.timerNightTo = it }
        section(R.string.ps_group_stop)
        choice(R.string.ps_warn, listOf(R.string.ps_warn_none, R.string.ps_warn_voice, R.string.ps_warn_fade).map { getString(it) }, { p.timerWarning.coerceIn(0, 2) }, back = keys("timerWarning")) { p.timerWarning = it }
        choice(R.string.ps_fire, listOf(R.string.ps_fire_stop, R.string.ps_fire_pause).map { getString(it) }, { if (p.timerPause) 1 else 0 }, back = keys("timerPause")) { p.timerPause = it == 1 }
        val shakes = sensor + on(R.string.ps_shake, p::motion)
        val stirs = sensor + on(R.string.ps_stir) { p.stirThreshold > 0 }
        val from = { listOf(getString(if (stirs()) R.string.ps_from_quiet else if (shakes()) R.string.ps_from_touch_shake else R.string.ps_from_touch), getString(R.string.ps_from_stop)) }
        section(R.string.ps_group_asleep)
        pick(R.string.ps_from, { from()[if (p.resumeFromAsleep) 0 else 1] }, keys("resumeFromAsleep"), note = {
            val min = p.asleepBackMin
            val back = if (min > 0) getString(R.string.ps_from_back_hint, resources.getQuantityString(R.plurals.ps_minutes_back, min, min))
                else if (p.asleepBack > 0) getString(R.string.ps_from_back_hint, sentences(p.asleepBack.toFloat())) else ""
            (if (p.resumeFromAsleep) getString(if (stirs()) R.string.ps_from_quiet_hint else if (shakes()) R.string.ps_from_shake_hint else R.string.ps_from_touch_hint, back) else getString(R.string.ps_from_stop_hint)) +
                "\n" + getString(R.string.ps_from_other_hint, getString(R.string.reader_asleep))
        }) { choose(R.string.ps_from, from(), if (p.resumeFromAsleep) 0 else 1, { p.resumeFromAsleep = it == 0 }) }
        val asleep = other(R.string.ps_from, p::resumeFromAsleep)
        slider(R.string.ps_asleep_back, { 0f }, 10f, 1f, ::sentences, { p.asleepBack.toFloat() }, visible = asleep + other(R.string.ps_asleep_back_min) { p.asleepBackMin == 0 }, back = keys("asleepBack")) { p.asleepBack = it.toInt() }
        section(R.string.ps_group_motion)
        toggle(R.string.ps_shake, R.string.ps_shake_hint, p::motion, sensor) { p.motion = it }
        // измеренная сила (не из списка) - калибровка датчика: ее не отмечаем и не сбрасываем
        fun strength(key: String, names: List<Pair<Int, Float>>, get: () -> Float) = keys(key).let { k -> Back({ k.changed() && names.any { it.second == get() } }, k.restore) }
        pick(R.string.ps_power, { power(POWERS, p.motionThreshold) }, strength("motionThreshold", POWERS, p::motionThreshold), shakes) {
            tryPower(R.string.ps_power, POWERS, R.string.ps_power_try, player.motionMode == 1, { PlayerRules.MAX_FORCE }, p::motionThreshold) { p.motionThreshold = it }
        }
        toggle(R.string.ps_stir, R.string.ps_stir_hint, { p.stirThreshold > 0 }, sensor, back = Back({ p.stirThreshold == 0f }, keys("stirThreshold").restore)) { if (!it) stirWas = p.stirThreshold; p.stirThreshold = if (it) stirWas else 0f }
        pick(R.string.ps_stir_power, { power(STIRS, p.stirThreshold) }, strength("stirThreshold", STIRS, p::stirThreshold), stirs) {
            // сильнее встряхивания ворочание не бывает
            tryPower(R.string.ps_stir_power, STIRS.filterIndexed { i, s -> i == 0 || !p.motion || s.second < p.motionThreshold }, R.string.ps_stir_try, false, { if (p.motion) p.motionThreshold else PlayerRules.MAX_FORCE }, p::stirThreshold) { p.stirThreshold = it }
        }
        rare {
            choice(R.string.ps_mode, listOf(R.string.ps_mode_any, R.string.ps_mode_window).map { getString(it) }, { p.motionMode.coerceIn(0, 1) }, shakes, keys("motionMode")) { p.motionMode = it }
            toggle(R.string.ps_vibrate, 0, p::motionVibrate, shakes) { p.motionVibrate = it }
            amount(R.string.ps_shake_wait, "shakeSec", R.string.ps_num_sec, PlayerRules.SHAKE_SECS, ::time, p::shakeSec, shakes, { getString(R.string.ps_shake_wait_hint) }) { p.shakeSec = it }
            pick(R.string.ps_tune, { if (stirs()) getString(R.string.ps_tune_values, number(p.stirThreshold), number(p.motionThreshold)) else getString(R.string.ps_tune_value, number(p.motionThreshold)) }, null, shakes) { measure() }
            section(R.string.ps_group_extend)
            amount(R.string.ps_timer_chapter, "timerChapterMin", R.string.ps_num_min, listOf(0, 5, 10, 15), { if (it == 0) getString(R.string.ps_warn_none) else minutes(it) }, p::timerChapterMin, note = { getString(R.string.ps_timer_chapter_hint) }) { p.timerChapterMin = it }
            toggle(R.string.ps_press, R.string.ps_press_hint, p::pressExtends, other(R.string.ps_warn) { p.timerWarning == 2 }) { p.pressExtends = it }   // без затихания не о чем
            val touches = listOf(R.string.ps_touch_always, R.string.ps_touch_end, R.string.ps_warn_none)
            oneOf(R.string.ps_touch, R.string.ps_touch_hint, touches.indices.toList(), { getString(touches[it]) }, p::timerTouch) { p.timerTouch = it }
            toggle(R.string.ps_timer_volume, 0, p::timerVolume) { p.timerVolume = it }
            amount(R.string.ps_extend, "timerMoreMin", R.string.ps_num_min, PlayerRules.MORE_MINS, ::minutes, p::timerMoreMin, note = { getString(R.string.ps_extend_hint) }) { p.timerMoreMin = it }
            section(R.string.ps_group_clock)
            toggle(R.string.ps_again, R.string.ps_again_hint, p::timerAgain, off(R.string.ps_timer_every, p::timerEveryStart)) { p.timerAgain = it }
            // "перед самой остановкой" у встряхивания и касания - это же время, даже когда предупреждения нет
            amount(R.string.ps_warn_ahead, "timerWarnSec", R.string.ps_num_sec, PlayerRules.WARN_SECS, ::time, p::timerWarnSec,
                other(R.string.ps_warn) { p.timerWarning != 0 || p.motion && p.motionMode == 1 || p.timerTouch == 1 }, { getString(R.string.ps_warn_ahead_hint) }) { p.timerWarnSec = it }
            amount(R.string.ps_asleep_back_min, "asleepBackMin", R.string.ps_num_min, listOf(0, 1, 3, 5, 10), { if (it == 0) getString(R.string.ps_warn_none) else ReaderSheets.term(this, it) }, p::asleepBackMin, asleep,
                { getString(R.string.ps_asleep_back_min_hint) }) { p.asleepBackMin = it }
            toggle(R.string.ps_slept_bar, R.string.help_slept_text, look::sleptBar) { look.sleptBar = it }
            toggle(R.string.ps_timer_seconds, R.string.ps_timer_seconds_hint, p::timerSeconds) { p.timerSeconds = it }
            pick(R.string.ps_terms, { p.timerTerms.joinToString(", ") }, keys("timerTerms")) { dialog = ReaderSheets.terms(this, p, ::sync) }
        }
    }

    private fun controlRows() {
        val p = player; val r = look
        section(R.string.ps_group_skip)
        slider(R.string.ps_skip_short, { 1f }, 20f, 1f, ::sentences, { p.skipShort.toFloat() }, back = keys("skipShort")) { p.skipShort = it.toInt() }
        slider(R.string.ps_skip_long, { 2f }, 50f, 1f, ::sentences, { p.skipLong.toFloat() }, back = keys("skipLong")) { p.skipLong = it.toInt() }
        section(R.string.ps_group_others)
        toggle(R.string.ps_music, R.string.ps_music_hint, p::withMusic) { p.withMusic = it }
        section(R.string.ps_group_pause)
        amount(R.string.ps_pause_back, "pauseBack", R.string.ps_num_sentences, listOf(PlayerRules.BACK_AUTO, PlayerRules.BACK_MORE, 0, 1, 2, 3, 5, 10),
            { if (it > 0) sentences(it.toFloat()) else if (it == 0) getString(R.string.ps_pause_back_none) else getString(R.string.ps_pause_back_auto, PlayerRules.rewind(Long.MAX_VALUE, it)) }, p::pauseBack, note = { getString(R.string.ps_pause_back_hint) }) { p.pauseBack = it }
        section(R.string.ps_group_page)
        val rolls = other(R.string.ps_paging, r::scroll)
        choice(R.string.ps_paging, listOf(R.string.ps_paging_pages, R.string.ps_paging_scroll).map { getString(it) }, { if (r.scroll) 1 else 0 }, back = keys("scroll"), hint = R.string.ps_paging_hint) { r.scroll = it == 1 }
        val pages = other(R.string.ps_paging) { !r.scroll }; val turns = pages + other(R.string.ps_flip) { r.turnLook != TurnLook.NONE }
        choice(R.string.ps_flip, listOf(R.string.ps_flip_none, R.string.ps_flip_slide, R.string.ps_flip_cover, R.string.ps_flip_dim, R.string.ps_flip_curl, R.string.ps_flip_bend, R.string.ps_flip_tilt, R.string.ps_flip_fade).map { getString(it) }, { r.turnLook.ordinal }, pages, keys("turnLook"), R.string.ps_flip_hint) { r.turnLook = TurnLook.entries[it] }
        amount(R.string.ps_flip_ms, "turnMs", R.string.ps_num_ms, listOf(150, 300, 500, 800), { getString(R.string.ps_ms, it) }, r::turnMs, turns) { r.turnMs = it }
        toggle(R.string.ps_flip_voice, R.string.ps_flip_voice_hint, r::turnVoice, turns) { r.turnVoice = it }
        slider(R.string.auto_speed, { 60f }, 800f, 10f, { getString(R.string.auto_wpm, it.toInt()) }, { r.autoSpeed.toFloat() }, R.string.auto_speed_hint, back = keys("autoSpeed")) { r.autoSpeed = it.toInt() }
        part(R.string.auto_button, BookAct.AUTO, r::headButtons, emptyList()) { r.headButtons = it }
        pick(R.string.help_title, { getString(R.string.help_what) }, null) { dialog = Help.show(this) }
        rare {
            section(R.string.ps_headset)
            into.addView(TextView(this, null, 0, R.style.SectionHint).apply { setText(R.string.ps_headset_hint) })
            headsetRow(R.string.ps_headset_next, HeadsetKey.NEXT)
            headsetRow(R.string.ps_headset_previous, HeadsetKey.PREVIOUS)
            headsetRow(R.string.ps_headset_stop, HeadsetKey.STOP)
            headsetRow(R.string.ps_headset_forward, HeadsetKey.FAST_FORWARD)
            headsetRow(R.string.ps_headset_rewind, HeadsetKey.REWIND)
            toggle(R.string.ps_headset_sound, R.string.ps_headset_sound_hint, p::headsetMarkSound, If(Need(R.string.ps_need_mark, R.string.ps_headset_next) { HeadsetAct.MARK in p.headset.values })) { p.headsetMarkSound = it }
            toggle(R.string.ps_where, R.string.ps_where_hint, p::whereAloud) { p.whereAloud = it }
            toggle(R.string.ps_second, R.string.ps_second_hint, p::secondPress) { p.secondPress = it }
            amount(R.string.ps_second_sec, "secondPressSec", R.string.ps_num_sec, listOf(5, 10, 20, 30), ::seconds, p::secondPressSec, on(R.string.ps_second, p::secondPress)) { p.secondPressSec = it }
            amount(R.string.ps_mark_back, "markBack", R.string.ps_num_sentences, listOf(0, 1, 2), { if (it == 0) getString(R.string.ps_mark_back_none) else resources.getQuantityString(R.plurals.ps_sentences_before, it, it) }, p::markBack, note = { getString(R.string.ps_mark_back_hint) }) { p.markBack = it }
            toggle(R.string.ps_mark_vibrate, R.string.ps_mark_vibrate_hint, p::markVibrate) { p.markVibrate = it }
            section(R.string.ps_group_gestures)
            toggle(R.string.ps_volume, R.string.ps_volume_hint, r::volumeKeysTurnPages) { r.volumeKeysTurnPages = it }
            // шаг тот же, что у кнопок на экране: сколько в нем предложений, решает короткая перемотка
            val aloud = { listOf(getString(R.string.ps_volume_aloud_usual), getString(R.string.ps_volume_aloud_step, sentences(p.skipShort.toFloat())), getString(R.string.ps_volume_aloud_step, getString(R.string.ps_side_para).lowercase(uiLocale))) }
            pick(R.string.ps_volume_aloud, { aloud()[r.volumeKeysAloud.ordinal] }, keys("volumeKeysAloud"), note = { getString(R.string.ps_volume_aloud_hint) }) {
                choose(R.string.ps_volume_aloud, aloud(), r.volumeKeysAloud.ordinal, { r.volumeKeysAloud = VolumeAloud.entries[it] })
            }
            toggle(R.string.ps_volume_reader, R.string.ps_volume_reader_hint, r::volumeKeysWithReader, on(R.string.ps_volume) { r.volumeKeysTurnPages || r.volumeKeysAloud.act != null } + If(Need(R.string.ps_need_reader, 0) { ScreenReaders.anyActive(this) })) { r.volumeKeysWithReader = it }
            choice(R.string.ps_tap_center, listOf(R.string.ps_tap_center_play, R.string.ps_tap_center_panel, R.string.ps_headset_nothing, R.string.ps_tap_center_word, R.string.ps_tap_center_pause, R.string.ps_tap_center_twice), r::tapCenter, R.string.ps_tap_center_hint) { r.tapCenter = it }
            // без листания касанием остаются палец и кнопки громкости: сказано и в выборе, и под строкой
            fun sides() = listOf(R.string.ps_tap_sides_turn, R.string.ps_tap_sides_forward, R.string.ps_headset_nothing, if (r.scroll) R.string.ps_tap_sides_center else R.string.ps_tap_sides_center_still).map { getString(it) }
            pick(R.string.ps_tap_sides, { sides()[r.tapSides.ordinal] }, keys("tapSides"), note = { getString(
                if (r.scroll || r.tapTop.turns || r.tapBottom.turns || r.tapSides != TapSides.NOTHING && r.tapSides != TapSides.CENTER) R.string.ps_tap_sides_hint else if (r.volumeKeysTurnPages) R.string.ps_tap_sides_volume else R.string.ps_tap_sides_warn) }) {
                choose(R.string.ps_tap_sides, sides(), r.tapSides.ordinal, { r.tapSides = TapSides.entries[it] })
            }
            toggle(R.string.ps_mirror, R.string.ps_mirror_hint, r::tapZonesMirrored, other(R.string.ps_tap_sides) { r.tapSides == TapSides.TURN }) { r.tapZonesMirrored = it }
            choice(R.string.ps_tap_edge, listOf(R.string.ps_tap_edge_third, R.string.ps_tap_edge_quarter).map { getString(it) }, { r.tapEdge - 3 }, other(R.string.ps_tap_sides) { r.tapSides == TapSides.TURN || r.tapSides == TapSides.FORWARD }, keys("tapEdge")) { r.tapEdge = it + 3 }
            val bands = listOf(R.string.ps_tap_band_same, R.string.ps_tap_band_next, R.string.ps_tap_band_prev, R.string.ps_tap_sides_center, R.string.ps_tap_band_rest, R.string.ps_headset_nothing, R.string.ps_tap_band_away, R.string.quick_title)
            choice(R.string.ps_tap_bottom, bands, r::tapBottom, R.string.ps_tap_bottom_hint) { r.tapBottom = it }
            choice(R.string.ps_tap_top, bands, r::tapTop) { r.tapTop = it }
            choice(R.string.ps_tap_band, listOf(R.string.ps_tap_edge_third, R.string.ps_tap_edge_quarter, R.string.ps_tap_band_fifth).map { getString(it) }, { r.tapBand - 3 }, other(R.string.ps_tap_bottom) { r.tapBottom != TapBand.SAME || r.tapTop != TapBand.SAME }, keys("tapBand")) { r.tapBand = it + 3 }
            choice(R.string.ps_hold_text, listOf(R.string.ps_hold_menu, R.string.reader_read_from_here, R.string.pron_menu, R.string.ps_tap_center_play), r::holdText, R.string.ps_hold_text_hint) { r.holdText = it }
            toggle(R.string.ps_from_word, R.string.ps_from_word_hint, r::readFromWord) { r.readFromWord = it }
            amount(R.string.ps_hold_ms, "holdMs", R.string.ps_num_ms, listOf(0, 200, 300, 400), { if (it > 0) getString(R.string.ps_ms, it) else getString(R.string.ps_hold_phone) }, r::holdMs, note = { getString(R.string.ps_hold_ms_hint) }) { r.holdMs = it }
            toggle(R.string.ps_double, R.string.ps_double_hint, r::doubleTap, other(R.string.ps_tap_center) { r.tapCenter != TapCenter.WORD && r.tapCenter != TapCenter.TWICE }) { r.doubleTap = it }
            choice(R.string.ps_edge_light, listOf(R.string.ps_edge_both, R.string.ps_edge_left, R.string.ps_edge_right, R.string.ps_warn_none), r::edgeLight, R.string.ps_edge_light_hint) { r.edgeLight = it }
            choice(R.string.ps_edge_high, listOf(R.string.ps_edge_high_third, R.string.ps_edge_high_two, R.string.ps_edge_high_all).map { getString(it) }, { r.edgeThirds - 1 }, other(R.string.ps_edge_light) { r.edgeLight != EdgeLight.NONE }, keys("edgeThirds"), R.string.ps_edge_high_hint) { r.edgeThirds = it + 1 }
            choice(R.string.ps_two, listOf(R.string.ps_headset_nothing, R.string.ps_full, R.string.ps_two_controls, R.string.ps_two_both, R.string.quick_title), r::twoFingers, R.string.ps_two_hint) { r.twoFingers = it }
            toggle(R.string.ps_swipe_panel, R.string.ps_swipe_panel_hint, r::swipePanel, idle = { if (r.scroll) R.string.ps_swipe_panel_idle else 0 }) { r.swipePanel = it }
            toggle(R.string.ps_swipe_up, R.string.ps_swipe_up_hint, r::swipeUp, idle = { if (r.scroll) R.string.ps_swipe_up_idle else 0 }) { r.swipeUp = it }
            choice(R.string.ps_follow, listOf(R.string.ps_follow_edge, R.string.ps_follow_center).map { getString(it) }, { r.scrollFollow.ordinal }, rolls, keys("scrollFollow")) { r.scrollFollow = ScrollFollow.entries[it] }
            toggle(R.string.ps_smooth, R.string.ps_smooth_hint, r::scrollSmooth, rolls) { r.scrollSmooth = it }
            toggle(R.string.ps_whole, R.string.ps_whole_hint, r::scrollWhole, rolls) { r.scrollWhole = it }
            toggle(R.string.ps_pinch, R.string.ps_pinch_hint, r::pinchFont) { r.pinchFont = it }
            section(R.string.ps_group_bottom)
            val steps = listOf(R.string.ps_skip_short, R.string.ps_side_para, R.string.ps_skip_long, R.string.ps_shade_chapter).map { getString(it) }   // как HeadsetAct.SIDES
            choice(R.string.ps_side_short, steps, { HeadsetAct.SIDES.indexOf(p.sideShort) }, back = keys("sideShort")) { p.sideShort = HeadsetAct.SIDES[it] }
            choice(R.string.ps_side_long, steps, { HeadsetAct.SIDES.indexOf(p.sideLong) }, back = keys("sideLong")) { p.sideLong = HeadsetAct.SIDES[it] }
            toggle(R.string.ps_panel_timer, R.string.ps_panel_timer_hint, p::panelTimer) { p.panelTimer = it }
            val overs = listOf(R.string.ps_touch_always, R.string.ps_back_over_voice, R.string.ps_back_over_never); val pops = other(R.string.ps_back_over) { p.backOver != 2 }
            oneOf(R.string.ps_back_over, R.string.ps_back_over_hint, overs.indices.toList(), { getString(overs[it]) }, p::backOver) { p.backOver = it }
            amount(R.string.ps_reading_shown, "readingSeconds", R.string.ps_num_sec, listOf(5, 10, 30, -1), { if (it > 0) seconds(it) else getString(R.string.ps_reading_stays) }, p::readingSeconds, pops, { getString(if (ScreenReaders.anyActive(this)) R.string.ps_reading_shown_spoken else R.string.ps_reading_shown_hint) }) { p.readingSeconds = it }
            amount(R.string.ps_back_shown, "backSeconds", R.string.ps_num_sec, listOf(5, 10, 30, -1), { if (it > 0) seconds(it) else getString(R.string.ps_back_stays) }, p::backSeconds, pops, note = { getString(if (ScreenReaders.anyActive(this)) R.string.ps_back_shown_spoken else R.string.ps_back_shown_hint) }) { p.backSeconds = it }
            oneOf(R.string.ps_return, R.string.ps_return_hint, listOf(0, 1, 5, 15, -1), { if (it == 0) getString(R.string.ps_back_over_never) else if (it < 0) getString(R.string.ps_touch_always) else minutes(it) }, p::returnMin) { p.returnMin = it }
            section(R.string.ps_group_stops)
            // без фокуса о подсказках книга не знает
            val still = 0   // вместо громкости - пауза
            fun duck(n: Int) = when (n) { 50 -> getString(R.string.ps_navigator_half); 20 -> getString(R.string.ps_navigator_quiet); 10 -> getString(R.string.ps_navigator_faint); still -> getString(R.string.ps_navigator_pause); else -> getString(R.string.ps_navigator_own, n) }
            amount(R.string.ps_navigator, "duckPercent", R.string.ps_num_percent, listOf(50, 20, 10, still), ::duck, { if (p.navigatorPause) still else p.duckPercent }, off(R.string.ps_music, p::withMusic), { getString(R.string.ps_navigator_hint) },
                keys("navigatorPause", "duckPercent")) { p.navigatorPause = it == still; if (it != still) p.duckPercent = it }
            amount(R.string.ps_image, "imageStop", R.string.ps_num_sec, listOf(0, 5, 10, -1), { if (it > 0) seconds(it) else getString(if (it == 0) R.string.ps_warn_none else R.string.ps_image_wait) }, p::imageStop, note = { getString(R.string.ps_image_hint) }) { p.imageStop = it }
            toggle(R.string.ps_call_resume, R.string.ps_call_resume_hint, p::callResume) { p.callResume = it }
            toggle(R.string.ps_face_down, R.string.ps_face_down_hint, p::faceDownPause, sensor) { p.faceDownPause = it }
            amount(R.string.ps_hold, "holdMinutes", R.string.ps_num_min, listOf(10, 30, 60, 180), ::hours, p::holdMinutes, note = { getString(R.string.ps_hold_hint) }) { p.holdMinutes = it }
            toggle(R.string.ps_back_closes, R.string.ps_back_closes_hint, p::backCloses) { p.backCloses = it }
            toggle(R.string.ps_other_closes, R.string.ps_other_closes_hint, p::otherCloses, off(R.string.ps_music, p::withMusic)) { p.otherCloses = it }
            section(R.string.ps_group_shade)
            val shade = HeadsetAct.SHADE.map { Help.act(this, it) }
            choice(R.string.ps_shade_first, shade, { HeadsetAct.SHADE.indexOf(p.shadeFirst) }, back = keys("shadeFirst")) { p.shadeFirst = HeadsetAct.SHADE[it] }
            choice(R.string.ps_shade_second, shade, { HeadsetAct.SHADE.indexOf(p.shadeSecond) }, back = keys("shadeSecond"), hint = R.string.ps_shade_hint) { p.shadeSecond = HeadsetAct.SHADE[it] }
            val parts = listOf(R.string.ps_shade_sleep, R.string.ps_shade_percent, R.string.ps_shade_left, R.string.library_author, R.string.ps_shade_chapter, R.string.ps_shade_say).map { getString(it) }
            pick(R.string.ps_shade_line, { p.shadeLine.joinToString(", ") { parts[it.ordinal] }.ifEmpty { getString(R.string.ps_shade_empty) } }, keys("shadeLine")) {
                val take = BooleanArray(parts.size) { ShadePart.entries[it] in p.shadeLine }
                dialog = MaterialAlertDialogBuilder(this).setTitle(R.string.ps_shade_line).setMultiChoiceItems(parts.toTypedArray(), take) { _, i, on -> take[i] = on }
                    .setPositiveButton(R.string.save) { _, _ -> change { p.shadeLine = ShadePart.entries.filterTo(HashSet()) { take[it.ordinal] } } }
                    .setNegativeButton(R.string.cancel, null).show()
            }
            choice(R.string.ps_note_opens, listOf(R.string.ps_note_book, R.string.ps_note_library, R.string.ps_note_engine).map { getString(it) }, p::noteOpens, back = keys("noteOpens"), hint = R.string.ps_note_opens_hint) { p.noteOpens = it }
            toggle(R.string.ps_say_note, R.string.ps_say_note_hint, p::sayNote) { p.sayNote = it; if (it) askNotify() }
            toggle(R.string.ps_art, R.string.ps_art_hint, p::illustrationArtwork) { p.illustrationArtwork = it }
            choice(R.string.ps_bar, listOf(R.string.ps_bar_book, R.string.ps_bar_chapter).map { getString(it) }, { if (p.barChapter) 1 else 0 }, back = keys("barChapter")) { p.barChapter = it == 1 }
        }
    }

    private fun headsetRow(title: Int, key: HeadsetKey) {
        fun name(a: HeadsetAct) = Help.act(this, a)
        // ключ на все кнопки один, а возвращается только эта
        pick(title, { name(player.headset.getValue(key)) }, Back({ player.headset[key] != key.act }) { player.headset += key to key.act }) {
            val acts = HeadsetAct.entries.filter { it != HeadsetAct.WHERE || player.whereAloud }
            choose(title, acts.map(::name), acts.indexOf(player.headset.getValue(key)), { player.headset += key to acts[it] })
        }
    }

    private fun textRows() {
        val r = look
        // возврат шрифта свой файл не удаляет
        pick(R.string.ps_font, { BUILT_IN[r.typeface]?.let { getString(it) } ?: Fonts.name(r.typeface) }, keys("typeface")) { pickFont() }
        val own = { r.typeface !in BUILT_IN }
        into.addView(MaterialButton(this, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
            setText(R.string.ps_font_delete)
            setOnClickListener { askDeleteFont() }
            syncs += { visibility = if (own()) View.VISIBLE else View.GONE }
        })
        slider(R.string.ps_size, { if (r.large) 28f else 12f }, 64f, 1f, ::number, r::effFontSizeSp, back = keys("fontSizeSp")) { r.fontSizeSp = it }
        toggle(R.string.ps_large, R.string.ps_large_hint, r::large, back = Back(r::large) { r.large = false }) { r.large = it }
        toggle(R.string.ps_bold, 0, r::bold, off(R.string.ps_large, r::large)) { r.bold = it }
        toggle(R.string.ps_page_notes, R.string.ps_page_notes_hint, r::pageNotes, idle = { if (r.scroll) R.string.ps_page_notes_idle else 0 }) { r.pageNotes = it }
        slider(R.string.ps_note_size, { 70f }, 100f, 5f, { getString(R.string.books_percent, it.toInt()) }, { r.noteSize.toFloat() }, R.string.ps_note_size_hint, on(R.string.ps_page_notes, r::pageNotes) + other(R.string.ps_paging) { !r.scroll }, keys("noteSize")) { r.noteSize = it.toInt() }
        section(R.string.ps_group_lines)
        slider(R.string.ps_lines, { if (r.large) 1.4f else 0.9f }, 2f, 0.05f, ::number, r::effLineSpacing, back = keys("lineSpacing")) { r.lineSpacing = it }
        slider(R.string.ps_letters, { 0f }, 0.12f, 0.02f, ::number, r::letterSpacingEm) { r.letterSpacingEm = it }
        slider(R.string.ps_sides, { 0f }, 64f, 2f, ::number, { r.marginDp.toFloat() }, back = keys("marginDp")) { r.marginDp = it.toInt() }
        val lost = { if (r.letterSpacingEm > 0 && SystemType.justifies && ChapterLayout.losesSpacing) R.string.ps_justify_idle else 0 }
        // ширина страницы книги, а не образца: он бывает уже
        fun short() = ChapterLayout.shortLines(r, resources.displayMetrics.widthPixels - 2 * dp(r.marginDp))
        toggle(R.string.ps_justify, 0, r::justify, android8(), lost, note = { if (r.justify && !r.justifyShort && short()) R.string.ps_justify_large else 0 }) { r.justify = it }
        toggle(R.string.ps_justify_short, R.string.ps_justify_short_hint, r::justifyShort, android8() + on(R.string.ps_justify, r::justify), lost) { r.justifyShort = it }
        rare {
            slider(R.string.ps_top, { 0f }, 64f, 2f, ::number, { r.marginTopDp.toFloat() }, back = keys("marginTopDp")) { r.marginTopDp = it.toInt() }
            slider(R.string.ps_bottom, { 0f }, 64f, 2f, ::number, { r.marginBottomDp.toFloat() }, back = keys("marginBottomDp")) { r.marginBottomDp = it.toInt() }
            slider(R.string.ps_para, { 0f }, 1f, 0.1f, ::number, r::paraSpacingEm) { r.paraSpacingEm = it }
            slider(R.string.ps_red, { 0f }, 3f, 0.25f, ::number, r::redLineEm) { r.redLineEm = it }
            choice(R.string.ps_headings, listOf(R.string.ps_headings_normal, R.string.ps_headings_larger, R.string.ps_headings_text), r::headings) { r.headings = it }
            toggle(R.string.ps_head_break, R.string.ps_head_break_hint, r::headBreak) { r.headBreak = it }
            slider(R.string.ps_head_gap, { 0f }, 4f, 0.5f, { if (it > 0) "+${number(it)}" else getString(R.string.ps_head_gap_none) }, r::headGapEm, R.string.ps_head_gap_hint) { r.headGapEm = it }
            choice(R.string.ps_hyphens, Hyphenation.entries.map { it.label }, r::hyphenation, if (Hyphens.rules("ru") == null) R.string.ps_hyphens_none else if (Hyphens.borrowed("ru")) R.string.ps_hyphens_near else 0) { r.hyphenation = it }
            toggle(R.string.ps_widows, R.string.ps_widows_hint, r::widows) { r.widows = it }
        }
    }

    private fun screenRows() {
        val r = look; val p = player
        val themes = ReaderTheme.entries.filter { it != ReaderTheme.LARGE || r.theme == it }
        // с прежней темы "Крупно" уходят на другую: шрифт остается крупным
        fun theme(set: () -> Unit) { val big = r.large; set(); r.large = big }
        val paper = keys("theme")
        choice(R.string.ps_theme, themes.map { getString(it.label) }, { themes.indexOf(r.theme).coerceAtLeast(0) }, back = Back(paper.changed) { theme(paper.restore) }) { theme { r.theme = themes[it] } }
        // исходное - у темы, здесь только быстро туда и обратно
        toggle(R.string.reader_night, R.string.ps_night_theme_hint, { r.night(systemNight()) }, back = null) { theme { r.toggleNight(systemNight()) }; pressed = R.string.reader_night }
        val own = other(R.string.ps_theme) { r.theme == ReaderTheme.OWN }
        fun color(part: ColorDialog.Part, key: String, get: () -> Int, note: () -> String, set: (Int) -> Unit) =
            pick(part.title, { ColorDialog.name(this, get()) }, keys(key), own, note) { dialog = ColorDialog(this, r, part) { change { set(it) } }.dialog }
        color(ColorDialog.Part.BG, "ownBg", r::ownBg, { ColorDialog.textNote(this, r.ownText, r.ownBg) }) { r.ownBg = it }
        color(ColorDialog.Part.TEXT, "ownText", r::ownText, { ColorDialog.textNote(this, r.ownText, r.ownBg) }) { r.ownText = it }
        color(ColorDialog.Part.MARK, "ownMark", r::ownMark, { ColorDialog.markNote(this, r.ownMark, r.ownBg) }) { r.ownMark = it }
        // у тем с контуром фон ровный всегда; строка одна, той половины, что сейчас на странице
        fun picture(title: Int, key: String, night: Boolean, get: () -> String, set: (String) -> Unit) =
            pick(title, { getString(if (Paper.file(Paper.dir(this), get()) == null) R.string.ps_warn_none else R.string.ps_paper_own) }, keys(key),
                other(R.string.ps_theme) { !r.theme.outline && r.night(systemNight()) == night }, { getString(R.string.ps_paper_hint) }) {
                fun find() = try { (if (night) nightPicker else dayPicker).launch(arrayOf("image/*")) } catch (e: ActivityNotFoundException) { snack(getString(R.string.books_no_picker)) }
                if (Paper.file(Paper.dir(this), get()) == null) find()
                else choose(title, listOf(R.string.ps_warn_none, R.string.ps_paper_own).map { getString(it) }, 1, { if (it == 0) set("") }) { setNeutralButton(R.string.ps_paper_pick) { _, _ -> find() } }
            }
        picture(R.string.ps_paper_day, "paperDay", false, r::paperDay) { r.paperDay = it }
        picture(R.string.ps_paper_night, "paperNight", true, r::paperNight) { r.paperNight = it }
        val pictured = other(if (r.theme.outline) R.string.ps_theme else if (r.night(systemNight())) R.string.ps_paper_night else R.string.ps_paper_day) { r.colors(systemNight()).paper != null }
        amount(R.string.ps_paper_veil, "paperVeil", R.string.ps_num_percent, listOf(50, 70, 85), { getString(R.string.books_percent, it) }, r::paperVeil, pictured, { getString(if (r.faint(systemNight())) R.string.ps_paper_faint else R.string.ps_paper_veil_hint) }) { r.paperVeil = it }
        toggle(R.string.ps_paper_tile, R.string.ps_paper_tile_hint, r::paperTile, pictured) { r.paperTile = it }
        section(R.string.ps_group_light)
        // исходное - "как в системе": отметка здесь, а не у ползунка
        toggle(R.string.ps_bright_system, 0, { r.brightness <= -1f }, back = keys("brightness")) {
            r.brightness = if (it) -1f else (Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128) / 255f)
        }
        slider(R.string.ps_bright, { -60f }, 100f, 5f, { if (it < 0) getString(R.string.ps_bright_dim, -it.toInt()) else getString(R.string.ps_bright_value, it.toInt().coerceAtLeast(1)) },
            { r.brightness * 100 }, visible = off(R.string.ps_bright_system) { r.brightness <= -1f }) { r.brightness = it / 100 }
        section(R.string.ps_group_voice_place)
        choice(R.string.ps_highlight, listOf(R.string.ps_highlight_none, R.string.ps_highlight_sentence, R.string.ps_highlight_word).map { getString(it) },
            { if (!r.highlight) 0 else if (p.highlightWord) 2 else 1 }, back = keys("highlight", "highlightWord")) { r.highlight = it > 0; p.highlightWord = it == 2 }
        section(R.string.ps_group_display)
        choice(R.string.ps_screen, listOf(R.string.ps_screen_reading, R.string.ps_screen_always, R.string.ps_screen_never), r::keepScreenOn) { r.keepScreenOn = it }
        pick(R.string.ps_bars, { getString(R.string.ps_bars_hint) }, back = null) { startActivity(Intent(this, PlayerSettingsActivity::class.java).putExtra("bars", true)) }
        rare {
            section(R.string.ps_group_look)
            pick(R.string.ui_look, { getString(R.string.ui_look_hint) }, back = null) { dialog = showUiDialog() }
            toggle(R.string.ps_full, R.string.ps_full_hint, r::fullScreen) { r.fullScreen = it }
            choice(R.string.ps_turn, listOf(R.string.reader_theme_system, R.string.ps_turn_portrait, R.string.ps_turn_landscape, R.string.ps_turn_locked), r::orientation) { r.orientation = it }
            amount(R.string.ps_screen_min, "screenMinutes", R.string.ps_num_min, listOf(0, 2, 5, 10, 30), { if (it > 0) minutes(it) else getString(R.string.ps_screen_min_phone) }, r::screenMinutes,
                off(R.string.ps_screen) { r.keepScreenOn == KeepScreenOn.ALWAYS }, { getString(R.string.ps_screen_min_hint) }) { r.screenMinutes = it }
            toggle(R.string.ps_panel, R.string.ps_panel_hint, { !r.panelHidden }, back = keys("panelHidden")) { r.panelHidden = !it }
            toggle(R.string.ps_dim_images, 0, r::dimImagesAtNight) { r.dimImagesAtNight = it }
            val lit = other(R.string.ps_highlight, r::highlight); val ready = lit + other(R.string.ps_theme) { r.theme != ReaderTheme.OWN }
            val colors = HIGHLIGHT_LABELS.map { getString(it) }; val force = listOf(R.string.ps_marking_weak, R.string.ps_marking_normal, R.string.ps_marking_strong, R.string.ps_marking_line).map { getString(it) }
            choice(R.string.ps_mark_color_day, colors, r::highlightDay, ready) { r.highlightDay = it }
            choice(R.string.ps_mark_color_night, colors, r::highlightNight, ready) { r.highlightNight = it }
            choice(R.string.ps_marking_day, force, { r.markingDay.ordinal }, lit, keys("markingDay")) { r.markingDay = Marking.entries[it] }
            choice(R.string.ps_marking_night, force, { r.markingNight.ordinal }, lit, keys("markingNight")) { r.markingNight = Marking.entries[it] }
            val select = listOf(getString(R.string.ps_select_auto)) + colors.drop(1)
            choice(R.string.ps_select_day, select, r::selectDay, hint = R.string.ps_select_hint) { r.selectDay = it }
            choice(R.string.ps_select_night, select, r::selectNight, hint = R.string.ps_select_hint) { r.selectNight = it }
        }
    }

    // --- "Шапка и колонтитул" ---

    /** Входит ли [t] в набор: точка "изменено" и возврат у каждой строки свои, хотя ключ на всех один. */
    private fun <T> part(title: Int, t: T, all: () -> List<T>, usual: List<T>, set: (List<T>) -> Unit) {
        fun put(on: Boolean) = set(if (on) all() + t else all() - t)
        toggle(title, 0, { t in all() }, back = Back({ (t in all()) != (t in usual) }) { put(t in usual) }) { put(it) }
    }

    private fun headRows() {
        val r = look
        section(R.string.ps_bar_where)
        choice(R.string.ps_header_place, listOf(R.string.ps_header_top, R.string.ps_header_above, R.string.ps_header_below), r::headerPlace) { r.headerPlace = it }
        toggle(R.string.ps_header, R.string.ps_header_hint, r::hideHeader) { r.hideHeader = it }
        section(R.string.ps_bar_look)
        slider(R.string.ps_bar_size, { 12f }, 26f, 1f, { "${it.toInt()}" }, { r.headSize.toFloat() }, back = keys("headSize")) { r.headSize = it.toInt() }
        toggle(R.string.ps_bar_bold, 0, r::headBold) { r.headBold = it }
        toggle(R.string.ps_head_own, R.string.ps_head_own_hint, r::headOwn) { r.headOwn = it }
        section(R.string.ps_bar_show)
        for (h in HeadPart.entries - HeadPart.MARK) part(h.label, h, r::head, HeadPart.parse(BooksFile.READING_DEFAULTS.getValue("head") as String)!!) { r.head = it }
        if (!page.dry) into.addView(TextView(this, null, 0, R.style.SectionHint).apply { setText(R.string.ps_head_hint) })
        acts(R.string.ps_buttons, "headButtons", BookAct.entries, r::headButtons) { r.headButtons = it }
        toggle(R.string.ps_head_image, R.string.ps_head_image_hint, r::headImage) { r.headImage = it }
    }

    private fun footRows() {
        val r = look; val there = other(R.string.ps_foot_place) { r.footPlace != FootPlace.OFF }
        section(R.string.ps_bar_where)
        choice(R.string.ps_foot_place, listOf(R.string.ps_foot_bottom, R.string.ps_header_top, R.string.ps_warn_none), r::footPlace) { r.footPlace = it }
        choice(R.string.ps_foot_when, listOf(R.string.ps_foot_alone, R.string.ps_foot_always).map { getString(it) }, { if (r.footAlways) 1 else 0 }, there, keys("footAlways"), R.string.ps_foot_when_hint) { r.footAlways = it == 1 }
        section(R.string.ps_bar_look)
        slider(R.string.ps_bar_size, { 8f }, 24f, 1f, { "${it.toInt()}" }, { r.footSize.toFloat() }, R.string.ps_foot_size_hint, there, keys("footSize")) { r.footSize = it.toInt() }
        slider(R.string.ps_foot_pad, { 0f }, 16f, 1f, { "${it.toInt()}" }, { r.footPad.toFloat() }, R.string.ps_foot_pad_hint, there, keys("footPad")) { r.footPad = it.toInt() }
        slider(R.string.ps_foot_top_gap, { 0f }, 48f, 1f, { "${it.toInt()}" }, { r.footTop.toFloat() }, R.string.ps_foot_top_gap_hint, there, keys("footTop")) { r.footTop = it.toInt() }
        slider(R.string.ps_foot_bottom_gap, { 0f }, 48f, 1f, { "${it.toInt()}" }, { r.footBottom.toFloat() }, R.string.ps_foot_bottom_gap_hint, there, keys("footBottom")) { r.footBottom = it.toInt() }
        toggle(R.string.ps_bar_bold, 0, r::footBold, there) { r.footBold = it }
        choice(R.string.ps_foot_line, listOf(R.string.ps_warn_none, R.string.ps_foot_line_plain, R.string.ps_foot_line_progress).map { getString(it) }, { r.footLine.ordinal }, there, keys("footLine")) { r.footLine = FootLine.entries[it] }
        section(R.string.ps_bar_show)
        for (f in FootPart.entries) part(f.label, f, r::foot, FootPart.parse(BooksFile.READING_DEFAULTS.getValue("foot") as String)) { r.foot = it }
    }

    private fun quickRows() {
        val r = look
        if (!page.dry) into.addView(TextView(this, null, 0, R.style.SectionHint).apply { setText(R.string.ps_quick_hint) })
        part(R.string.ps_quick_button, BookAct.QUICK, r::headButtons, emptyList()) { r.headButtons = it }
        acts(R.string.ps_quick, "quick", BookAct.entries - BookAct.QUICK, r::quick) { r.quick = it }
    }

    /** Набор кнопок [all]: выбранные первыми и по порядку, стрелка сдвигает на место раньше. */
    private fun acts(title: Int, key: String, all: List<BookAct>, get: () -> List<BookAct>, set: (List<BookAct>) -> Unit) {
        fun names() = get().joinToString(", ") { getString(it.label) }.ifEmpty { getString(R.string.ps_head_none) }
        val v = row(R.layout.item_acts, title, If(), keys(key), { all.joinToString(" ") { getString(it.label) } }, ::names) ?: return
        val box = v.findViewById<LinearLayout>(R.id.acts)
        val lines = all.associateWith { a ->
            val item = layoutInflater.inflate(R.layout.item_rule, box, false); val sw = item.findViewById<MaterialSwitch>(R.id.toggle)
            item.findViewById<View>(R.id.hint).visibility = View.GONE
            item.findViewById<TextView>(R.id.title).run {
                setText(a.label); compoundDrawablePadding = dp(12)
                setCompoundDrawablesRelativeWithIntrinsicBounds(a.icon, 0, 0, 0); TextViewCompat.setCompoundDrawableTintList(this, textColors)
            }
            item.asSwitchRow(sw)
            sw.setOnCheckedChangeListener { _, on -> change { set(if (on) get() + a else get() - a) } }
            val up = MaterialButton(android.view.ContextThemeWrapper(this, R.style.ReaderIcon), null, com.google.android.material.R.attr.materialIconButtonStyle).apply {
                setIconResource(R.drawable.ic_arrow_up); minimumWidth = dp(48); minimumHeight = dp(48)
                contentDescription = getString(R.string.ps_act_up, getString(a.label))
                setOnClickListener {
                    val now = get().toMutableList(); val i = now.indexOf(a); if (i < 1) return@setOnClickListener
                    now.removeAt(i); now.add(i - 1, a); change { set(now) }
                    announceForAccessibility(getString(R.string.ps_act_place, getString(a.label), i))
                }
            }
            LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(item, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)); addView(up)
            }
        }
        syncs += {
            val on = get().filter { it in all }; val want = (on + (all - on)).map(lines::getValue)
            if (box.children.toList() != want) { box.removeAllViews(); want.forEach(box::addView) }
            for ((a, line) in lines) { line.findViewById<MaterialSwitch>(R.id.toggle).isChecked = a in on; line.getChildAt(1).visibility = if (on.indexOf(a) > 0) View.VISIBLE else View.INVISIBLE }
        }
    }

    private fun booksRows() {
        val p = player
        section(R.string.ps_group_list)
        choice(R.string.ps_icon, listOf(R.string.ps_icon_book, R.string.ps_icon_list).map { getString(it) }, { if (p.openList) 1 else 0 }, back = keys("openList")) { p.openList = it == 1 }
        toggle(R.string.ps_shared, R.string.ps_shared_hint, p::readShared) { p.readShared = it }
        toggle(R.string.ps_covers, R.string.ps_covers_hint, p::covers) { p.covers = it }
        toggle(R.string.ps_keep_books, R.string.ps_keep_books_hint, p::keepBooks, android8()) { p.keepBooks = it }
        toggle(R.string.ps_keep_filter, R.string.ps_keep_filter_hint, p::keepFilter) { p.keepFilter = it }
        pick(R.string.places_folder, { PlacesFolder.name(this) ?: getString(R.string.ps_places_off) }, null, note = { PlacesFolder.trouble?.let(::getString) ?: getString(R.string.ps_places_hint) }) { places.show() }
        section(R.string.ps_group_words)
        toggle(R.string.ps_mark_notes, R.string.ps_mark_notes_hint, look::markNotes) { look.markNotes = it }
        toggle(R.string.ps_mark_fixes, R.string.ps_mark_fixes_hint, look::markFixes) { look.markFixes = it }
        toggle(R.string.reader_word_apps, R.string.ps_word_apps_hint, look::wordApps) { look.wordApps = it }
        toggle(R.string.reader_signs, R.string.ps_spell_hint, look::spellWord) { look.spellWord = it }
        section(R.string.ps_group_ahead)
        val ahead = on(R.string.ps_ahead) { p.aheadMinutes > 0 }
        toggle(R.string.ps_ahead, R.string.ps_ahead_hint, ahead, back = keys("aheadMinutes")) { if (!it) aheadWas = p.aheadMinutes; p.aheadMinutes = if (it) aheadWas else 0 }
        amount(R.string.ps_ahead_term, "aheadMinutes", R.string.ps_num_min, AHEAD, ::hours, p::aheadMinutes, ahead, back = Back({ ahead() && p.aheadMinutes != 60 }) { if (ahead()) p.aheadMinutes = 60 }) { p.aheadMinutes = it }
        amount(R.string.ps_ahead_limit, "aheadMb", R.string.ps_num_mb, listOf(100, 200, 500, 1000, 2000, 0), { if (it == 0) getString(R.string.ps_ahead_any) else getString(R.string.ps_mb, it) }, p::aheadMb, ahead) { p.aheadMb = it }
        amount(R.string.ps_ahead_days, "aheadDays", R.string.ps_num_days, listOf(3, 7, 30, 0), { if (it == 0) getString(R.string.ps_ahead_never) else resources.getQuantityString(R.plurals.ps_days, it, it) }, p::aheadDays, ahead) { p.aheadDays = it }
        val made = TextView(this, null, 0, R.style.SectionHint).apply { tag = R.string.ps_ahead_ready }
        val drop = MaterialButton(this, null, com.google.android.material.R.attr.borderlessButtonStyle).apply { setText(R.string.ps_ahead_drop); tag = R.string.ps_ahead_drop }
        fun ask() = thread {   // файлов бывают тысячи
            val root = Ahead.root(applicationContext); val t = Ahead.total(root)
            val book = Ahead.owner(root)?.takeIf { t.bytes > 0 }?.let { PlayerService.store(applicationContext).get(it)?.title }.orEmpty()
            main.post {
                made.text = getString(R.string.ps_ahead_ready, t.ms / 60_000, t.bytes / 1_000_000) + if (book.isEmpty()) "" else "\n" + getString(R.string.ps_ahead_book, book)
                drop.visibility = if (t.bytes > 0) View.VISIBLE else View.GONE
            }
        }
        drop.setOnClickListener { AheadJob.drop(this) { main.post { ask(); snack(getString(R.string.ps_ahead_dropped)); focusRow(R.string.ps_ahead) } } }
        // служба готовит звук и при открытых настройках: число растет на глазах; пересчет, только когда в папках что то сменилось
        var was: Any? = null
        fun watch() {
            if (!made.isAttachedToWindow) return
            if (made.isShown && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) thread {
                val at = Ahead.root(applicationContext).listFiles().orEmpty().map { it.name to it.lastModified() }.toSet()
                main.post { if (at != was) { was = at; ask() } }
            }
            made.postDelayed(::watch, AHEAD_MS)
        }
        if (!page.dry) { into.addView(made); into.addView(drop); made.post(::watch) }   // post у строки ждет, пока она попадет на экран
        var asked: List<Int>? = null   // считать не на каждую правку
        syncs += {
            made.visibility = if (ahead()) View.VISIBLE else View.GONE
            val key = listOf(p.aheadMinutes, p.aheadMb).takeIf { ahead() }
            if (key == null) drop.visibility = View.GONE else if (key != asked) main.postDelayed(::ask, if (asked == null) 0 else 500)
            asked = key
        }
        rare {
            section(R.string.ps_group_list)
            choice(R.string.ps_cover_size, listOf(R.string.ps_cover_usual, R.string.ps_cover_large, R.string.ps_cover_huge).map { getString(it) }, { Covers.SIZES.indexOf(p.coverSize) }, back = keys("coverSize")) { p.coverSize = Covers.SIZES[it] }
            toggle(R.string.ps_full_titles, R.string.ps_full_titles_hint, p::fullTitles) { p.fullTitles = it }
            choice(R.string.ps_about_lines, (0..5).map { if (it == 0) getString(R.string.ps_about_none) else resources.getQuantityString(R.plurals.fixes_lines, it, it) }, p::aboutLines, back = keys("aboutLines"), hint = R.string.ps_about_lines_hint) { p.aboutLines = it }
            section(R.string.ps_group_words)
            choice(R.string.ps_marks_order, MarkOrder.entries.map { it.label }, look::markOrder) { look.markOrder = it }
            choice(R.string.ps_search_order, SEARCH_ORDERS.map { getString(it) }, { if (look.searchNear) 1 else 0 }, back = keys("searchNear")) { look.searchNear = it == 1 }
            section(R.string.pron_title)
            choice(R.string.ps_fix_scope, listOf(R.string.ps_fix_last, R.string.pron_para, R.string.pron_book, R.string.pron_all).map { getString(it) }, { look.fixScope }, back = keys("fixScope"), hint = R.string.ps_fix_scope_hint) { look.fixScope = it }
            section(R.string.ps_group_next)
            fun next(title: Int, hint: Int, names: List<Int>, at: () -> Int, back: Back, set: (Int) -> Unit) = names.map { getString(it) }.let { n ->
                pick(title, { n[at()] }, back, note = { getString(hint) }) { choose(title, n, at(), set) } }
            next(R.string.ps_next_file, R.string.ps_next_file_hint, listOf(R.string.ps_next_go, R.string.ps_next_ask), { if (p.nextFile) 0 else 1 }, keys("nextFile")) { p.nextFile = it == 0 }
            next(R.string.ps_next_series, R.string.ps_next_series_hint, listOf(R.string.ps_next_ask, R.string.ps_next_go, R.string.ps_next_never), p::nextSeries, keys("nextSeries")) { p.nextSeries = it }
            section(R.string.ps_group_record)
            choice(R.string.ps_record, records.map { getString(R.string.ps_record_kbps, it, (AacFile.bytesPerS(it) * 3600 / 1e6).roundToInt()) },
                { records.indexOfLast { it <= p.recordKbps }.coerceAtLeast(0) }, back = keys("recordKbps")) { p.recordKbps = records[it] }
        }
    }
    /** Качество записи, которое берет кодировщик этого телефона. */
    private val records by lazy { AacFile.able(Prefs(this).sampleRate) }

    // --- голос, темп, движение ---

    /** Темп сменили здесь; плееру и открытой книге он уходит в [tell]. */
    private var unsent = false
    private fun sendTempo() {
        if (!unsent) return
        unsent = false
        PlayerService.tempo(this, player.tempo)
    }

    // пак могли поставить, пока экран стоял в фоне
    private val voicePick by lazy { VoicePick(this, { change(it) }) { d, t -> if (d != null) dialog = d; trial = t } }
    private fun packs() = Packs.installed(filesDir)
    private fun voices() = voicePick.voices()
    private fun mainVoice() = voicePick.main()

    private fun voiceName(): String {
        val base = Speaker.label(mainVoice() ?: return getString(R.string.reader_no_voice))
        val own = PlayerService.ownVoice; val v = own.ifEmpty { player.voice }
        return if (v.isEmpty()) getString(R.string.ps_voice_main, base)
            else if (!Speaker.exists(v, SileroModels.speakers(this), packs())) getString(R.string.ps_voice_missing, Speaker.label(v), PlayerService.bookVoice(this)?.let { Speaker.label(it) } ?: base)
            else if (own.isEmpty()) Speaker.label(v) else getString(R.string.ps_voice_own, Speaker.label(v))
    }

    /** Голос, которым читается книга: его пак дает голоса и сноскам. */
    private fun bookVoice() = PlayerService.bookVoice(this) ?: mainVoice()
    private fun packOf(voice: String) = voice.substringBefore('/', "")

    private fun noteVoiceName(): String {
        val v = player.noteVoice.ifEmpty { return getString(R.string.ps_note_voice_same) }
        val fits = bookVoice()?.let { packOf(it) == packOf(v) } == true && v in voices()
        return if (fits) Speaker.label(v) else getString(R.string.ps_note_voice_other, Speaker.label(v))
    }

    private fun pickNoteVoice() {
        val base = bookVoice() ?: run { snack(getString(R.string.reader_no_voice)); return }
        val all = listOf("") + voices().filter { packOf(it) == packOf(base) }
        lateinit var list: VoiceList; lateinit var t: SoundTrial
        fun sound(row: Int) { (dialog as? AlertDialog)?.listView?.let { list.sound(it, row) } }
        t = SoundTrial(this, PlayerService::giveWay, PlayerService::goOn) { sound(-1) }
        dialog = MaterialAlertDialogBuilder(this).setTitle(R.string.ps_note_voice).run {
            list = VoiceList(context, all.map { if (it.isEmpty()) getString(R.string.ps_note_voice_same) else Speaker.label(it) }.toTypedArray()) { i -> if (list.sounding == i) t.stop() else if (voicePick.hear(t, all[i].ifEmpty { base })) sound(i) }
            setSingleChoiceItems(list, all.indexOf(player.noteVoice)) { d, i -> d.dismiss(); change { player.noteVoice = all[i] } }
            setNegativeButton(R.string.cancel, null).setOnDismissListener { trial = null; t.close(); t.goOn() }.show()
        }
        trial = t
    }

    /** Предложение книги со сноской после него: слышно и голос книги, и голос сноски. Сноска - первая в книге, без нее своя фраза. */
    private fun hearNote() {
        sounding?.let { it.stop(); return }   // второе нажатие обрывает
        lateinit var t: SoundTrial
        t = SoundTrial(this, PlayerService::giveWay, PlayerService::goOn) { sounding = null; t.close(); t.goOn() }
        if (!t.take()) { t.stop(); snack(getString(R.string.reader_trouble_focus)); return }
        sounding = t
        val book = voicePick.sampleBook(); val p = book.chapters[0].paras[0]
        val note = PlayerService.doc?.notes?.values?.firstOrNull { n -> n.any { it.text.any(Char::isLetter) } } ?: listOf(p.copy(text = getString(R.string.ps_note_sample)))
        val doc = book.copy(chapters = listOf(Chapter("", listOf(p.copy(notes = listOf(NoteRef(p.text.length, "n", "")))))), notes = mapOf("n" to note))
        t.play(t.reader(doc) { snack(getString(if (it is NoVoiceException) R.string.reader_no_voice else R.string.reader_trouble_failed)) })
    }

    /** Звук окон "Голос книги" и "Подобрать на слух". */
    @VisibleForTesting internal var trial: SoundTrial? = null
    @VisibleForTesting internal var leading: LeadTrial? = null

    /** Кнопка исчезла из-под фокуса чтеца - поставить его на строку [title]. */
    private fun focusRow(title: Int) {
        val v = rows.findViewWithTag<View>(title) ?: return   // "Отменить" нажимают и на другой вкладке
        val s = v.findViewById<View>(R.id.slider)
        v.postDelayed({
            (s ?: v).performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null)   // у строки с ползунком чтец стоит на нем (Slider.spoken)
        }, 500)
    }

    /** Датчик для окна: [hit] - движение сильнее [threshold], [size] - сила каждого. Частота та же, что при чтении: от нее зависят
     * числа. [window] - встряхивание полсекунды, [stir] - ворочание. */
    private fun listener(threshold: Float, window: Boolean, stir: Boolean, size: ((Float) -> Unit)? = null, hit: () -> Unit = {}) =
        MotionListener(this, threshold, hit, size, window, gapMs = if (stir) STIR_GAP_MS else 0)

    private fun power(names: List<Pair<Int, Float>>, v: Float) = names.firstOrNull { it.second == v }?.let { getString(it.first) } ?: getString(R.string.ps_power_own, number(v))

    /** Сила [title] словами из [names] или числом не больше [max]; выбранную тут же можно попробовать, как - [ask]. */
    private fun tryPower(title: Int, names: List<Pair<Int, Float>>, ask: Int, window: Boolean, max: () -> Float, get: () -> Float, set: (Float) -> Unit) {
        val say = TextView(this, null, 0, R.style.SectionHint).apply {
            setPadding(dp(24), dp(12), dp(24), 0); setText(ask)
            ViewCompat.setAccessibilityLiveRegion(this, ViewCompat.ACCESSIBILITY_LIVE_REGION_POLITE)
        }
        val back = Runnable { say.setText(ask) }
        fun attempt() {
            probe?.stop()
            probe = listener(get(), window, stir = title == R.string.ps_stir_power) { Haptics.tick(this); say.setText(R.string.ps_power_hit); say.removeCallbacks(back); say.postDelayed(back, 2000) }.also { it.start() }
        }
        // введенная или измеренная - последней строкой: иначе не видно, что выбрано
        val now = get(); val all = if (names.any { it.second == now }) names.map { it.second } else names.map { it.second } + now
        dialog = MaterialAlertDialogBuilder(this).setTitle(title)
            .setSingleChoiceItems(all.map { power(names, it) }.toTypedArray(), all.indexOf(now)) { _, i ->
                change { set(all[i]) }; attempt()
            }
            .setNeutralButton(R.string.ps_power_enter) { _, _ ->
                val usual = BooksFile.PLAYER_DEFAULTS.getValue(if (title == R.string.ps_power) "motionThreshold" else "stirThreshold") as Float
                dialog = ReaderSheets.force(this, title, get(), minOf(usual, max()), max()) { change { set(it) }; tryPower(title, names, ask, window, max, get, set) }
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
        // весь замер без касаний: экран погас бы раньше и оборвал его
        val say = TextView(this, null, 0, R.style.SectionHint).apply { setPadding(dp(24), dp(12), dp(24), 0); keepScreenOn = true }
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
                last?.run { r.onSuccess { f -> change {}; snack(getString(R.string.ps_font_added, Fonts.name(f.path))) }.onFailure { snack(errorText(it)) } }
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

    // --- звук между главами ---

    @VisibleForTesting internal fun addPaper(uri: Uri, night: Boolean) {
        val app = applicationContext; val back = undo?.values.orEmpty()
        Paper.queue {
            val r = runCatching {
                val now = ReadingPrefs(app); val keep = listOf(now.paperDay, now.paperNight) + back + last?.undo?.values.orEmpty()
                Paper.add(app, Paper.dir(app), uri, keep.filterIsInstance<String>().toSet()).also { if (night) now.paperNight = it else now.paperDay = it }
            }
            // экран за это время могли повернуть или закрыть
            main.post { last?.run { r.onSuccess { change {} }.onFailure { snack(errorText(it)) } } }
        }
    }

    private val sounds by lazy { ChapterSound.dir(this) }
    private fun chapterSounds() = ChapterSound.chosen(sounds, player.chapterSound)

    private fun pickChapterSound() {
        fun find() = try { soundPicker.launch(arrayOf("audio/*", "application/ogg")) } catch (e: ActivityNotFoundException) { snack(getString(R.string.books_no_picker)) }
        if (ChapterSound.list(sounds).isEmpty()) return find()
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }; var ask: AlertDialog? = null
        val d = MaterialAlertDialogBuilder(this).setTitle(R.string.ps_chapter).setView(ScrollView(this).apply { addView(list) })
            .setNegativeButton(R.string.cancel, null).setNeutralButton(R.string.ps_chapter_add) { _, _ -> find() }.setOnDismissListener { sounding?.stop(); ask?.dismiss() }.create()
        fun fill() {
            list.removeAllViews()
            val all = ChapterSound.list(sounds)
            for (f in listOf("", ChapterSound.ALL).take(if (all.size > 1 || player.chapterSound == ChapterSound.ALL) 2 else 1) + all) {
                val v = layoutInflater.inflate(R.layout.item_sound, list, false).also(list::addView); val name = ChapterSound.name(f); val own = f in all
                v.findViewById<RadioButton>(R.id.soundName).run {
                    text = if (own) name else getString(if (f.isEmpty()) R.string.ps_warn_none else R.string.ps_chapter_turns)
                    isChecked = f == player.chapterSound; setOnClickListener { d.dismiss(); change { player.chapterSound = f } }
                }
                v.findViewById<View>(R.id.soundPlay).run { isVisible = own; contentDescription = getString(R.string.ps_chapter_hear, name); tip(); setOnClickListener { hearChapterSound(File(sounds, f)) } }
                v.findViewById<View>(R.id.soundDelete).run {
                    isVisible = own; contentDescription = getString(R.string.ps_chapter_delete, name); tip()
                    setOnClickListener {
                        ask = MaterialAlertDialogBuilder(this@PlayerSettingsActivity).setMessage(getString(R.string.ps_chapter_delete_ask, name)).setNegativeButton(R.string.cancel, null)
                            .setPositiveButton(R.string.delete) { _, _ ->
                                sounding?.stop(); ChapterSound.delete(sounds, f)
                                change { if (player.chapterSound == f || ChapterSound.list(sounds).isEmpty()) player.chapterSound = "" }
                                PlayerService.prefsChanged(); if (ChapterSound.list(sounds).isEmpty()) d.dismiss() else fill()
                            }.show()
                    }
                }
            }
        }
        fill(); d.show(); dialog = d
    }

    /** Взяли один - он и звучит, взяли несколько - они по очереди; очередь, которая уже выбрана, остается. */
    @VisibleForTesting internal fun addChapterSounds(uris: List<Uri>) {
        val app = applicationContext
        Thread {
            val all = uris.map { uri -> runCatching { ChapterSound.add(app, sounds, uri, BookFiles.name(app, uri)) } }
            main.post {
                val got = all.mapNotNull { it.getOrNull() }; val bad = all.firstNotNullOfOrNull { it.exceptionOrNull() }
                if (got.isNotEmpty()) { player.chapterSound = if (got.size > 1 || player.chapterSound == ChapterSound.ALL) ChapterSound.ALL else got[0].first; PlayerService.prefsChanged() }   // и если экран за это время ушел
                last?.run {
                    if (got.isNotEmpty()) change {}
                    snack(if (all.size > 1) listOfNotNull(getString(R.string.ps_chapter_some, got.size, all.size), bad?.let(::errorText)).joinToString(". ") else got.firstOrNull()?.let { (file, cut) ->
                        getString(if (cut) R.string.ps_chapter_cut else R.string.ps_chapter_added, ChapterSound.name(file)) } ?: errorText(bad!!))
                }
            }
        }.start()
    }

    /** Звучит по кнопке "Прослушать". */
    @VisibleForTesting internal var sounding: SoundTrial? = null
    private var heard: File? = null
    private fun hearChapterSound(f: File) {
        sounding?.let { it.stop(); if (heard == f) return }   // второе нажатие обрывает
        val m = MediaPlayer(); lateinit var t: SoundTrial
        t = SoundTrial(this, PlayerService::giveWay, PlayerService::goOn) { m.release(); sounding = null; t.close(); t.goOn() }
        if (!t.take()) { t.stop(); snack(getString(R.string.reader_trouble_focus)); return }
        sounding = t; heard = f
        fun broken() { t.stop(); snack(getString(R.string.ps_chapter_bad)) }
        m.setOnCompletionListener { t.stop() }; m.setOnErrorListener { _, _, _ -> broken(); true }
        try {
            m.setAudioAttributes(SoundTrial.SAMPLE)
            if (PlayerService.testMute) m.setVolume(0f, 0f)
            m.setDataSource(f.path); m.prepare(); m.start()   // свой короткий файл, ждать нечего
        } catch (e: Exception) { broken() }
    }
    /** Открыли окно, а в нем может быть свой звук. */
    override fun onWindowFocusChanged(has: Boolean) { super.onWindowFocusChanged(has); if (!has) sounding?.stop() }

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
        if (!bars) return box.addView(pv)
        // шапка и колонтитул - те же, что в книге; нажимать в образце нечего
        val head = layoutInflater.inflate(R.layout.reader_header, null) as ViewGroup
        for (v in head.children) { v.isClickable = false; v.isFocusable = false }
        frame = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }.also { box.addView(it) }
        barHead = HeadBar(head, look); barFoot = FootView(this, look)
        barHead!!.number.addOnLayoutChangeListener { v, l, _, r, _, ol, _, or, _ -> if (r - l != or - ol) v.post { barHead!!.run { fit(); timeSample(); fit() } } }
    }
    private var frame: LinearLayout? = null
    private var barHead: HeadBar? = null
    private var barFoot: FootView? = null
    /** Таймер в образце заведен: с ним в шапке теснее всего. */
    private fun timeSample() = barHead!!.time(25 * 60_000L, player.timerSeconds, "≈2712 / 2712")

    /** Шапка или колонтитул образца на своем месте у страницы. */
    private fun barSample() {
        val box = frame ?: return; val t = look.colors(systemNight()); val head = barHead!!; val foot = barFoot!!
        box.setBackgroundColor(t.bg)
        fun left(s: Int, min: Int) = getString(s, (this as Context).hours(min))
        val percent = getString(R.string.books_percent, 68); val page = "≈1855 / 2712"; val inside = getString(R.string.reader_head_chapter, "7 / 24"); val chapter = left(R.string.reader_head_chapter, 12); val book = left(R.string.reader_head_book, 320)
        // под кнопками чтения - значит, не в шапке, как в книге
        val row = head.number.parent as ViewGroup; val timer = head[BookAct.TIMER]
        if (player.panelTimer && !look.panelHidden) row.removeView(timer) else if (timer.parent == null) row.addView(timer)
        head.style(ColorStateList.valueOf(t.text))
        head[BookAct.VOICE].text = "×${number(player.tempo)}"
        head.image(true)
        head.show(look.head.mapNotNull { when (it) { HeadPart.PERCENT -> percent; HeadPart.PAGE -> page; HeadPart.INSIDE -> inside; HeadPart.CHAPTER -> chapter; HeadPart.BOOK -> book; HeadPart.MARK -> null } }.map { it.replace(' ', '\u00a0') })
        timeSample()
        foot.style(t.text)
        val f = look.foot; fun on(p: FootPart, s: String) = if (p in f) s else null
        foot.show(listOfNotNull(on(FootPart.TIME, android.text.format.DateFormat.getTimeFormat(this).format(java.util.Date())), on(FootPart.BATTERY, getString(R.string.books_percent, 83))).joinToString("  "),
            listOfNotNull(on(FootPart.TITLE, getString(R.string.foot_title)), on(FootPart.NAME, getString(R.string.foot_name))).joinToString(" · "),
            listOfNotNull(on(FootPart.PERCENT, percent), on(FootPart.PAGE, page), on(FootPart.INSIDE, inside), on(FootPart.CHAPTER, chapter), on(FootPart.BOOK, book)), 0.68f)
        val bar = if (tabs[tab].name == R.string.ps_tab_head) head.number.parent as View else foot.takeIf { look.footPlace != FootPlace.OFF }
        val want = if (bar == null) listOf(pv) else if (if (bar === foot) look.footPlace == FootPlace.TOP else look.headerPlace == HeaderPlace.TOP) listOf(bar, pv) else listOf(pv, bar)
        if (box.children.toList() == want) return
        box.removeAllViews()
        for (v in want) box.addView(v, if (v === pv) LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f) else LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    /** Сверстать образец по нынешним настройкам тем же кодом, что страницы книги. */
    private fun relayout() {
        barSample()
        if (pv.width == 0 || isDestroyed) return
        val b = pages
        if (b != null) b.relayout(pv.textWidth, pv.textHeight)
        else pages = BookPages(sample, pv.textWidth, pv.textHeight, look, TextPaint(), ::shown).also { it.pageAt(0) }
        pv.invalidate()
        window.decorView.let { d -> Paper.sheet(this, look.colors(systemNight()).paper, d.width, d.height) { if (!isDestroyed) pv.sheet = it } }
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
        /** Экран, который сейчас открыт: пока копировали файл, его могли повернуть. */
        private var last: PlayerSettingsActivity? = null
        /** Что стояло до выключения: включат снова - вернется и подобранное на своем датчике. До конца процесса. */
        private var stirWas = PlayerPrefs.STIR
        private var aheadWas = 60
        /** Насколько вперед готовить звук, минут. */
        private val AHEAD = listOf(30, 60, 180, 480)
        /** Порог изменения оси, м/с2. "Обычно" как у AlReaderX, остальные две на глаз: на людях не мерили. */
        private val POWERS = listOf(R.string.ps_power_light to 0.4f, R.string.ps_power_normal to 0.75f, R.string.ps_power_strong to 2.5f)
        private val STIRS = listOf(R.string.ps_stir_faint to 0.2f, R.string.ps_stir_light to PlayerPrefs.STIR, R.string.ps_stir_plain to 0.75f)
        private const val MEASURE_MS = 10_000L
        /** Положить телефон в кровать. */
        private const val LAY_MS = 5000L
        /** Как часто смотреть, прибавилось ли готового звука. */
        private const val AHEAD_MS = 3000L
        /** Своя вибрация в счет не идет. */
        private const val BUZZ_MS = 300L
        private val BUILT_IN = linkedMapOf("serif" to R.string.ps_font_serif, "sans" to R.string.ps_font_sans, "mono" to R.string.ps_font_mono)

        /** Открыть с экрана книги [from], сразу на строке [row] (ее название). Сменилось то, что он читает один раз при создании, - он увидит это сам,
         * когда вернется (ReaderActivity.onResume). */
        fun open(from: Context, row: Int = 0) = from.startActivity(Intent(from, PlayerSettingsActivity::class.java).putExtra("row", row))
    }
}
