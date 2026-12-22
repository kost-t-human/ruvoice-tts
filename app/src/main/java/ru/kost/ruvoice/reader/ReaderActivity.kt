package ru.kost.ruvoice.reader

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.provider.Settings
import android.text.TextPaint
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.annotation.VisibleForTesting
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.IntentCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.TextViewCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.DynamicColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import ru.kost.ruvoice.R
import ru.kost.ruvoice.action
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.book.ImageRef
import ru.kost.ruvoice.clearActions
import ru.kost.ruvoice.clickLabel
import ru.kost.ruvoice.patient
import ru.kost.ruvoice.player.LiveState
import ru.kost.ruvoice.player.PlayerPrefs
import ru.kost.ruvoice.player.PlayerService
import ru.kost.ruvoice.say
import ru.kost.ruvoice.uiLocale
import java.io.FileNotFoundException
import kotlin.math.roundToInt

/**
 * Экран книги: шапка, страница, панель с тремя кнопками. Книгу читает [PlayerService], экран показывает его состояние и шлет
 * команды; звук запускает только человек. Страница идет за голосом, пока ее не перелистнули руками ([Kept.follow]); любой
 * явный переход возвращает ее к чтению.
 */
class ReaderActivity : AppCompatActivity() {
    /** Переживает поворот и смену темы: сверстанные страницы и связь с плеером. */
    class Kept : ViewModel() {
        var link: PlayerLink? = null
        /** Книга на экране; в плеере ее уже может не быть. */
        var uri: String? = null
        var doc: BookDoc? = null
        var pages: BookPages? = null
        /** Под что сверстаны [pages]: размер, шрифт, поля. */
        var look: Any? = null
        var ready: () -> Unit = {}
        /** Страница идет за голосом. */
        var follow = true
        /** Просили открыть, а плеер еще держит прежнюю книгу [before]. */
        var asked: Uri? = null
        var before: BookDoc? = null
        /** Открыта своя иллюстрация: после нее вернуться на ту же страницу, а не к чтению. */
        var inPicture = false
        override fun onCleared() { pages?.close(); link?.release() }
    }

    @VisibleForTesting internal val kept: Kept by lazy { ViewModelProvider(this)[Kept::class.java] }
    private val link get() = kept.link!!
    private val prefs by lazy { ReadingPrefs(this) }
    private val player by lazy { PlayerPrefs(this) }
    @VisibleForTesting internal lateinit var pv: PageView
    private var unwatch: (() -> Unit)? = null
    private var now = NOTHING
    private var toc: TocDialog? = null

    /** Ждем верстки страницы с местом pages.anchor; значение - голос ли ее просил. */
    private var want: Boolean? = null
    /** Человек перешел на паузе: когда новое место дойдет до экрана, фокус чтеца встанет на его абзац. */
    private var landing = false
    /** Яркость, которую ведет палец по левой кромке. */
    private var level: Float? = null

    private val pageNumber: TextView by lazy { findViewById(R.id.pageNumber) }
    private val picture: MaterialButton by lazy { findViewById(R.id.picture) }
    private val tempo: MaterialButton by lazy { findViewById(R.id.tempo) }
    private val timer: MaterialButton by lazy { findViewById(R.id.timer) }
    private val play: MaterialButton by lazy { findViewById(R.id.play) }
    private val back: TextView by lazy { findViewById(R.id.back) }
    private val forward: TextView by lazy { findViewById(R.id.forward) }
    private val pill: MaterialButton by lazy { findViewById(R.id.pill) }
    private val trouble by lazy { Trouble(findViewById(R.id.trouble)) }

    // --- создание ---

    override fun attachBaseContext(base: Context) {
        // шапка, панель и окна берут цвета Material: день или ночь у них та же, что у темы чтения
        val t = ReadingPrefs(base).theme
        delegate.localNightMode = when {
            t == ReaderTheme.SYSTEM -> AppCompatDelegate.MODE_NIGHT_UNSPECIFIED
            t.dark -> AppCompatDelegate.MODE_NIGHT_YES
            else -> AppCompatDelegate.MODE_NIGHT_NO
        }
        super.attachBaseContext(base)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        DynamicColors.applyToActivityIfAvailable(this)
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_reader)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        if (kept.link == null) kept.link = PlayerLink(applicationContext)
        pv = PageView(this)
        findViewById<ViewGroup>(R.id.page).addView(pv, 0)
        paint(); wire()
        kept.ready = ::pagesReady
        pv.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob -> if (r - l != or - ol || b - t != ob - ot) pv.post { fit() } }
        if (savedInstanceState == null) take(intent)
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); setIntent(intent); take(intent) }

    /** Файл из списка книг, "Открыть с помощью" или "Поделиться". Без файла (уведомление, недавние) - то, что открыто. */
    private fun take(i: Intent) {
        if (i.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        val uri = i.data ?: IntentCompat.getParcelableExtra(i, Intent.EXTRA_STREAM, Uri::class.java)
        if (uri != null) open(uri, i.getIntExtra(FROM, -1).takeIf { it >= 0 })
        else if (i.action == Intent.ACTION_SEND) { Toast.makeText(this, R.string.reader_no_file, Toast.LENGTH_LONG).show(); toBooks() }
    }

    private fun open(uri: Uri, from: Int? = null) {
        kept.asked = uri; kept.before = PlayerService.doc; kept.follow = true
        PlayerService.open(this, uri, from, false)
    }

    private fun toBooks(pick: Boolean = false) { BooksActivity.open(this, pick); finish() }

    override fun onStart() {
        super.onStart()
        if (isFinishing) return
        kept.pages?.screenOn = true
        if (kept.inPicture) kept.inPicture = false else kept.follow = true
        trouble.check()
        now = NOTHING; drawn = null
        unwatch = PlayerService.watch(::onState)
        // плеер за это время мог выгрузиться: открыть ту же книгу, без звука (и ту, что не открылась в прошлый раз)
        if (now.uri == null && (kept.asked == null || again)) {
            val last = kept.asked ?: (kept.uri ?: PlayerService.store(this).all().firstOrNull()?.uri)?.let(Uri::parse)
            if (last == null) { toBooks(); return }
            open(last)
        }
        again = false
        link.run { it.removeListener(events); it.addListener(events); controls() }
    }

    /** Экран уже скрывали: просьба открыть книгу, поданная до этого, могла пропасть вместе с плеером. */
    private var again = false

    override fun onStop() {
        unwatch?.invoke(); unwatch = null; again = true
        link.controller?.removeListener(events)
        play.removeCallbacks(tellPreparing); preparing = false
        if (!isChangingConfigurations) {
            kept.pages?.screenOn = false
            if (!kept.inPicture) link.release()   // связь держит плеер, а он картинки
        }
        super.onStop()
    }

    override fun onDestroy() { closeWindow?.invoke(); super.onDestroy() }
    /** Закрыть окно оглавления или поиска: поворот их не сохраняет. */
    private var closeWindow: (() -> Unit)? = null

    /** Шапка и панель цветом страницы: экран выглядит одним листом. */
    private fun paint() {
        val t = theme()
        for (id in listOf(R.id.root, R.id.header, R.id.panel, R.id.state)) findViewById<View>(id).setBackgroundColor(t.bg)
        val ink = ColorStateList.valueOf(t.text)
        for (id in listOf(R.id.picture, R.id.tempo, R.id.timer, R.id.contents, R.id.menu)) findViewById<MaterialButton>(id).let { it.iconTint = ink; it.setTextColor(ink) }
        for (v in listOf(pageNumber, back, forward, findViewById(R.id.stateText))) v.setTextColor(ink)
        for (v in listOf(back, forward)) TextViewCompat.setCompoundDrawableTintList(v, ink)
        if (t.accent != 0) for (b in listOf(play, pill)) {
            b.backgroundTintList = ColorStateList.valueOf(t.accent); b.setTextColor(t.bg); b.iconTint = ColorStateList.valueOf(t.bg)
        }
        // шапка в одну строку при любом шрифте: крупнее 21 dp ее текст не растет, целиком он есть в окнах за этими кнопками
        val top = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 21f, resources.displayMetrics)
        for (v in listOf(pageNumber, tempo, timer)) if (v.textSize > top) v.setTextSize(TypedValue.COMPLEX_UNIT_PX, top)
    }

    /** Ночь ли в приложении, без своей темы экрана. */
    private fun systemNight() = when (AppCompatDelegate.getDefaultNightMode()) {
        AppCompatDelegate.MODE_NIGHT_YES -> true
        AppCompatDelegate.MODE_NIGHT_NO -> false
        else -> applicationContext.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    }
    private fun theme() = prefs.theme.resolve(systemNight())

    private fun wire() {
        val short = player.skipShort; val long = player.skipLong
        fun step(v: View, name: Int, one: (MediaController) -> Unit, many: (MediaController) -> Unit, chapter: Int, chapterName: Int) {
            v.contentDescription = resources.getQuantityString(name, short, short)
            v.setOnClickListener { follow(); link.run(one) }
            v.setOnLongClickListener { follow(); link.run(many); true }
            v.action(resources.getQuantityString(name, long, long)) { follow(); link.run(many) }
            v.action(getString(chapterName)) { chapter(chapter) }
        }
        step(back, R.plurals.player_back, { it.seekToPrevious() }, { it.seekBack() }, -1, R.string.reader_prev_chapter)
        step(forward, R.plurals.player_forward, { it.seekToNext() }, { it.seekForward() }, 1, R.string.reader_next_chapter)
        play.setOnClickListener { val stop = now.playing; link.run { if (stop) it.pause() else it.play() } }
        pageNumber.setOnClickListener {
            where()?.let { w -> Snackbar.make(findViewById(R.id.root), w, Snackbar.LENGTH_LONG).setAnchorView(R.id.panel).setTextMaxLines(6).patient().show() }
        }
        pageNumber.clickLabel(getString(R.string.reader_where))
        tempo.setOnClickListener { ReaderSheets.tempo(this, now.tempo) { v -> link.run { it.setPlaybackSpeed(v) } } }
        timer.setOnClickListener { timerSheet() }
        timer.setOnLongClickListener { if (now.timerLeftMs > 0) command(PlayerService.TIMER_MORE, MORE_MIN) else timerSheet(); true }
        findViewById<View>(R.id.contents).setOnClickListener { contents() }
        findViewById<View>(R.id.menu).setOnClickListener { menu(it) }
        picture.setOnClickListener { now.image?.let(::showPicture) }
        findViewById<View>(R.id.pickAgain).setOnClickListener { toBooks(pick = true) }
        findViewById<View>(R.id.toBooks).setOnClickListener { toBooks() }
        pv.onZone = { z -> if (z == Zone.CENTER) play.performClick() else turnByHand(z) }
        pv.onNote = ::showNote
        pv.onImage = ::showPicture
        pv.onReadHere = { jump(it, play = true) }
        pv.onLongPress = ::pressed
        pv.onEdgeSwipe = ::brighten
        bright()
        requestedOrientation = when (prefs.orientation) {
            ScreenOrientation.SYSTEM -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            ScreenOrientation.PORTRAIT -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            ScreenOrientation.LANDSCAPE -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            ScreenOrientation.LOCKED -> ActivityInfo.SCREEN_ORIENTATION_LOCKED
        }
    }

    // --- команды плееру ---

    private fun command(name: String, value: Int) =
        link.run { it.sendCustomCommand(SessionCommand(name, Bundle.EMPTY), Bundle().apply { putInt(PlayerService.ARG, value) }) }

    /** Явный переход: страница снова идет за чтением; с [land] на паузе и фокус чтеца встанет на новое место. */
    private fun follow(land: Boolean = false) { kept.follow = true; landing = land && !now.playing }

    /** Перейти к месту [offset]; звук только с [play]. */
    private fun jump(offset: Int, play: Boolean = false) {
        follow(land = !play)
        command(PlayerService.SEEK, offset)
        if (play) link.run { it.play() }
    }

    private fun chapter(step: Int) { follow(); command(PlayerService.CHAPTER, step) }

    // --- состояние плеера ---

    private fun onState(s: LiveState) {
        val doc = PlayerService.doc
        if (kept.asked != null) {
            // прежняя книга еще в плеере: ее состояния показывать незачем
            if (doc != null && doc === kept.before && s.uri != null && s.uri != kept.asked.toString()) return
            if (doc != null && s.uri != null) { kept.asked = null; kept.before = null }
        }
        val old = now
        now = s
        controls()
        if (doc == null || s.uri == null) return
        if (doc !== kept.doc) {
            kept.pages?.close()
            kept.pages = null; kept.look = null; want = null; pv.page = null; pv.book = null
            kept.doc = doc; kept.uri = s.uri; kept.follow = true
        }
        if (pv.book == null) fit()
        val b = pv.book ?: return   // View еще без размера, fit() придет из разметки
        if (b.playing != s.playing) b.playing = s.playing
        pv.highlight(s.sentence, if (player.highlightWord && s.wordEnd > s.offset) s.offset until s.wordEnd else null)
        if (old.slept != s.slept) pv.slept(s.slept)
        val at = ReaderRules.place(s)
        if (s.playing) pv.entry = null else if (old.playing || old.uri == null || ReaderRules.place(old) != at) pv.entry = at
        if (want == null && pv.page?.let { ReaderRules.onPage(it, s) } == true) kept.follow = true
        else if (kept.follow) show(at, byVoice = !landing)
        land(); pill()
        toc?.update(where(), chapterNow())
        val on = when (prefs.keepScreenOn) { KeepScreenOn.ALWAYS -> true; KeepScreenOn.NEVER -> false; KeepScreenOn.WHILE_READING -> s.playing }
        if (pv.keepScreenOn != on) pv.keepScreenOn = on
    }

    /** По чему нарисованы шапка и панель: состояние приходит на каждое слово, а меняется в них что то редко. */
    private var drawn: Any? = null

    /** Кнопки, шапка и плашка о сбое по [now] и состоянию контроллера. */
    private fun controls() {
        val s = now; val c = link.controller
        val left = ReaderRules.minutes(s.timerLeftMs)
        val key = listOf(s.playing, s.tempo, s.timerLeftMs < 0, left, s.image, s.uri, kept.asked, kept.doc != null, c?.playbackState, c?.playerError?.message)
        if (key == drawn) return
        drawn = key

        play.setIconResource(if (s.playing) R.drawable.ic_pause else R.drawable.ic_play)
        play.contentDescription = getString(if (s.playing) R.string.player_pause else R.string.player_play)
        val waits = s.playing && c?.playbackState == Player.STATE_BUFFERING
        findViewById<View>(R.id.preparing).visibility = if (waits) View.VISIBLE else View.INVISIBLE
        play.say(if (waits) getString(R.string.reader_preparing) else null)
        if (waits != preparing) { preparing = waits; if (waits) play.postDelayed(tellPreparing, 2000) else play.removeCallbacks(tellPreparing) }

        val t = ReaderRules.tempo(s.tempo, uiLocale)
        tempo.text = "×$t"; tempo.contentDescription = getString(R.string.reader_tempo_desc, t)
        timer.text = if (s.timerLeftMs < 0) getString(R.string.reader_timer_ch) else if (left > 0) "$left" else ""
        timer.contentDescription = if (s.timerLeftMs < 0) getString(R.string.reader_timer_desc_chapter) else if (left > 0) getString(R.string.reader_timer_desc_left, left)
            else getString(R.string.reader_timer_desc_off)
        val on = s.timerLeftMs.compareTo(0)
        if (timer.tag != on) {
            timer.tag = on; timer.clearActions()
            if (on > 0) timer.action(getString(R.string.player_timer_more, MORE_MIN)) { command(PlayerService.TIMER_MORE, MORE_MIN) }
            if (on != 0) timer.action(getString(R.string.reader_timer_off)) { command(PlayerService.TIMER, 0) }
        }
        picture.visibility = if (s.image?.key.isNullOrEmpty()) View.GONE else View.VISIBLE
        picture.contentDescription = s.image?.spokenAlt()?.let { if (it.isEmpty()) getString(R.string.book_illustration) else getString(R.string.reader_image_alt, it) }

        // книга открывается или не открылась; ту, что на экране, не прячем, даже если плеер ее закрыл
        val error = c?.playerError
        val hidden = s.uri == null && (kept.asked != null || kept.doc == null)
        play.isEnabled = !hidden || error == null
        findViewById<View>(R.id.state).visibility = if (hidden) View.VISIBLE else View.GONE
        if (hidden) {
            findViewById<View>(R.id.opening).visibility = if (error == null) View.VISIBLE else View.GONE
            findViewById<TextView>(R.id.stateText).text = if (error == null) getString(R.string.player_opening) else why(error)
            // без книги "Читать" взялось бы за последнюю из списка, а просили эту
            for (id in listOf(R.id.pickAgain, R.id.toBooks)) findViewById<View>(id).visibility = if (error == null) View.GONE else View.VISIBLE
        }
        trouble.show(error?.message?.takeIf { s.uri != null }) { link.run { it.play() } }
    }

    /** Почему книга не открылась. Причина приходит контроллеру по классу исключения. */
    private fun why(e: PlaybackException) = when (e.cause) {
        is FileNotFoundException -> getString(R.string.reader_lost)
        is SecurityException -> getString(R.string.reader_denied)
        else -> getString(R.string.reader_failed, e.message ?: "")
    }

    private var preparing = false
    private val tellPreparing = Runnable { play.announceForAccessibility(getString(R.string.reader_preparing)) }

    private val events = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) = controls()
        override fun onPlaybackStateChanged(state: Int) {
            if (state == Player.STATE_ENDED) Toast.makeText(this@ReaderActivity, R.string.reader_finished, Toast.LENGTH_LONG).show()
        }
    }

    // --- страница ---

    /** Страницы под нынешние размер и вид: нет - верстать, изменились - переверстать; место остается. */
    private fun fit() {
        val doc = kept.doc ?: return
        if (pv.width == 0 || pv.height == 0) return
        val look = listOf(prefs.layoutKey, resources.configuration.fontScale, resources.displayMetrics.density, pv.textWidth, pv.textHeight)
        val b = kept.pages ?: BookPages(doc, pv.textWidth, pv.textHeight, prefs, TextPaint(), { kept.ready() }, PlayerService.images).also {
            it.anchor = ReaderRules.place(now); it.playing = now.playing; kept.pages = it; kept.look = look
        }
        if (kept.look != look) { kept.look = look; b.relayout(pv.textWidth, pv.textHeight) }
        if (pv.book !== b) { pv.book = b; pv.highlight(now.sentence, null); pv.slept(now.slept) }
        show(b.anchor, byVoice = true)
    }

    private fun show(offset: Int, byVoice: Boolean) {
        val b = kept.pages ?: return
        b.anchor = offset
        val p = b.pageAt(offset)
        if (p == null) { want = byVoice; return }   // прежняя страница видна, пока новая верстается
        want = null
        pv.turn(p, byVoice)
        number()
        Looper.myQueue().addIdleHandler { if (kept.pages === b && pv.page === p && want == null) b.next(p)?.let(pv::prepare); false }
    }

    private fun pagesReady() {
        val b = kept.pages ?: return; val v = want
        if (v != null) { show(b.anchor, v); land(); pill() }
        else if (!b.estimated()) pv.turn(pv.page, byVoice = true)   // подпись страницы стала точной
        number()
    }

    private fun turnByHand(z: Zone) {
        val b = kept.pages ?: return; val p = pv.page ?: return
        PlayerService.awake()
        if (want != null) return   // предыдущая еще верстается
        if (if (z == Zone.NEXT) p.endOffset >= b.length else p.startOffset <= 0) return
        landing = false
        show(if (z == Zone.NEXT) p.endOffset else p.startOffset - 1, byVoice = false)
        if (want == null) pv.page?.let { b.anchor = it.startOffset; kept.follow = ReaderRules.onPage(it, now) } else kept.follow = false
        pill()
    }

    private fun number() {
        val (n, all) = pv.page?.let { kept.pages?.number(it) } ?: return
        val about = kept.pages!!.estimated()
        val text = if (about) "≈$n / $all" else "$n / $all"
        if (pageNumber.text.toString() == text) return
        pageNumber.text = text
        pageNumber.contentDescription = getString(if (about) R.string.reader_page_about else R.string.reader_page_of, n, all)
    }

    /** Человек перешел на паузе, и новое место уже на экране: фокус чтеца на его абзац. С задержкой: окно, из которого
     * перешли, закрывается, и чтец в это время сам ищет, куда встать. */
    private fun land() {
        if (!landing || want != null || pv.page?.let { ReaderRules.onPage(it, now) } != true) return
        landing = false
        pv.postDelayed({ if (!now.playing) pv.focusAt(ReaderRules.place(now)) }, 400)
    }

    /** Одна кнопка над панелью: выбор места после сна или возврат к чтению, когда страницу увели руками. */
    private fun pill() {
        val label = if (now.uri == null) 0 else if (ReaderRules.asleep(now)) R.string.reader_asleep else if (!kept.follow) R.string.reader_to_reading else 0
        // выбирают место после сна, глядя на него: внизу страницы кнопка закрыла бы ту самую фразу
        val low = label == R.string.reader_asleep && (pv.lineY(ReaderRules.place(now)) ?: 0f) > pv.height / 2f
        findViewById<View>(R.id.over).let { v ->
            val lp = v.layoutParams as FrameLayout.LayoutParams; val g = if (low) Gravity.TOP else Gravity.BOTTOM
            if (lp.gravity != g) { lp.gravity = g; v.layoutParams = lp }
        }
        val had = pill.tag as? Int ?: 0
        if (label == had) return
        pill.tag = label
        if (label != 0) {
            pill.setText(label)
            pill.setOnClickListener { if (label == R.string.reader_asleep) askAsleep() else { follow(land = true); show(ReaderRules.place(now), byVoice = now.playing); land(); pill() } }
            pill.visibility = View.VISIBLE
            return
        }
        val focused = pill.isAccessibilityFocused
        pill.visibility = View.GONE
        play.announceForAccessibility(getString(if (had == R.string.reader_asleep) R.string.reader_asleep_gone else R.string.reader_to_reading_gone))
        if (focused) play.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null)
    }

    /** После сна два честных места: где человек еще трогал телефон и где чтение встало. Совпали - спрашивать не о чем. */
    private fun askAsleep() {
        val doc = kept.doc ?: return; val s = now; val r = s.slept ?: return
        val touch = { if (player.resumeFromAsleep) { follow(); link.run { it.play() } } else jump(r.first, play = true) }
        if (s.sentence?.contains(r.first) == true) { touch(); return }
        MaterialAlertDialogBuilder(this).setTitle(R.string.reader_asleep_title)
            .setItems(arrayOf(getString(R.string.reader_asleep_touch, ReaderRules.firstWords(doc, r.first)), getString(R.string.reader_asleep_stop, ReaderRules.firstWords(doc, s.offset)))) { _, i ->
                if (i == 0) touch() else jump(s.offset, play = true)
            }.setNegativeButton(R.string.cancel, null).show()
    }

    // --- где я, окна и меню ---

    private fun placeText(offset: Int): String {
        val toc = ReaderRules.toc(kept.doc!!); val b = kept.pages
        val page = b?.number(offset)?.let { (n, all) -> getString(if (b.estimated()) R.string.reader_page_about else R.string.reader_page_of, n, all) }
        return listOfNotNull(ReaderRules.chapterName(toc, ReaderRules.tocIndex(toc, offset)) { getString(R.string.reader_chapter_n, it) }, page).joinToString(". ")
    }

    /** "Где я": глава и страница чтения, а если экран от него ушел, то и что на экране. */
    private fun where(): String? {
        if (kept.doc == null || now.uri == null) return null
        val away = pv.page?.takeIf { want == null && !ReaderRules.onPage(it, now) }?.let { getString(R.string.reader_on_screen, placeText(it.startOffset)) }
        return listOfNotNull(placeText(ReaderRules.place(now)), away).joinToString("\n")
    }

    private fun chapterNow() = ReaderRules.tocIndex(ReaderRules.toc(kept.doc!!), ReaderRules.place(now))

    private fun contents() {
        val doc = kept.doc ?: return; val b = kept.pages ?: return
        toc = TocDialog(this, ReaderRules.toc(doc), b, { jump(it) }, ::chapter, { toc = null }).also { it.update(where(), chapterNow()); closeWindow = it::close }
    }

    private fun timerSheet() = ReaderSheets.timer(this, now.timerLeftMs, player, { command(PlayerService.TIMER, it) }, { command(PlayerService.TIMER_MORE, MORE_MIN) })

    private fun menu(anchor: View) = PopupMenu(this, anchor).run {
        fun item(title: Int, run: () -> Unit) = menu.add(title).setOnMenuItemClickListener { run(); true }
        kept.doc?.takeIf { now.uri != null }?.let { doc ->
            val s = now
            item(R.string.reader_phrase) { textWindow(R.string.reader_phrase, ReaderRules.text(doc, s.sentence ?: s.offset..s.offset), s.sentence?.first ?: s.offset) }
            pv.examined?.let { at -> item(R.string.reader_paragraph) { ReaderRules.para(doc, at).let { textWindow(R.string.reader_paragraph, ReaderRules.text(doc, it.start..it.start + it.text.length), at) } } }
            item(R.string.reader_search) { closeWindow = SearchDialog(this@ReaderActivity, doc, ReaderRules.place(s)) { jump(it) }::close }
        }
        item(if (theme().dark) R.string.reader_day else R.string.reader_night) { prefs.toggleNight(systemNight()); recreate() }
        item(R.string.reader_read_notes) { player.footnotes = !player.footnotes; command(PlayerService.REFRESH, 0) }.setCheckable(true).isChecked = player.footnotes
        item(R.string.reader_books) { toBooks() }
        show()
    }

    /** Кусок книги обычным выделяемым текстом: чтец проходит его по словам и буквам своими средствами. Держит то, на чем
     * открыт; закрытие ничего не перематывает. */
    private fun textWindow(title: Int, text: String, at: Int) {
        val focused = pv.focusedNode
        MaterialAlertDialogBuilder(this).setTitle(title).setMessage(text.ifEmpty { getString(R.string.book_illustration) })
            .setPositiveButton(R.string.reader_read_from_here) { _, _ -> jump(at, play = true) }
            .setNegativeButton(R.string.close, null)
            .setOnDismissListener { pv.refocus(focused) }
            .show().findViewById<TextView>(android.R.id.message)?.run {
                setTextIsSelectable(true)   // стало целью касания: одна строка ниже 48 dp
                minHeight = (48 * resources.displayMetrics.density).roundToInt(); gravity = Gravity.CENTER_VERTICAL
            }
    }

    private fun showNote(id: String) {
        val note = kept.doc?.notes?.get(id) ?: return
        PlayerService.awake()
        val focused = pv.focusedNode
        MaterialAlertDialogBuilder(this).setTitle(R.string.reader_note_title).setMessage(note.joinToString("\n") { it.text })
            .setPositiveButton(R.string.close, null).setOnDismissListener { pv.refocus(focused) }.show()
    }

    private fun showPicture(ref: ImageRef) { kept.inPicture = true; ImageActivity.open(this, ref) }

    /** Долгое нажатие на текст: меню у пальца. */
    private fun pressed(offset: Int, x: Float, y: Float) {
        val host = findViewById<ViewGroup>(R.id.page)
        val at = View(this).apply { translationX = x; translationY = y }
        host.addView(at, 1, 1)
        PopupMenu(this, at).run {
            menu.add(R.string.reader_read_from_here).setOnMenuItemClickListener { jump(offset, play = true); true }
            setOnDismissListener { host.removeView(at) }
            show()
        }
    }

    // --- яркость, касания, кнопки громкости ---

    /** Палец ведет по левой кромке: яркость только этого окна; ниже минимума затемняется сама страница. */
    private fun brighten(dy: Float) {
        val from = level ?: prefs.brightness.takeIf { it > -1f } ?: (Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128) / 255f)
        level = (from - dy / pv.height).coerceIn(-0.6f, 1f)
        prefs.brightness = level!!
        bright(); pv.invalidate()
    }

    private fun bright() {
        val b = prefs.brightness
        window.attributes = window.attributes.apply { screenBrightness = if (b <= -1f) WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE else b.coerceAtLeast(0.01f) }
    }

    /** Касание страницы или панели: человек не спит. Шапка не в счет: "+10 минут" не должно заодно завести таймер заново. */
    private fun touched(e: MotionEvent) {
        val r = Rect(); findViewById<View>(R.id.header).getGlobalVisibleRect(r)
        if (e.y > r.bottom) PlayerService.awake()
    }

    override fun dispatchTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN) { level = null; touched(e) }
        return super.dispatchTouchEvent(e)
    }

    /** Чтец водит пальцем по экрану: касаний при этом нет, есть наведение. */
    override fun dispatchGenericMotionEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_HOVER_ENTER) touched(e)
        return super.dispatchGenericMotionEvent(e)
    }

    /** Громкость листает, пока книга молчит; во время чтения и при экранном чтеце это громкость. */
    private fun turnsPages(key: Int) = (key == KeyEvent.KEYCODE_VOLUME_UP || key == KeyEvent.KEYCODE_VOLUME_DOWN) && !now.playing && prefs.volumeKeysTurnPages &&
        !getSystemService(AccessibilityManager::class.java).isTouchExplorationEnabled

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (!turnsPages(keyCode)) return super.onKeyDown(keyCode, event)
        turnByHand(if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) Zone.PREV else Zone.NEXT)
        return true
    }
    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean = turnsPages(keyCode) || super.onKeyUp(keyCode, event)

    companion object {
        private const val FROM = "from"
        private const val MORE_MIN = 10
        private val NOTHING = LiveState(null, 0, 0, null, 0, false, 1f)

        /** Открыть книгу [uri] на экране, без звука; [fromOffset] null - с сохраненного места. */
        fun open(ctx: Context, uri: Uri, fromOffset: Int? = null) =
            ctx.startActivity(Intent(ctx, ReaderActivity::class.java).setData(uri).putExtra(FROM, fromOffset ?: -1))
    }
}
