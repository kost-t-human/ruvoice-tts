package ru.kost.ruvoice.reader

import android.Manifest
import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.Settings
import android.text.TextPaint
import android.text.format.DateFormat
import android.text.format.Formatter
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.ArrayAdapter
import android.widget.CompoundButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.VisibleForTesting
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.PopupMenu
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.core.os.bundleOf
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.WindowCompat
import androidx.activity.OnBackPressedCallback
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.widget.TextViewCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.android.material.button.MaterialButton
import com.google.android.material.progressindicator.CircularProgressIndicator
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import ru.kost.ruvoice.AccentBatch
import ru.kost.ruvoice.DictLines
import ru.kost.ruvoice.Dicts
import ru.kost.ruvoice.App
import ru.kost.ruvoice.Prefs
import ru.kost.ruvoice.R
import ru.kost.ruvoice.UiLook
import ru.kost.ruvoice.library.Unpack
import ru.kost.ruvoice.tip
import ru.kost.ruvoice.ScreenReaders
import ru.kost.ruvoice.SettingsActivity
import ru.kost.ruvoice.SileroModels
import ru.kost.ruvoice.action
import ru.kost.ruvoice.book.ArchiveTree
import ru.kost.ruvoice.book.BookChoice
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.player.BookFiles
import ru.kost.ruvoice.book.HeadLike
import ru.kost.ruvoice.book.ImageRef
import ru.kost.ruvoice.book.Para
import ru.kost.ruvoice.book.ParaKind
import ru.kost.ruvoice.book.Spaces
import ru.kost.ruvoice.clearActions
import ru.kost.ruvoice.clickLabel
import ru.kost.ruvoice.errorText
import ru.kost.ruvoice.patient
import ru.kost.ruvoice.player.BookEntry
import ru.kost.ruvoice.player.BookRecording
import ru.kost.ruvoice.player.Chapters
import ru.kost.ruvoice.player.Killed
import ru.kost.ruvoice.player.HeadsetAct
import ru.kost.ruvoice.player.LiveState
import ru.kost.ruvoice.player.OwnText
import ru.kost.ruvoice.player.ParaEdit
import ru.kost.ruvoice.player.BackPoint
import ru.kost.ruvoice.player.PlacesFolder
import ru.kost.ruvoice.player.Place
import ru.kost.ruvoice.player.PlayerPrefs
import ru.kost.ruvoice.player.PlayerRules
import ru.kost.ruvoice.player.PlayerRules.TO_MARK
import ru.kost.ruvoice.player.PlayerService
import ru.kost.ruvoice.player.RecordMode
import ru.kost.ruvoice.player.RecordRequest
import ru.kost.ruvoice.player.RecordService
import ru.kost.ruvoice.player.RecordSplit
import ru.kost.ruvoice.player.RecordState
import ru.kost.ruvoice.player.SkipRule
import ru.kost.ruvoice.player.SkipRules
import ru.kost.ruvoice.player.Trouble
import ru.kost.ruvoice.reader.RecordedActivity.Companion.buttons
import ru.kost.ruvoice.reader.RecordedActivity.Companion.handOut
import ru.kost.ruvoice.say
import ru.kost.ruvoice.selectable
import ru.kost.ruvoice.snack
import ru.kost.ruvoice.text.Layers
import ru.kost.ruvoice.text.SignBySign
import ru.kost.ruvoice.uiLocale
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.Date
import java.util.concurrent.Executors
import kotlin.math.hypot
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
        /** Книгу открывают на выбранном месте: страница, которую в ней листали глазами, не нужна. */
        var to: String? = null
        var pages: BookPages? = null
        /** Под что сверстаны [pages]: размер, шрифт, поля. */
        var look: String? = null
        /** Число страниц, записанное в книге, и вид, для которого оно верно (BookEntry.pagesFor). */
        var known: Pair<Int, Int>? = null
        /** Место книги в пачке файлов, если она оттуда. */
        var part: PlayerRules.Part? = null
        var ready: () -> Unit = {}
        /** Страница идет за голосом. */
        var follow = true
            set(v) { field = v; if (v) looked = false }
        /** Страницу показал поиск: "Назад" ведет к голосу. */
        var looked = false
        /** Когда прыгнули последний раз (elapsedRealtime), 0 - "Назад" возвращать некуда. */
        var jumpedAt = 0L
        /** Какая папка открыта в списке книг архива; null - список еще не показан. */
        var archiveDir: List<String>? = null
        /** Просили открыть, а плеер еще держит прежнюю книгу [before]. */
        var asked: Uri? = null
        var before: BookDoc? = null
        /** Кнопка возврата стоит, пока ее не нажмут или не уберут ([PlayerPrefs.backSeconds] без срока). */
        var backStays = false
        /** До каких пор (uptimeMillis) видна кнопка "Вернуться к стр. N"; дальше тот же возврат в меню. */
        var backUntil = 0L
        /** То же у "Вперед к стр. N": она всегда ненадолго. */
        var aheadUntil = 0L
        /** Листается само ([auto]); поворот этого не прерывает. */
        var auto = false
        /** То же у кнопки "К чтению". */
        var readingUntil = 0L
        /** Открыта своя иллюстрация: после нее вернуться на ту же страницу, а не к чтению. */
        var inPicture = false
        /** Место голоса, когда уходили с экрана. */
        var left: Int? = null
        /** Страница, до которой дочитали глазами: -1 - нет, null - еще не прочитана с диска, верстать рано. */
        var view: Int? = -1
        /** Телефон убил прошлое чтение: плеер говорит об этом один раз, строка видна до запуска. */
        var killed: Killed? = null
        /** Номер последней просьбы человека: открыть, читать, пауза. Текст, который писался или ждал чтеца, более новую не перебивает. */
        var turn = 0
        /** Просьба, чей текст еще пишется в файл, 0 - никакая: ничего другого пока не открывать. Допишется и после поворота. */
        var adding = 0
        /** Читать ли вслух то, что добавляется: "Играть" и "Пауза" до его открытия относятся к нему. */
        var aloud = false
        /** Последняя просьба - та, что добавляется. */
        val waits get() = adding != 0 && adding == turn
        var added: (Result<Pair<Uri, Int?>>, Boolean) -> Unit = { _, _ -> }
        /** Продолжить книгу по ярлыку; true - продолжать нечего. */
        var goOn: (Boolean) -> Unit = {}
        /** Чтение запустили не отсюда, а выделением или вставкой: фокус чтеца на кнопку паузы, когда оно пойдет. */
        var toPause = false
        /** Место метки сноски на карточке и той, чью карточку закрыли крестиком. */
        var note: Int? = null
        var noteShut: Int? = null
        /** Заметка, которую пишут: закладка и текст. Поворот закрывает окно, но не должен стоить человеку слов. */
        var draft: Pair<Place, String>? = null
        /** То же у окна "Как читать". */
        var wording: PronounceDialog.Draft? = null
        /** Открыт список непрочитанного в записи: повернутый экран откроет его снова. */
        var missed = false
        /** Правки других книг, чьи слова есть в этой, null - еще не искали; и сказано ли о них на экране. */
        var takes: Takes? = null
        var takesTold = false
        override fun onCleared() { added = { _, _ -> }; goOn = {}; pages?.close(); link?.release() }
    }

    @VisibleForTesting internal val kept: Kept by lazy { ViewModelProvider(this)[Kept::class.java] }
    private val link get() = kept.link!!
    private val prefs by lazy { ReadingPrefs(this) }
    private val player by lazy { PlayerPrefs(this) }
    @VisibleForTesting internal lateinit var pv: PageView
    private var unwatch: (() -> Unit)? = null
    private var now = NOTHING
    @VisibleForTesting internal var toc: TocDialog? = null; private set

    /** Ждем верстки страницы с местом pages.anchor; значение - голос ли ее просил. */
    private var want: Boolean? = null
    /** Человек перешел на паузе: когда новое место дойдет до экрана, фокус чтеца встанет на его абзац. */
    private var landing = false
    /** О возврате на это место чтецу уже сказано: пауза прячет кнопку, а чтение показывает ее снова. */
    private var backTold: BackPoint? = null
    /** Яркость, которую ведет палец по краю страницы. */
    private var level: Float? = null

    private val pageNumber: TextView by lazy { findViewById(R.id.pageNumber) }
    private val heading by lazy { HeadBar(header as ViewGroup, prefs) }
    private val foot by lazy { FootView(this, prefs) }
    private val picture: MaterialButton by lazy { findViewById(R.id.picture) }
    private val tempo: MaterialButton by lazy { findViewById(R.id.tempo) }
    private val timer: MaterialButton by lazy { findViewById(R.id.timer) }
    private val play: MaterialButton by lazy { findViewById(R.id.play) }
    private val toVoice: TextView by lazy { findViewById(R.id.toVoice) }
    private val asleep: TextView by lazy { findViewById(R.id.asleep) }
    private val fromPage: TextView by lazy { findViewById(R.id.fromPage) }
    private val back: TextView by lazy { findViewById(R.id.back) }
    private val forward: TextView by lazy { findViewById(R.id.forward) }
    private val panel: View by lazy { findViewById(R.id.panel) }
    private val pill: MaterialButton by lazy { findViewById(R.id.pill) }
    private val pillClose: MaterialButton by lazy { findViewById(R.id.pillClose) }
    private val noteText: TextView by lazy { findViewById(R.id.noteText) }
    private val noteClose: MaterialButton by lazy { findViewById(R.id.noteClose) }
    private val trouble by lazy { TroubleRow(findViewById(R.id.trouble)) }

    // --- создание ---

    // шапка, панель и окна берут цвета Material: день или ночь у них та же, что у темы чтения
    override fun attachBaseContext(base: Context) = super.attachBaseContext(UiLook.attach(this, base, UiLook.By.READER))

    /** Все настройки, с которыми построен экран: часть их читается один раз при создании. Сказанные подсказки не в счет, их пишет и он сам. */
    private fun view() = listOf(UiLook.key(this), saved.all - TOLD, prefs.layoutKey, player.skipShort, player.skipLong, player.sideShort, player.sideLong, player.panelTimer)
    private val saved by lazy { getSharedPreferences("reading", MODE_PRIVATE) }
    private var away: List<Any>? = null
    /** Пока экран открыт, эти меняют только мимо него: картинка или шрифт докопировались, когда из настроек уже вышли. Подписка слабая, держит ее поле. */
    private val late = SharedPreferences.OnSharedPreferenceChangeListener { _, k -> if (k in LATE && lifecycle.currentState == Lifecycle.State.RESUMED) recreate() }

    override fun onPause() { super.onPause(); away = view() }
    /** Пока его не было, вид сменили: в настройках, импортом, файлом мест. Остальное и чтение берут на ходу, а от лишней перестройки чтец теряет фокус. */
    override fun onResume() { super.onResume(); if (away != null && away != view()) recreate() }

    override fun onCreate(savedInstanceState: Bundle?) {
        UiLook.paint(this)
        super.onCreate(savedInstanceState)
        saved.registerOnSharedPreferenceChangeListener(late)
        bars()
        setContentView(R.layout.activity_reader)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { v, insets ->
            // во весь экран строка состояния и кнопки ложатся поверх: с каждым окном они возвращаются, и страница переверстывалась бы
            val bars = insets.getInsets(if (full()) WindowInsetsCompat.Type.displayCutout() else WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        if (kept.link == null) kept.link = PlayerLink(applicationContext)
        pv = PageView(this); pv.scroll = prefs.scroll
        findViewById<ViewGroup>(R.id.page).addView(pv, 0)
        paint(); wire(); fullScreen(); headerPlace()
        onBackPressedDispatcher.addCallback(this, leaving); onBackPressedDispatcher.addCallback(this, returning); onBackPressedDispatcher.addCallback(this, controlsBack); onBackPressedDispatcher.addCallback(this, selectBack)   // последний - первый
        window.decorView.addOnLayoutChangeListener { v, l, t, r, b, ol, ot, or, ob -> if (r - l != or - ol || b - t != ob - ot) v.post(::sheet) }
        window.decorView.post(::sheet)   // экрану после recreate() система отдает прежнее окно, его размер уже не сменится
        // срок кнопок возврата идет и через поворот
        fun left(until: Long) = until - SystemClock.uptimeMillis()
        if (left(kept.backUntil) > 0) pv.postDelayed(::pill, left(kept.backUntil) + 50)
        if (left(kept.readingUntil) > 0) pv.postDelayed(readingOver, left(kept.readingUntil) + 50)
        kept.ready = ::pagesReady; kept.added = ::added; kept.goOn = { goOn(it) }
        pv.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob -> if (r - l != or - ol || b - t != ob - ot) pv.post { fit() } }
        savedInstanceState?.getBundle(RECORD)?.run { asking = RecordRequest(getString("uri")!!, getInt("from")..getInt("to"), RecordSplit.valueOf(getString("split")!!), getFloat("tempo"), Uri.EMPTY, getString("title")!!, getInt("kbps")); askingHow = RecordMode.valueOf(getString("mode")!!) }
        // процесс выгружали: книга та, к которой писали заметку, откроется другая - заметку в эту запишет onState
        if (kept.uri == null) savedInstanceState?.getBundle(DRAFT)?.run { kept.uri = getString("uri"); kept.draft = Place(getInt("offset"), getLong("at"), getString("words")!!, getString("note")!!, getLong("noteAt")) to getString("text")!! }
        recorder.state.observe(this, ::onRecord)
        if (kept.missed) missed()
        if (savedInstanceState == null) take(intent)
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        asking?.let { out.putBundle(RECORD, bundleOf("uri" to it.uri, "from" to it.chapters.first, "to" to it.chapters.last, "split" to it.split.name, "tempo" to it.tempo, "title" to it.title, "kbps" to it.kbps, "mode" to askingHow.name)) }
        kept.draft?.let { (p, text) -> out.putBundle(DRAFT, bundleOf("uri" to kept.uri, "offset" to p.offset, "at" to p.at, "words" to p.words, "note" to p.note, "noteAt" to p.noteAt, "text" to text)) }
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); setIntent(intent); take(intent) }

    /** Файл из списка книг, "Открыть с помощью" или "Поделиться". Без файла (уведомление, недавние) - то, что открыто. */
    private fun take(i: Intent) {
        if (i.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        val uri = i.data ?: IntentCompat.getParcelableExtra(i, Intent.EXTRA_STREAM, Uri::class.java)
        val shared = ReaderRules.readsShared(i.action, player.readShared)
        if (uri != null && uri.scheme == "file" && foreign(uri)) { Toast.makeText(this, R.string.reader_no_file, Toast.LENGTH_LONG).show(); toBooks() }
        else if (uri != null && i.action == PINNED) takePinned(uri)
        else if (uri != null) { takeFile(uri, play = shared || aloud == uri); aloud = null }
        else when (i.action) {
            Intent.ACTION_SEND -> takeText(i.getCharSequenceExtra(Intent.EXTRA_TEXT), play = shared)   // без просьбы в настройках чужой текст не звучит
            Intent.ACTION_PROCESS_TEXT -> takeText(i.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT), play = true)
            PASTE -> pasted?.let { pasted = null; takeText(it, play = true) }
            CONTINUE -> goOn()
            MISSED -> missed()
            PICKED -> picked?.let { picked = null; takeAll(it) }
            Intent.ACTION_SEND_MULTIPLE -> takeAll((IntentCompat.getParcelableArrayListExtra(i, Intent.EXTRA_STREAM, Uri::class.java) as List<*>?).orEmpty().filterIsInstance<Uri>(), play = shared)   // прислать могут что угодно
        }
    }

    /** Ярлык книги. Из списка ее могли убрать: файл из библиотеки откроется и так, а без права на файл или без самого файла
     * обещать сохраненное место нельзя. */
    private fun takePinned(uri: Uri) {
        again = false; val k = kept; val turn = ++k.turn
        disk({ PlayerService.store(this).get("$uri") != null || try { contentResolver.openFileDescriptor(uri, "r")?.close() != null } catch (e: Exception) { false } }) { there ->
            if (k.turn != turn) return@disk
            if (there) takeFile(uri, play = false) else { Toast.makeText(this, R.string.reader_pin_gone, Toast.LENGTH_LONG).show(); toBooks() }
        }
    }

    /** Открыть файл; [play] - и читать, когда договорит чтец. */
    private fun takeFile(uri: Uri, play: Boolean) {
        again = false; val k = kept; val turn = ++k.turn
        open(uri)
        if (play) Handler(Looper.getMainLooper()).postDelayed({ if (k.turn == turn) k.added(Result.success(uri to null), true) }, calmMs())
    }

    /** Несколько файлов сразу: читаются подряд, открывается первый. */
    private fun takeAll(uris: List<Uri>, play: Boolean = false) {
        val files = uris.distinct().filter { it.scheme != "file" || !foreign(it) && !OwnText.mine(it.toString()) }
        if (files.isEmpty()) { Toast.makeText(this, R.string.reader_no_file, Toast.LENGTH_LONG).show(); toBooks(); return }
        if (files.size == 1) { takeFile(files[0], play); return }
        val k = kept; val turn = ++k.turn; val app = applicationContext
        again = false
        k.adding = turn; k.aloud = play; controls()
        val calm = SystemClock.uptimeMillis() + if (play) calmMs() else 0
        fun done(r: Result<PlayerService.Companion.Added>) {
            if (k.adding == turn) k.adding = 0
            if (r.exceptionOrNull() is InterruptedException) return   // попросили другую книгу
            r.onSuccess { a ->
                val left = listOfNotNull(if (a.over > 0) getString(R.string.books_over, files.size - a.over, a.over) else null, if (a.failed > 0) getString(R.string.books_unread, a.failed) else null)
                if (left.isNotEmpty()) Toast.makeText(app, left.joinToString("\n"), Toast.LENGTH_LONG).show()
            }
            if (k.turn == turn) k.added(r.map { it.first to null }, k.aloud)   // как у текста: более новую просьбу не перебивать
        }
        PlayerService.addAll(this, files) { r ->
            val wait = calm - SystemClock.uptimeMillis()   // файлы пишутся и сами: чтец мог уже договорить
            if (wait <= 0 || r.exceptionOrNull() is InterruptedException) done(r) else Handler(Looper.getMainLooper()).postDelayed({ done(r) }, wait)
        }
    }

    /** Ярлык "Продолжить книгу": какую, решает плеер - открытую, а без нее последнюю. Поворот просьбу не теряет, более новая
     * просьба ее отменяет. */
    private fun goOn() {
        val k = kept; val turn = ++k.turn; val store = PlayerService.store(this); val wait = calmMs()
        io.execute {
            val none = store.last() == null
            Handler(Looper.getMainLooper()).postDelayed({ if (k.turn == turn) k.goOn(none) }, wait)
        }
    }

    private fun goOn(none: Boolean) {
        if (isFinishing || unwatch == null) return   // с экрана уже ушли
        if (none) toBooks() else { kept.toPause = true; read() }
    }

    /** Чтец называет открывшийся экран: первая фраза не должна лечь на его голос. */
    private fun calmMs() = calmForTest ?: if (getSystemService(AccessibilityManager::class.java).isTouchExplorationEnabled) 700L else 0

    private fun takeText(raw: CharSequence?, play: Boolean) {
        val text = OwnText.prepare(raw?.toString().orEmpty())
        if (text == null) { toBooks(link = true); return }
        if (text.isEmpty()) { Toast.makeText(this, if (play || !raw.isNullOrBlank()) R.string.reader_no_text else R.string.reader_no_file, Toast.LENGTH_LONG).show(); toBooks(); return }
        val at = Date(); val k = kept; val turn = ++k.turn
        val title = getString(R.string.own_text_title, "${DateFormat.format(DateFormat.getBestDateTimePattern(uiLocale, "ddMM"), at)}, ${DateFormat.getTimeFormat(this).format(at)}")
        again = false; k.adding = turn; k.aloud = play; controls()
        val wait = if (play) calmMs() else 0
        PlayerService.addText(this, text, title) { Handler(Looper.getMainLooper()).postDelayed({
            if (k.adding == turn) k.adding = 0
            if (k.turn == turn) k.added(it, k.aloud)   // иначе текст просто остается в списке
        }, wait) }
    }

    private fun added(r: Result<Pair<Uri, Int?>>, play: Boolean) {
        if (isFinishing) return
        r.fold({ (uri, from) -> if (play) tried = true; open(uri, from, play) }) {
            Toast.makeText(this, getString(R.string.reader_not_saved, it.message ?: ""), Toast.LENGTH_LONG).show()
            if (now.uri == null) toBooks() else controls()   // "Играть" к нему уже не относится
        }
    }

    /** Ссылка на внутренний файл самого приложения: свои копии книг открывать можно, остальное прислали чужие. */
    private fun foreign(uri: Uri) = try { BookRules.inside(File(uri.path.orEmpty()).canonicalPath, packageName, File(filesDir, "books").canonicalPath) }
        catch (e: IOException) { true }   // file:///x%00

    /** [pick] - какую книгу взять из архива [uri]. */
    private fun open(uri: Uri, from: Int? = null, play: Boolean = false, pick: String? = null) {
        if (uri.toString() != kept.uri) { forget(); kept.killed = null; saveDraft() }
        kept.to = if (from == null) null else uri.toString()
        kept.asked = uri; kept.before = PlayerService.doc; kept.toPause = play
        PlayerService.open(this, uri, from, play, pick)
    }

    /** Заметку писали, а книга сменяется: написанное - в прежнюю. */
    private fun saveDraft() { val (p, text) = kept.draft ?: return; kept.draft = null; val was = kept.uri; if (was != null) disk({ writeNote(was, p, text) }) {} }

    /** Книга на экране сменяется: окна и недоделанные переходы прежней к новой не относятся. */
    private fun forget() { closeWindows(); keepFocus(); landing = false; dropBack() }

    private fun toBooks(pick: Boolean = false, link: Boolean = false) { BooksActivity.open(this, pick, link); finish() }

    override fun onStart() {
        super.onStart()
        if (isFinishing) return
        leaving.isEnabled = player.backCloses
        kept.pages?.screenOn = true; onUserInteraction()
        kept.inPicture = false
        pageFixes?.forget()
        trouble.check()
        now = NOTHING; drawn = null
        unwatch = PlayerService.watch(::onState)
        offerTakes()
        // плеер за это время мог выгрузиться: открыть ту же книгу, без звука (и ту, что не открылась в прошлый раз). Книги нет, а
        // плеер играет или встал на следующем файле пачки: прежнюю не возвращать
        if (now.uri == null && !now.playing && !PlayerService.stuck && kept.adding == 0 && (kept.asked == null || again) && choice() == null) {
            val last = kept.asked ?: kept.uri?.let(Uri::parse)
            if (last != null) open(last)
            else disk({ PlayerService.store(this).last()?.uri }) {
                if (kept.asked != null || kept.adding != 0 || now.uri != null || now.playing) return@disk   // пока спрашивали, попросили другое
                if (it != null) open(Uri.parse(it)) else toBooks()
            }
        }
        again = false
        if (!ticking && foot.parent != null) { registerReceiver(minute, android.content.IntentFilter(Intent.ACTION_TIME_TICK)); ticking = true; number() }
        countdown.run(); if (kept.auto) autoRun()
        // подключение бывает долгим: окно за это время могли закрыть или повернуть, у нового своя подписка
        link.run { if (unwatch != null) { it.removeListener(events); it.addListener(events); controls() } }
    }

    /** Прочитать или записать файл не на главном потоке; [then] - на главном, если экран еще открыт. [last] - после него, вышло
     * или нет, и после поворота тоже. */
    private fun <T> disk(work: () -> T, last: () -> Unit = {}, then: (T) -> Unit) = io.execute {
        val r = try { Result.success(work()) } catch (e: IOException) { Result.failure(e) }   // память кончилась
        runOnUiThread { if (!isFinishing && !isDestroyed) r.fold(then) { Toast.makeText(this, getString(R.string.reader_not_saved, it.message ?: ""), Toast.LENGTH_LONG).show() }
            if (!isDestroyed || isChangingConfigurations) last() }
    }

    /** Экран уже скрывали: просьба открыть книгу, поданная до этого, могла пропасть вместе с плеером. */
    private var again = false

    override fun onStop() {
        PlacesFolder.push(this)
        unwatch?.invoke(); unwatch = null; again = true
        if (ticking) { unregisterReceiver(minute); ticking = false }
        link.controller?.removeListener(events)
        play.removeCallbacks(tellPreparing); preparing = false
        timer.removeCallbacks(countdown); pv.removeCallbacks(unlit); lit = false; pv.removeCallbacks(auto)
        recordBar?.dismiss(); telling = null   // не дочитали: вернутся - скажем снова
        dropFocus()
        if (!isChangingConfigurations) {
            kept.auto = false
            pronouncing?.leave(); trial?.leave()   // поворот закроет окно, и книга продолжит
            kept.pages?.screenOn = false
            val uri = now.uri
            if (uri != null && kept.doc != null) {
                if (!kept.inPicture) kept.left = ReaderRules.place(now)
                // записанная страница еще не прочитана с диска - писать нечего; прочитана, а главу еще верстают - место знают страницы
                val view = kept.view; if (!now.playing && view != null) PlayerService.viewed(uri, if (kept.follow) -1 else pv.page?.startOffset ?: kept.pages?.anchor ?: view)
            }
            if (!kept.inPicture) link.release()   // связь держит плеер, а он картинки
        }
        super.onStop()
    }

    override fun onDestroy() {
        closeWindows(); pageFixes?.close(); takeScan?.close()
        recording?.let { recording = null; it.dialog.dismiss() }; unfinished?.let { unfinished = null; it.dialog.dismiss() }; missing?.let { missing = null; it.dialog.dismiss() }
        super.onDestroy()
    }

    /** Открытые окна, листы и меню: поворот и другая книга их закрывают. */
    private val windows = ArrayList<Dialog>()
    private var popup: PopupMenu? = null
    private var bar: Snackbar? = null
    private fun <D : Dialog> D.own(): D { windows.removeAll { !it.isShowing }; windows += this; window?.decorView?.dim(prefs); return this }
    @VisibleForTesting internal fun closeWindows() { bar?.dismiss(); bar = null; windows.toList().forEach { it.dismiss() }; windows.clear(); popup?.dismiss(); popup = null }

    /** Строка состояния и кнопки телефона цветом страницы. Цвет назван и окну, и самим панелям: Android сам кладет под кнопки белую пелену,
     * а часть прошивок (MIUI) не пускает под панели страницу, и там виден фон окна. */
    private fun bars() {
        val t = theme()
        // до Android 8 кнопки телефона всегда белые: на светлой странице под ними темная пелена
        val bar = if (t.paper == null) t.bg else Color.TRANSPARENT
        val style = if (t.dark) SystemBarStyle.dark(bar) else SystemBarStyle.light(bar, if (Build.VERSION.SDK_INT >= 26) bar else 0x801B1B1B.toInt())
        enableEdgeToEdge(style, style)
        window.setBackgroundDrawable(ColorDrawable(t.bg))
        // иначе во весь экран и на боку под вырезом камеры осталась бы черная полоса, а не бумага
        if (Build.VERSION.SDK_INT >= 28) window.attributes = window.attributes.apply { layoutInDisplayCutoutMode = LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES }
    }

    /** Своя картинка под страницей - фон всего окна; пока она читается с диска, на его месте ее средний цвет. */
    private fun sheet() {
        val d = window.decorView
        Paper.sheet(this, theme().paper, d.width, d.height) { b -> if (b != null && !isDestroyed) { pv.sheet = b; window.setBackgroundDrawable(BitmapDrawable(resources, b)) } }
    }

    /** Шапка и панель цветом страницы: экран выглядит одним листом. Лист - фон окна ([bars]), своего у них нет. */
    private fun paint() {
        val t = theme()
        findViewById<View>(R.id.state).setBackgroundColor(t.bg)
        val ink = ColorStateList.valueOf(t.text)
        for (v in listOf(back, forward, findViewById(R.id.stateText), toVoice, asleep, fromPage)) v.setTextColor(ink)
        for (v in listOf(back, forward)) TextViewCompat.setCompoundDrawableTintList(v, ink)
        if (t.accent != 0) for (b in listOf(play, pill, pillClose)) {
            b.backgroundTintList = ColorStateList.valueOf(readableColor(t.accent, t.bg)); b.setTextColor(t.bg); b.iconTint = ColorStateList.valueOf(t.bg)
        }
        // цвет кнопок бывает от меню другой яркости (UiLook.Set.always), а лежат они на странице
        else MaterialColors.getColor(play, androidx.appcompat.R.attr.colorPrimary).let { mine -> readableColor(mine, t.bg, 3.0).takeIf { it != mine } }?.let { c ->
            for (b in listOf(play, pill)) { b.backgroundTintList = ColorStateList.valueOf(c); b.setTextColor(t.bg); b.iconTint = ColorStateList.valueOf(t.bg) }
            for (id in listOf(R.id.opening, R.id.preparing)) findViewById<CircularProgressIndicator>(id).setIndicatorColor(c)
            findViewById<MaterialButton>(R.id.toBooks).setTextColor(readableColor(c, t.bg))
        }
        val dp = resources.displayMetrics.density
        findViewById<View>(R.id.noteCard).background = GradientDrawable().apply { setColor(t.bg); setStroke(dp.roundToInt(), t.text); cornerRadius = 12 * dp }
        noteText.setTextColor(ink); noteClose.iconTint = ink
        heading.style(ink)
        pageNumber.addOnLayoutChangeListener { v, l, _, r, _, ol, _, or, _ -> if (r - l != or - ol) v.post { heading.fit(); countdown.run(); heading.fit() } }
        if (prefs.footPlace != FootPlace.OFF) (header.parent as ViewGroup).run {
            foot.style(t.text); foot.visibility = View.GONE
            foot.setOnClickListener { act(if (FootPart.TITLE in prefs.foot) BookAct.ABOUT else BookAct.CONTENTS) }
            addView(foot, indexOfChild(findViewById(R.id.middle)) + if (prefs.footPlace == FootPlace.TOP) 0 else 1, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
    }
    /** Что выбрано для шапки; сменить это можно только в настройках, после них экран строится заново. */
    private val headParts by lazy { prefs.head }
    private val footParts by lazy { prefs.foot }
    /** На экране есть время до конца: оно меняется и на одной странице. */
    private val leftShown by lazy { HeadPart.CHAPTER in headParts || HeadPart.BOOK in headParts || FootPart.CHAPTER in footParts || FootPart.BOOK in footParts }

    /** Ночь ли в приложении, без своей темы экрана. */
    private fun theme() = prefs.colors(systemNight())

    private fun wire() {
        val tap = player.sideShort; val hold = player.sideLong
        fun side(v: View, on: Boolean) {
            fun run(a: HeadsetAct) = step(a, on)
            fun name(a: HeadsetAct) = Help.act(this, if (on) a else a.backward, player)
            v.contentDescription = name(tap)
            v.setOnClickListener { run(tap) }
            v.setOnLongClickListener { run(hold); true }
            // чтецу действиями - и остальные шаги, что бы ни выбрали кнопке
            for (a in (listOf(hold, HeadsetAct.LONG_FORWARD, HeadsetAct.NEXT_CHAPTER) + HeadsetAct.SIDES).distinct() - tap) v.action(name(a)) { run(a) }
        }
        side(back, on = false); side(forward, on = true)
        play.setOnClickListener {
            if (kept.waits) { kept.aloud = !on(); if (now.playing) link.run { it.pause() }; controls() }
            else {
                kept.turn++
                if (now.playing) { link.run { it.pause() }; regret() } else if (playsPage()) jump(pageStart()!!, play = true) else read()
            }
        }
        toVoice.setOnClickListener { toVoice() }
        asleep.setOnClickListener { askAsleep() }
        fromPage.setOnClickListener { pageStart()?.let { jump(it, play = true) } }
        pageNumber.setOnClickListener { goTo() }
        pageNumber.clickLabel(getString(R.string.reader_go))
        for (a in BookAct.entries) heading[a].setOnClickListener { act(a) }
        timer.setOnLongClickListener { if (timerKind(now) in -1..1 && now.timerLeftMs != 0L) more() else timerSheet(); true }
        for (a in BookAct.entries) if (a != BookAct.TIMER) heading[a].tip(getString(a.label))
        for (b in listOf(play, findViewById(R.id.menu), noteClose)) b.tip()
        findViewById<View>(R.id.menu).setOnClickListener { menu(it) }
        picture.setOnClickListener { now.image?.let(::showPicture) }
        pillClose.setOnClickListener { dropBack(); pill() }
        noteClose.setOnClickListener { kept.noteShut = kept.note; noteCard(null) }
        findViewById<View>(R.id.pickAgain).setOnClickListener { toBooks(pick = true) }
        findViewById<View>(R.id.toBooks).setOnClickListener { toBooks() }
        pv.onZone = { z -> if (z == Zone.CENTER) play.performClick() else turnByHand(z) }
        pv.caughtUp = { left && kept.follow }
        pv.onTapCenter = onTap@{ x, y ->
            if (kept.auto) { autoStop(); return@onTap true }
            val spoken = ScreenReaders.anyActive(this); val does = if (spoken) TapCenter.PLAY else prefs.tapCenter
            if (does == TapCenter.PANEL && !(pv.stray && panel.visibility == View.GONE)) hidePanel(panel.visibility == View.VISIBLE)
            val word = if (does == TapCenter.WORD) pv.textAt(x, y)?.takeIf { wordAt(it) != null } else null
            word?.let { selectWord(it, x, y) }
            // второе касание подряд: пускает, если первое застало тишину, а если оно остановило - не пускает обратно
            val t = SystemClock.uptimeMillis(); val was = tapWas
            val again = does == TapCenter.TWICE && was != null && t - tapAt < ViewConfiguration.getDoubleTapTimeout() && hypot(was.x - x, was.y - y) < ViewConfiguration.get(this).scaledDoubleTapSlop
            val stopped = again && tapStops
            tapAt = t; tapStops = now.playing; tapWas = if (again || !now.playing && (pv.stray || pv.resting)) null else PointF(x, y)   // запрещенное касание в пару не идет
            begun = if (does == TapCenter.PLAY && !now.playing && !spoken && !pv.stray && !pv.resting) t else begun
            // остановить можно любым касанием, включить - только намеренным
            word != null || does == TapCenter.PANEL || does == TapCenter.NOTHING || stopped ||
                !now.playing && !spoken && (does == TapCenter.PAUSE || does == TapCenter.TWICE && !again || pv.stray || pv.resting)
        }
        pv.onNote = ::showNote
        pv.onImage = ::showPicture
        pv.onReadHere = { jump(it, play = true) }
        pv.onLongPress = ::pressed
        pv.onSelect = { r, done -> selectBack.isEnabled = r != null; selectBar.show(r, done); if (r == null) followVoice(ReaderRules.place(now)) }
        pv.onEdge = { z -> val p = pv.page; val b = kept.pages; turnByHand(z); p != null && b != null && if (z == Zone.NEXT) p.endOffset < b.length else p.startOffset > 0 }
        pv.onDoubleTap = ::pressed
        pv.doubleTaps = { prefs.doubleTap && prefs.tapCenter != TapCenter.WORD && prefs.tapCenter != TapCenter.TWICE && !ScreenReaders.anyActive(this) }
        pv.onPronounce = { at, words -> pickWord(at, words) }
        pv.onLookup = { at, words -> pickWord(at, words, lookupName()) { lookup(it.word) } }
        pv.lookupName = ::lookupName
        pv.onTerm = { at, words -> pickWord(at, words, R.string.reader_term) { glossary(it.word) } }
        pv.hasTerms = ::hasTerms
        pv.onCopy = ::copyPhrase
        pv.onSigns = ::pickSigns
        pv.onSkip = ::askSkip
        pv.onMark = ::openMark
        pv.skips = { from, to -> kept.doc?.let { d -> SkipRules.at(d, from, to - 1).any(::canSkip) } == true }
        pv.onAway = { moveTaskToBack(true) }
        pv.onEdgeSwipe = ::brighten
        pv.onMiddleSwipe = { down -> if (if (down) prefs.swipePanel else prefs.swipeUp) hidePanel(down) }
        pv.onTop = { controlsBack.isEnabled.also { if (it) hidePanel(false) } }
        pv.onRoll = ::byHand
        pv.onScroll = ::scrolled
        pv.onPinch = ::resize
        pv.pinches = { prefs.pinchFont && !ScreenReaders.anyActive(this) }
        pv.onTwoTap = ::twoFingers
        pv.onQuick = { act(BookAct.QUICK) }
        pv.twoTaps = { prefs.twoFingers != TwoFingers.NOTHING && !ScreenReaders.anyActive(this) }
        bottom()
        pv.onExamine = { PlayerService.awake() }   // ходят по абзацам чтецом: не спят
        window.bright(prefs)
        requestedOrientation = when (prefs.orientation) {
            ScreenOrientation.SYSTEM -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            ScreenOrientation.PORTRAIT -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            ScreenOrientation.LANDSCAPE -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            ScreenOrientation.LOCKED -> ActivityInfo.SCREEN_ORIENTATION_LOCKED
        }
    }

    // --- команды плееру ---

    /** Связь поднимается не сразу: если за это время открыли другую книгу, команда к ней не относится. */
    private fun sameBook(f: (MediaController) -> Unit) { val doc = kept.doc; link.run { if (PlayerService.doc === doc) f(it) } }

    /** Читать вслух. Причину, почему прошлый раз не вышло, показать и сказать снова, если не выйдет и теперь. */
    private fun read() { tried = true; link.run { it.play() }; askNotify() }

    private val notify = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}   // читать это не мешает
    private fun askNotify() {
        if (Build.VERSION.SDK_INT < 33) return
        val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (!ReaderRules.asksNotify(Build.VERSION.SDK_INT, granted, App.notifyAsked(this), PlayerService.testMute)) return
        App.setNotifyAsked(this)
        notify.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun MediaController.send(name: String, value: Int) = sendCustomCommand(SessionCommand(name, Bundle.EMPTY), Bundle().apply { putInt(PlayerService.ARG, value) })
    private fun command(name: String, value: Int) = sameBook { it.send(name, value) }

    /** Явный переход: страница снова идет за чтением; с [land] на паузе и фокус чтеца встанет на новое место. Снятое выделение страницу к прежнему месту голоса не ведет. */
    private fun follow(land: Boolean = false) { kept.follow = false; pv.deselect(); keepFocus(); pv.halt(); rolledAt = 0; kept.follow = true; landing = land && !now.playing; spot = null }

    /** Последний прыжок - чтение с выбранного места, а не взгляд в сторону: "Назад" его не отменяет. */
    private var reads = false
    /** Перейти к месту [offset]; звук только с [play]. */
    private fun jump(offset: Int, play: Boolean = false, seek: String = PlayerService.SEEK) {
        follow(land = !play); reads = play; if (play) kept.jumpedAt = 0
        if (!play) command(PlayerService.SEEK, offset)
        // читать - когда место уже сменилось: на перемотку плеер отвечает прежней причиной тишины, и она сошла бы за новый отказ
        else sameBook { it.send(seek, offset).addListener({ if (!isDestroyed) sameBook { read() } }, ContextCompat.getMainExecutor(this)) }
    }

    /** "Читать отсюда" со слова: с начала предложения или, если так настроено, прямо с него. */
    private fun readHere(offset: Int) {
        val p = kept.doc?.takeIf { prefs.readFromWord }?.let { ReaderRules.para(it, offset) }
        if (p == null) jump(offset, play = true) else jump(p.start + ReaderRules.wordStart(p.text, offset - p.start), play = true, seek = PlayerService.SEEK_WORD)
    }

    private fun chapter(step: Int) { follow(); reads = false; command(PlayerService.CHAPTER, step) }
    /** Шаг [a] (из [HeadsetAct.SIDES]) вперед или, если не [on], назад. */
    private fun step(a: HeadsetAct, on: Boolean) = if (a == HeadsetAct.NEXT_CHAPTER) chapter(if (on) 1 else -1) else { follow(); sameBook { c ->
        when (a) {
            HeadsetAct.FORWARD -> if (on) c.seekToNext() else c.seekToPrevious()
            HeadsetAct.LONG_FORWARD -> if (on) c.seekForward() else c.seekBack()
            else -> c.send(PlayerService.DO + if (on) a else a.backward, 0)
        }
    } }

    /** С какого места читать видимую страницу: первое предложение, которое на ней началось. */
    private fun pageStart(): Int? = pv.page?.let { p -> PlayerService.sentenceFrom(p.startOffset).takeIf { it < p.endOffset } ?: p.startOffset }

    /** "Играть" сейчас начнет с видимой страницы. Пока добавляется присланный текст, кнопка про него. */
    private fun playsPage() = !kept.waits && ReaderRules.playsPage(pv.page, now, kept.follow)

    /** Закладка: пока книгу читают глазами - на видимой странице, иначе у голоса. Место называет ответ плеера. */
    private fun mark() = mark(if (now.playing || pv.page?.let { ReaderRules.partly(it, now.copy(asleep = false)) } != false) null else pageStart())
    private fun mark(at: Int?) {
        sameBook { c ->
            val done = c.sendCustomCommand(SessionCommand(PlayerService.MARK, Bundle.EMPTY), Bundle().apply { at?.let { putInt(PlayerService.ARG, it) } })
            val doc = kept.doc
            done.addListener({
                val r = runCatching { done.get() }.getOrNull()
                val to = r?.extras?.takeIf { it.containsKey(PlayerService.ARG) }?.getInt(PlayerService.ARG)
                if (to == null || doc == null || doc !== kept.doc || isDestroyed) return@addListener
                when (r.resultCode) {
                    SessionResult.RESULT_SUCCESS -> Toast.makeText(this, getString(R.string.reader_marked, placeText(to), ReaderRules.firstWords(doc, to)), Toast.LENGTH_LONG).show()
                    SessionResult.RESULT_ERROR_BAD_VALUE -> bar = snack(findViewById(R.id.root), getString(R.string.reader_mark_many)) { low().setTextMaxLines(8).patient() }
                    else -> bar = snack(findViewById(R.id.root), getString(if (r.extras.getBoolean(PlayerService.FULL)) R.string.reader_mark_full else R.string.reader_mark_failed)) {
                        low().setTextMaxLines(8).patient().setAction(R.string.reader_retry) { mark(to) }
                    }
                }
            }, ContextCompat.getMainExecutor(this))
        }
    }

    /** Сколько держать то, что закрывает текст: с экранным чтецом дольше, до него еще дойти. */
    private fun noticeMs() = if (ScreenReaders.anyActive(this)) 30_000L else 10_000L

    /** Прыжок состоялся: плеер запомнил, откуда, а кнопка возврата видна сколько выбрано (чтецу не меньше [noticeMs]), дальше тот же возврат в меню. */
    private fun offerBack() {
        kept.jumpedAt = SystemClock.elapsedRealtime()
        kept.backStays = player.backSeconds < 0; if (kept.backStays) return
        val ms = pillMs(player.backSeconds)
        kept.backUntil = SystemClock.uptimeMillis() + ms
        pv.postDelayed(::pill, ms + 50)
    }
    private fun pillMs(sec: Int) = (sec.coerceAtLeast(1) * 1000L).let { if (ScreenReaders.anyActive(this)) maxOf(it, noticeMs()) else it }
    /** Листнули руками: срок кнопки "К чтению" заново. */
    private fun offerReading() {
        pv.removeCallbacks(readingOver); if (kept.follow || player.readingSeconds < 0) return
        val ms = pillMs(player.readingSeconds)
        kept.readingUntil = SystemClock.uptimeMillis() + ms
        pv.postDelayed(readingOver, ms + 50)
    }
    private val readingOver = Runnable { pill() }
    private fun readingShown() = player.readingSeconds < 0 || SystemClock.uptimeMillis() < kept.readingUntil
    private fun backShown() = kept.backStays || SystemClock.uptimeMillis() < kept.backUntil
    private fun dropBack() { kept.backUntil = 0; kept.backStays = false }
    private fun goAhead() { kept.aheadUntil = 0; follow(land = true); command(PlayerService.AHEAD, 0) }
    /** Вернулись: шаг вперед виден недолго и всегда есть в меню. */
    private fun offerAhead() { val ms = pillMs(5); kept.aheadUntil = SystemClock.uptimeMillis() + ms; pv.postDelayed(::pill, ms + 50) }
    private fun goBack() { dropBack(); kept.jumpedAt = 0; follow(land = true); command(PlayerService.BACK, 0) }

    /** "Вернуться к стр. N"; пока номер неточен - глава и первые слова. */
    private fun backLabel(to: Int, ahead: Boolean = false): String {
        val b = kept.pages
        return if (b != null && !b.estimated()) getString(if (ahead) R.string.reader_ahead_page else R.string.reader_back_page, b.number(to)?.first ?: 1)
            else getString(if (ahead) R.string.reader_ahead_place else R.string.reader_back_place, "${chapterName(to)}, ${ReaderRules.firstWords(kept.doc!!, to, 3)}")
    }

    // --- состояние плеера ---

    @VisibleForTesting internal fun onState(s: LiveState) {
        val doc = PlayerService.doc
        s.killed?.takeIf { ReaderRules.killedByPhone(it.reason) }?.let { kept.killed = it }
        if (s.playing) { kept.killed = null; passed = null }
        val why = ReaderRules.trouble(s)
        refused = tried && why != null && !s.playing
        if (refused || s.playing != now.playing || why != ReaderRules.trouble(now)) told = null
        if (refused || s.playing) tried = false
        if (kept.asked != null) {
            // прежняя книга еще в плеере: ее состояния показывать незачем
            if (doc != null && doc === kept.before && s.uri != null && s.uri != kept.asked.toString()) return
            if (doc != null && s.uri != null) { kept.asked = null; kept.before = null }
        }
        val old = now
        if (s !== now) nowAt = SystemClock.elapsedRealtime()   // свое прежнее состояние экран показывает себе и сам
        now = s
        if (kept.auto && (s.playing && !old.playing || doc !== kept.doc)) autoStop(quiet = true)
        countdown.run()
        if (doc != null && s.uri != null && doc === kept.doc) {   // вернулись: за голосом, только если без нас он ушел
            kept.left?.let { if (s.playing || ReaderRules.place(s) != it) kept.follow = true }
            kept.left = null
            if (s.playing && !old.playing && old.uri != null) { kept.follow = true; rolledAt = 0 }   // включили голос: страница к нему
        }
        if (old.uri == s.uri && s.back != null && s.back !== old.back) { offerBack(); if (reads) kept.jumpedAt = 0; reads = false }
        if (old.uri == s.uri && s.ahead != null && s.ahead !== old.ahead && kept.pages?.onePage(ReaderRules.place(s), s.ahead.offset) != true) offerAhead()
        // прыгнули в пределах страницы или уже дочитали до прежнего места: возвращаться некуда
        if (doc === kept.doc && s.back != null && (backShown() || kept.jumpedAt > 0) && kept.pages?.onePage(ReaderRules.place(s), s.back.offset) == true) { dropBack(); kept.jumpedAt = 0 }
        controls()
        if (old.playing && !s.playing && hasWindowFocus()) batteryHint()
        if (doc == null || s.uri == null) { noteCard(null); if (hidden) pill(); return }
        pv.muted(PlayerService.mute + player.brackets); pv.marked(if (prefs.markNotes) PlayerService.marks else emptyList())
        if (doc !== kept.doc) {
            noteCard(null); kept.noteShut = null   // метка другой книги может стоять на том же месте
            kept.pages?.close()
            kept.pages = null; kept.look = null; want = null; pv.page = null; pv.book = null
            forget()
            // та же книга, прочитанная заново: окна откроются с тем, что в них было
            kept.wording = kept.wording?.takeIf { kept.uri == s.uri && ReaderRules.para(doc, it.place.para.start) == it.place.para }
            if (kept.uri != s.uri) { saveDraft(); kept.jumpedAt = 0 }   // пачка перешла к следующему файлу, пока писали
            kept.doc = doc; kept.uri = s.uri; kept.follow = true; kept.left = null; kept.view = null; kept.part = null; declined = null; kept.takes = null; kept.takesTold = false
            controls()
            val said = if (PlayerService.tellDamaged()) getString(R.string.book_damaged) else PlayerService.tellGap()?.let { getString(R.string.book_gap, it.first, it.second) }
                ?: if (PlayerService.tellUpdated()) getString(R.string.book_updated) else null
            if (said != null) bar = snack(findViewById(R.id.root), said) { low().setTextMaxLines(8).patient() }
        }
        val note = if (player.footnotes) ReaderRules.spokenNote(doc, s) else null
        // закрыли на паузе: предложение начнется снова, а карточка в нем - нет
        kept.noteShut?.let { if (note != it && !ReaderRules.noteIn(it, s.sentence)) kept.noteShut = null }
        noteCard(if (prefs.notesBelow || !player.footnotes) null else ReaderRules.noteCard(note, s.playing, kept.note, kept.noteShut, s.sentence))
        PlayerService.tellUnsaved()?.let { bar = snack(findViewById(R.id.root), getString(it)) { low().setTextMaxLines(8).patient() } }
        if (kept.view == null && viewing !== doc) {   // и у окна после поворота, если прежнее не дождалось
            viewing = doc
            disk({ PlayerService.store(this).all().let { all -> all.firstOrNull { it.uri == s.uri } to PlayerRules.part(all, s.uri) } }) { (e, part) ->
                if (kept.doc === doc) { kept.part = part; val view = if (kept.to == s.uri) -1 else e?.view ?: -1; kept.to = null; kept.view = view; kept.known = e?.let { it.pages to it.pagesFor }; if (view >= 0 && !now.playing) kept.follow = false; fit(); if (e != null) offerLastStart(doc, e) }
            }
        }
        if (kept.takes == null && taking !== doc) findTakes() else offerTakes()
        if (pv.book == null) fit()
        val b = pv.book ?: return   // View еще без размера, fit() придет из разметки
        if (b.playing != s.playing) b.playing = s.playing
        pv.highlight(s.sentence, if (player.highlightWord && s.wordEnd > s.offset) s.offset until s.wordEnd else null, note)
        if (prefs.sleptBar) pv.slept(s.slept, s.timerAt) else pv.slept(null, null)
        val at = ReaderRules.place(s)
        if (s.playing) pv.entry = null else if (old.playing || old.uri == null || ReaderRules.place(old) != at) pv.entry = at
        followVoice(at)
        if (leftShown) number()
        land(); pill(); underline()
        if (kept.toPause && s.playing) { kept.toPause = false; play.postDelayed({ if (now.playing) focusPlay() }, 400) }
        toc?.update(::where, chapterNow())
        if (noting?.isShowing != true) kept.draft?.let { (p, text) -> editNote(p, text, returning()) }   // после поворота
        if (pronouncing?.dialog?.isShowing != true) kept.wording?.let { pronounce(doc, s.uri, it.place, it.edits, it, refocus = returning()) }
        light()
    }
    /** Книгу открыли через сутки и больше: один раз предложить начать оттуда же, откуда прошлый раз. Место [e] прочитано до запуска, "Играть" его
     * уже не сотрет. С другой плашкой на экране - промолчать, то же место есть в "Недавних". */
    private fun offerLastStart(doc: BookDoc, e: BookEntry) {
        val p = ReaderRules.lastStart(doc, e, System.currentTimeMillis()) ?: return
        if (unwatch == null || ReaderRules.asleep(now) || (findViewById<View>(R.id.root).rootView.getTag(R.id.snack) as? Snackbar)?.isShownOrQueued == true) return
        bar = snack(findViewById(R.id.root), getString(R.string.reader_last_start, ReaderRules.firstWords(doc, p.offset)), noticeMs().toInt()) {
            low().setTextMaxLines(8).patient().setAction(R.string.reader_last_start_go) { if (kept.doc === doc) jump(p.offset, play = true) }
        }
    }

    /** Держать ли экран: по [KeepScreenOn] или еще [ReadingPrefs.screenMinutes] после последнего касания или кнопки. */
    private fun light() {
        val on = when (prefs.keepScreenOn) { KeepScreenOn.ALWAYS -> true; KeepScreenOn.NEVER -> false; KeepScreenOn.WHILE_READING -> now.playing } || lit || kept.auto
        if (pv.keepScreenOn != on) pv.keepScreenOn = on
        heading[BookAct.AUTO].run { if (isSelected != kept.auto) { isSelected = kept.auto; setIconResource(if (kept.auto) R.drawable.ic_stop else R.drawable.ic_auto) } }
    }
    private var lit = false
    @VisibleForTesting internal var litMs: Long? = null
    private val unlit = Runnable { lit = false; light() }
    override fun onUserInteraction() {
        if (!::pv.isInitialized) return
        val min = prefs.screenMinutes
        pv.removeCallbacks(unlit); lit = min > 0
        if (lit) pv.postDelayed(unlit, litMs ?: (min * 60_000L))
        light()
    }

    // --- автолистание: читают глазами, руки свободны ---
    private var autoAt = 0L; private var autoSpent = 0L; private var autoPage: Page? = null
    private var tuning: Dialog? = null
    private val auto = object : Runnable {
        override fun run() {
            if (!kept.auto) return
            val t = SystemClock.uptimeMillis(); val dt = (t - autoAt).coerceAtMost(500); autoAt = t
            val creeps = pv.creeps()
            autoStep(dt, creeps)
            if (kept.auto) if (creeps) pv.postOnAnimation(this) else pv.postDelayed(this, 250)
        }
    }
    private fun autoStep(dt: Long, creeps: Boolean) {
        val b = kept.pages ?: return; val p = pv.page ?: return
        if (p != autoPage) { autoPage = p; autoSpent = 0 }   // листнули и рукой: страницу читают с начала
        // открыто меню или окно, держат палец, выделяют: ждать
        if (now.playing || hidden || want != null || pv.touching || pv.moving || pv.selection != null || !hasWindowFocus() && tuning?.isShowing != true) return
        val end = p.endOffset >= b.length
        if (creeps) {
            val px = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, prefs.fontSizeSp, prefs.ctx.resources.displayMetrics)
            val ms = ReaderRules.autoMs(ReaderRules.screenChars(pv.textWidth, pv.textHeight, px, prefs.lineSpacing), prefs.autoSpeed)
            if (!pv.creep(dt * pv.textHeight.toFloat() / ms) && end) autoStop()
            return
        }
        autoSpent += dt
        if (autoSpent < ReaderRules.autoMs(p.endOffset - p.startOffset, prefs.autoSpeed)) return
        autoSpent = 0
        if (end) autoStop() else turnByHand(Zone.NEXT)
    }
    private fun autoRun() { pv.removeCallbacks(auto); autoAt = SystemClock.uptimeMillis(); autoPage = null; pv.post(auto) }
    private fun autoStart() {
        if (now.playing) link.run { it.pause() }
        kept.auto = true; light(); autoRun()
        bar = snack(findViewById(R.id.root), getString(R.string.auto_on, prefs.autoSpeed), noticeMs().toInt()) {
            low().setTextMaxLines(8).patient()
            val tune = { tuning = ReaderSheets.auto(this@ReaderActivity, prefs).own() }
            if (BookAct.AUTO in prefs.headButtons) setAction(R.string.auto_tune) { tune() }
            else buttons(listOf(R.string.auto_tune to { dismiss(); tune() }, R.string.auto_add to { dismiss(); prefs.headButtons += BookAct.AUTO; heading.arrange() }))
        }
    }
    /** Касание середины, пункт меню, конец книги; [quiet] - включили голос или открыли другую книгу, это видно и так. */
    private fun autoStop(quiet: Boolean = false) {
        kept.auto = false; pv.removeCallbacks(auto); pv.settle(); light()
        if (!quiet) bar = snack(findViewById(R.id.root), getString(R.string.auto_off)) { low() }
    }

    /** Страница - за местом [at] голоса. Свиток, пока его держат или он едет, не трогать: доедет - позовут снова. */
    private fun followVoice(at: Int) {
        if (pv.selection != null && pv.selectionRect() != null) return   // из-под пальца не уводить; снимут выделение - позовут снова. Со страницы без него - можно
        if (pv.scroll && want == null && (pv.moving || pv.touching)) return
        val calm = !pv.scroll || !now.playing || SystemClock.uptimeMillis() - rolledAt > 3000   // только что вели пальцем: из-под глаз не увозить
        if (want == null && pv.page?.let { ReaderRules.onPage(it, now) } == true) {
            kept.follow = true
            if (pv.scroll && now.playing && prefs.scrollFollow == ScrollFollow.CENTER && calm) pv.center(at)
        } else if (kept.follow && calm) show(at, byVoice = !landing, smooth = true)
    }

    /** По чему нарисованы шапка и панель: состояние приходит на каждое слово, а меняется в них что то редко. */
    private var drawn: Any? = null

    /** На кнопке "Пауза": читает или начнет, как только добавится то, что просили. */
    private fun on() = now.playing || kept.waits && kept.aloud

    /** Чтец слышит, что будет: пауза, чтение с видимой страницы или с места голоса. */
    private fun playLabel() {
        val s = getString(if (on()) R.string.player_pause else if (playsPage()) R.string.reader_from_page else R.string.player_play)
        if (play.contentDescription?.toString() != s) { play.contentDescription = s; play.tip() }
    }

    /** Кнопки, шапка и плашка о сбое по [now] и состоянию контроллера. */
    private fun controls() {
        val s = now; val c = link.controller
        playLabel()   // зависит и от страницы, которой в ключе нет
        val back = s.back?.takeIf { kept.doc != null && kept.doc === PlayerService.doc }?.let { backLabel(it.offset) }
        val ahead = s.ahead?.takeIf { kept.doc != null && kept.doc === PlayerService.doc }?.let { backLabel(it.offset, ahead = true) }
        val key = listOf(s.playing, on(), s.tempo, timerKind(s), s.image, s.uri, kept.asked, kept.doc != null, c?.playbackState, c?.playerError?.message, back, ahead, ReaderRules.trouble(s), kept.killed, told, s.next, player.timerMoreMin)
        if (key == drawn && !refused) return
        drawn = key

        play.setIconResource(if (on()) R.drawable.ic_pause else R.drawable.ic_play)
        val waits = s.playing && c?.playbackState == Player.STATE_BUFFERING
        findViewById<View>(R.id.preparing).visibility = if (waits) View.VISIBLE else View.INVISIBLE
        if (!waits) play.say(null)
        if (waits != preparing) { preparing = waits; if (waits) play.postDelayed(tellPreparing, 2000) else play.removeCallbacks(tellPreparing) }

        val t = ReaderRules.tempo(s.tempo, uiLocale)
        tempo.text = "×$t"; tempo.contentDescription = getString(R.string.reader_tempo_desc, t)
        val on = timerKind(s)
        val offers = on to player.timerMoreMin
        if (timer.tag != offers) {
            timer.tag = offers; timer.clearActions()
            if (on != 0 && on != TO_MARK) timer.action(if (on < 0) getString(R.string.player_timer_chapter) else getString(R.string.player_timer_more, player.timerMoreMin)) { more() }
            if (on != 0) timer.action(getString(R.string.reader_timer_off)) { command(PlayerService.TIMER, 0) }
        }
        val moves = back to ahead
        if (pageNumber.tag != moves) {
            pageNumber.tag = moves; pageNumber.clearActions()
            if (back != null) pageNumber.action(back) { goBack() }
            if (ahead != null) pageNumber.action(ahead) { goAhead() }
        }
        heading.image(!s.image?.key.isNullOrEmpty())
        picture.contentDescription = s.image?.spokenAlt()?.let { if (it.isEmpty()) getString(R.string.book_illustration) else getString(R.string.reader_image_alt, it) }; picture.tip()

        // книга открывается или не открылась; ту, что на экране, не прячем, даже если плеер ее закрыл
        val error = c?.playerError
        hidden = s.uri == null && (kept.asked != null || kept.doc == null || error != null)
        // прежней книги под заставкой нет и для чтеца; размер страницы остается
        findViewById<View>(R.id.page).visibility = if (hidden) View.INVISIBLE else View.VISIBLE
        for (v in BookAct.entries.filter { it.needsBook }.map(heading::get) + pageNumber) (s.uri != null && kept.doc != null).let { v.isEnabled = it; v.alpha = if (it) 1f else 0.4f }
        pageNumber.importantForAccessibility = if (kept.doc == null) View.IMPORTANT_FOR_ACCESSIBILITY_NO else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO   // без книги он пустой
        play.isEnabled = !hidden || error == null
        findViewById<View>(R.id.state).visibility = if (hidden) View.VISIBLE else View.GONE
        if (hidden) {
            findViewById<View>(R.id.opening).visibility = if (error == null) View.VISIBLE else View.GONE
            val many = error != null && choice() != null
            findViewById<TextView>(R.id.stateText).text = if (error == null) getString(R.string.player_opening) else if (many) "" else why(error)
            // без книги "Читать" взялось бы за последнюю из списка, а просили эту
            for (id in listOf(R.id.pickAgain, R.id.toBooks)) findViewById<View>(id).visibility = if (error == null || many) View.GONE else View.VISIBLE
            findViewById<View>(R.id.toPast).visibility = View.GONE
            if (many) choose() else if (error != null) offerPast()
        } else chooser?.dismiss()
        if (s.uri == null) trouble.show(null) else fault(s, error?.message)
    }

    /** Когда пришло [now]. */
    private var nowAt = 0L
    /** Остаток таймера сейчас: между состояниями плеера его считает экран, на паузе он стоит. 0 - выключен, меньше нуля - главы. */
    private fun timerLeft() = now.timerLeftMs.let { if (it <= 0 || !now.playing) it else (it - (SystemClock.elapsedRealtime() - nowAt)).coerceAtLeast(1) }
    /** Чем заведен таймер: 1 - минутами, -1 - главами, [TO_MARK] - до закладки, 0 - выключен. К "до закладки" прибавить нечего. */
    private fun timerKind(s: LiveState) = if (s.timerLeftMs == TO_MARK.toLong()) TO_MARK else s.timerLeftMs.compareTo(0)
    private var timerSheet: Dialog? = null

    /** Обратный счет таймера, раз в секунду или в минуту ([PlayerPrefs.timerSeconds]), пока экран виден и чтение идет. Чтецу - по
     * минутам: иначе он говорил бы без умолку. */
    private val countdown = object : Runnable {
        override fun run() {
            timer.removeCallbacks(this)
            val left = timerLeft(); val min = ReaderRules.minutes(left); val seconds = player.timerSeconds
            heading.time(left, seconds, kept.pages?.number(0)?.second?.let { "≈$it / $it" })
            timer.contentDescription = if (left < 0) ReaderSheets.chapters(this@ReaderActivity, left) else if (min > 0) getString(R.string.reader_timer_desc_left, min) else getString(R.string.reader_timer_desc_off)
            timerSheet?.let { if (it.isShowing) ReaderSheets.timerTitle(it, left, seconds) else timerSheet = null }
            if (unwatch != null && now.playing && left > 1) timer.postDelayed(this, ReaderRules.nextTick(left, seconds))
        }
    }

    /** Сбой, о котором уже сказали: строка лежит поверх текста и долго его не закрывает. Во время чтения уходит сама, на
     * молчащей книге - когда листают. Причина остается в [where]. */
    private var told: Trouble? = null
    /** Нажали "Читать", ответа еще нет. */
    private var tried = false
    /** Просили читать, и снова не вышло: сказать причину, даже если она та же. */
    private var refused = false
    private val hush: Runnable = Runnable {
        if (!now.playing) return@Runnable
        if (trouble.focused) tellAgain() else { told = ReaderRules.trouble(now); controls() }
    }
    private fun tellAgain() { pv.removeCallbacks(hush); pv.postDelayed(hush, noticeMs()) }

    private fun words(t: Trouble, playing: Boolean) = getString(when (t) {
        Trouble.VOICE -> if (playing) R.string.reader_trouble_other_voice else R.string.reader_trouble_voice
        Trouble.SLOW -> R.string.reader_trouble_slow
        Trouble.FOCUS -> R.string.reader_trouble_focus
        Trouble.SERVICE -> R.string.reader_trouble_service
        Trouble.FAILED -> R.string.reader_trouble_failed
        Trouble.OTHER_VOICE -> R.string.reader_trouble_no_voice
    }, now.voice ?: "")

    /** Почему тихо и чем помочь; [error] - слова плеера о сбое. */
    private fun fault(s: LiveState, error: String?) {
        val again = refused; refused = false
        val t = ReaderRules.trouble(s)
        if (t != null && t == told) { trouble.show(null); return }
        if (t != null && s.playing) tellAgain()
        val dead = kept.killed
        when (t) {
            Trouble.VOICE, Trouble.OTHER_VOICE -> trouble.show(words(t, s.playing), R.string.reader_pick_voice, again) { PlayerSettingsActivity.open(this) }
            Trouble.SLOW -> trouble.show(words(t, s.playing), R.string.reader_tempo, again) { tempo.performClick() }
            Trouble.FOCUS, Trouble.SERVICE -> trouble.show(words(t, s.playing), again = again, run = ::read)
            Trouble.FAILED -> trouble.show(error ?: words(t, s.playing), again = again, run = ::read)
            null -> if (error == null && dead != null) {
                val at = DateFormat.getTimeFormat(this).format(Date(dead.at))
                if (ReaderRules.outOfMemory(dead)) trouble.show(getString(R.string.reader_no_memory, at), R.string.player_play, run = ::read)
                else trouble.show(getString(if (dead.reason == 0) R.string.reader_broken else R.string.reader_killed, at), R.string.reader_battery) { kept.killed = null; controls(); openBattery() }
            } else if (error == null && s.next != null && s.next != passed) trouble.show(s.next, R.string.player_play, run = ::read)
            else trouble.show(error, run = ::read)
        }
    }
    /** Предложенная следующая книга, мимо которой листают глазами: строка текст больше не закрывает. */
    private var passed: String? = null

    /** Прошлое касание середины: где, когда и остановило ли оно чтение ([TapCenter.TWICE]). */
    private var tapWas: PointF? = null; private var tapAt = 0L; private var tapStops = false

    /** Когда чтение пустили касанием и сколько раз его после этого тут же остановили. */
    private var begun = 0L; private var regrets = 0
    /** Дважды пустили касанием и сразу остановили - похоже, нечаянно. Спрашиваем один раз. */
    private fun regret() {
        val soon = begun > 0 && SystemClock.uptimeMillis() - begun < 5000; begun = 0
        if (!soon || prefs.tapAsked || ++regrets < 2) return
        prefs.tapAsked = true
        snack(findViewById(R.id.root), getString(R.string.reader_tap_ask)) {
            low().setTextMaxLines(8).patient().setAction(R.string.reader_tap_off) { prefs.tapCenter = TapCenter.PAUSE; snack(findViewById(R.id.root), getString(R.string.reader_tap_off_done)) { low().setTextMaxLines(8) } }
        }
    }

    /** Первая книга: жесты страницы сами себя не показывают. Один раз и тем, кто видит экран, и тем, кто его слушает. */
    private fun helpHint() {
        if (prefs.helpTold || (findViewById<View>(R.id.root).rootView.getTag(R.id.snack) as? Snackbar)?.isShownOrQueued == true) return
        prefs.helpTold = true
        val spoken = getSystemService(AccessibilityManager::class.java).isTouchExplorationEnabled
        // касания выбраны свои (настройки из файла): о том, что они делают, - только в справке
        val own = prefs.tapCenter != TapCenter.PLAY || prefs.tapSides != TapSides.TURN || prefs.tapTop != TapBand.SAME || prefs.tapBottom != TapBand.REST
        snack(findViewById(R.id.root), getString(if (spoken || own) R.string.help_hint_spoken else if (prefs.scroll) R.string.help_hint_scroll else if (prefs.tapZonesMirrored) R.string.help_hint_mirrored else R.string.help_hint)) {
            low().setTextMaxLines(8).patient().setAction(R.string.help_title) { Help.show(this@ReaderActivity).own() }
        }
    }

    /** Страница приложения: "Батарея" на ней есть у всех, отдельные экраны у каждой прошивки свои. */
    private fun openBattery() = startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))

    /** О батарее говорят, когда остановились или вернулись к экрану, а не поверх чтения с ним. */
    private fun batteryHint() {
        if (battery?.isShowing != true && ReaderRules.tellsBattery(App.batteryTold(this), getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName), PlayerService.listenedMs, rec is RecordState.Running, PlayerService.testMute)) showBattery(Build.MANUFACTURER)
    }
    private var battery: Dialog? = null

    /** Поворот окно закроет, а сказанным считает только ответ. */
    @VisibleForTesting internal fun showBattery(maker: String) {
        val refocus = returning(); val told = { App.setBatteryTold(this); refocus() }
        battery = MaterialAlertDialogBuilder(this).setTitle(R.string.reader_battery_title)
            .setMessage(listOfNotNull(getString(R.string.reader_battery_text), ReaderRules.batteryPath(maker)?.let(::getString)).joinToString("\n\n"))
            .setPositiveButton(R.string.reader_battery) { _, _ -> told(); openBattery() }
            .setNegativeButton(R.string.reader_battery_no) { _, _ -> told() }.setOnCancelListener { told() }.show().own()
    }

    /** Почему книга не открылась. Причина приходит контроллеру по классу исключения. */
    private fun why(e: PlaybackException) = if (PlayerService.stuck) e.message.orEmpty() else when (e.cause) {
        is FileNotFoundException -> getString(R.string.reader_lost)
        is SecurityException -> getString(R.string.reader_denied)
        // слова плеера - на языке системы, у экрана он может быть свой
        else -> getString(R.string.reader_failed, PlayerService.failure(kept.asked)?.let(::errorText) ?: e.message ?: "")
    }

    /** Книга не открылась: предложить ту, что была до нее. Откроется на своем месте и без звука. */
    private fun offerPast() {
        val asked = kept.asked ?: return; val shown = kept.uri?.takeIf { it != asked.toString() }
        disk({ PlayerService.store(this).run { shown?.let(::get) ?: last(asked.toString()) } }) { e ->
            if (e == null || !hidden || kept.asked != asked || link.controller?.playerError == null) return@disk   // уже открывают другую
            findViewById<MaterialButton>(R.id.toPast).run {
                text = getString(R.string.reader_past, e.title.ifBlank { getString(R.string.player_no_title) }); visibility = View.VISIBLE
                setOnClickListener { open(Uri.parse(e.uri)) }
            }
        }
    }

    /** Просили архив, а книг в нем несколько. */
    private fun choice() = (PlayerService.failure(kept.asked) as? BookChoice)?.books
    private var chooser: Dialog? = null
    /** По этому списку книгу уже выбрали: плеер вот-вот начнет ее открывать. */
    private var chosen: Any? = null

    /** Какую книгу архива открыть: список поверх заставки. Закрыли без выбора - назад, откуда пришли. */
    private fun choose() {
        val uri = kept.asked ?: return; val books = choice() ?: return
        if (books === chosen || chooser?.isShowing == true) return
        chooser = ArchiveDialog(this, books, kept.archiveDir, { kept.archiveDir = it }, { path -> chosen = choice(); chooser?.dismiss(); open(uri, pick = path) }, { dir ->
            if (Unpack.busy) Toast.makeText(this, R.string.archive_busy, Toast.LENGTH_LONG).show() else { kept.archiveDir = dir; unpackTo.launch(null) }
        }, ::finish).dialog.own()
    }

    private val unpackTo = registerForActivityResult(PickFolder(local = true)) { if (it != null) unpack(it) }
    /** Папка архива, открытая в списке, - в папку телефона [tree]: сколько книг и куда, потом [Unpack]. */
    private fun unpack(tree: Uri) {
        val uri = kept.asked ?: return; val books = choice() ?: return
        disk({ (AccentBatch.name(this, DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))) ?: "") to BookFiles.name(this, uri) }) { (folder, archive) ->
            val all = ArchiveTree(books.items.map { it.path }); val dir = kept.archiveDir ?: all.root; val picked = all.under(dir)
            val fresh = ArchiveTree.clean((if (dir.size > all.root.size) dir.last() else archive.replace(AccentBatch.bookExt, "")).ifBlank { getString(R.string.archive_title) })
            val text = getString(R.string.archive_unpack_text, picked.size, Formatter.formatShortFileSize(this, picked.sumOf { books.items[it].size.coerceAtLeast(0) }), folder)
            val b = MaterialAlertDialogBuilder(this); val view = LayoutInflater.from(b.context).inflate(R.layout.dialog_unpack, null)
            view.findViewById<TextView>(R.id.text).text = text
            val own = view.findViewById<CompoundButton>(R.id.fresh).apply { this.text = getString(R.string.archive_unpack_new, fresh) }
            b.setTitle(R.string.archive_unpack).setView(view).setNegativeButton(R.string.cancel, null).setPositiveButton(R.string.archive_unpack_go) { _, _ ->
                askNotify()
                Unpack.start(this, uri, tree, picked.map { Unpack.Book(books.items[it].path, listOfNotNull(fresh.takeIf { own.isChecked }) + all.target(it, dir)) }) {
                    Toast.makeText(applicationContext, R.string.archive_started, Toast.LENGTH_LONG).show(); chooser?.dismiss(); finish()
                }
            }.show().own()
        }
    }

    /** Для какой книги читается с диска [Kept.view]. */
    private var viewing: BookDoc? = null
    private var preparing = false
    /** Вместо страницы заставка: книга открывается или не открылась. */
    private var hidden = false
    /** Смену состояния кнопки под фокусом чтец говорит сам, с другого места скажет объявление. */
    private val tellPreparing = Runnable { play.say(getString(R.string.reader_preparing)); if (!play.isAccessibilityFocused) tell(getString(R.string.reader_preparing)) }

    private val events = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) = controls()
        override fun onPlaybackStateChanged(state: Int) {
            // дальше есть файл пачки: он назван строкой на экране, а книга не кончилась
            if (state == Player.STATE_ENDED && kept.part?.let { it.ahead > 0 } != true) Toast.makeText(this@ReaderActivity, R.string.reader_finished, Toast.LENGTH_LONG).show()
        }
    }

    // --- страница ---

    /** Страницы под нынешние размер и вид: нет - верстать, изменились - переверстать; место остается. */
    private fun fit() {
        val doc = kept.doc ?: return
        if (pv.width == 0 || pv.height == 0 || kept.view == null) return
        val look = prefs.look(prefs.ctx.resources.configuration.fontScale, resources.displayMetrics.density, pv.textWidth, pv.textHeight, doc.length)
        val known = kept.known?.takeIf { it.second == look.hashCode() }?.first ?: 0
        val k = kept   // страницы переживают поворот, экран за собой им держать нельзя
        val b = kept.pages ?: BookPages(doc, pv.textWidth, pv.textHeight, prefs, TextPaint(), { k.ready() }, PlayerService.images, known).also {
            it.flow = prefs.scroll; it.anchor = if (kept.follow) ReaderRules.place(now) else kept.view!!; it.playing = now.playing; kept.pages = it; kept.look = look
        }
        b.flow = prefs.scroll
        if (kept.look != look) { kept.look = look; b.relayout(pv.textWidth, pv.textHeight, known) }
        val fresh = pv.book !== b
        if (fresh) { pv.book = b; pv.highlight(now.sentence, null); pv.entry = ReaderRules.place(now).takeIf { !now.playing } }
        show(b.anchor, byVoice = true)
        if (fresh) onState(now)   // пока страницы не было, состояние прошло мимо плашек, входа чтеца и яркости
    }

    private fun show(offset: Int, byVoice: Boolean, smooth: Boolean = false) {
        val b = kept.pages ?: return
        b.anchor = offset
        val p = b.pageAt(offset)
        if (p == null || b.layoutIfReady(p) == null) { want = byVoice; return }   // прежняя страница видна, пока новая верстается
        want = null
        if (pv.scroll) { aim = offset; pv.reveal(offset, byVoice, smooth); helpHint(); return }   // остальное - [scrolled]
        pv.turn(p, byVoice)
        number(); underline()
        helpHint()
        Looper.myQueue().addIdleHandler { if (kept.pages === b && pv.page === p && want == null) b.next(p)?.let(pv::prepare); false }
    }

    private fun pagesReady() {
        val b = kept.pages ?: return; val v = want
        pv.grown()
        if (v != null) { show(b.anchor, v); land(); pill() }
        else if (!b.estimated() || pv.contentDescription == getString(R.string.reader_page)) if (pv.scroll) pv.describe() else pv.turn(pv.page, byVoice = true)   // в подписи страницы появился номер или стал точным
        number(); controls(); toc?.pages(); asleepPages?.invoke()
    }

    /** Листнули туда, где голоса нет. */
    private var left = false
    private fun turnByHand(z: Zone) {
        val b = kept.pages ?: return; val p = pv.page ?: return
        PlayerService.awake()
        keepFocus()
        if (want != null) return   // предыдущая еще верстается
        if (if (z == Zone.NEXT) p.endOffset >= b.length else p.startOffset <= 0) return
        byHand()
        if (pv.scroll && pv.screen(z)) return   // нет - соседняя глава еще верстается, она и покажется
        show(if (z == Zone.NEXT) p.endOffset else p.startOffset - 1, byVoice = false)
        if (want == null) pv.page?.let { b.anchor = it.startOffset }
        shownByHand()
        if (kept.follow) b.anchor = ReaderRules.place(now)   // вернулись к голосу: переверстают - держать его, а не начало страницы
    }
    private fun shownByHand() {
        kept.follow = want == null && pv.page?.let { ReaderRules.onPage(it, now) } == true
        left = !kept.follow
        if (leftShown) number()   // время - уже от этой страницы, а не от голоса
        offerReading(); pill()
    }

    /** Показать найденное место [offset], как если бы до него долистали: голос и место чтения прежние, "Назад" вернет к ним. */
    private fun look(offset: Int) {
        PlayerService.awake(); byHand(); pv.halt()
        kept.follow = false; spot = offset   // свиток сообщает о новом месте сразу, и без этого уехал бы обратно к голосу
        show(offset, byVoice = false)
        shownByHand(); kept.looked = !kept.follow
        land(); pill()
    }
    /** Куда поставить фокус чтеца, когда покажется страница из [look]. */
    private var spot: Int? = null

    /** Листают глазами. */
    private fun byHand() {
        keepFocus(); want = null; landing = false; spot = null
        if (!now.playing && trouble.visible) {   // строка о сбое текст больше не закрывает
            told = ReaderRules.trouble(now); passed = now.next; kept.killed = null; trouble.hush(); drawn = null; controls()
        }
    }

    /** Свиток сдвинулся; [done] - остановился. Пока едет, шапка меняется не на каждой строке. */
    private fun scrolled(byHand: Boolean, done: Boolean) {
        val b = kept.pages ?: return; val p = pv.page ?: return
        if (want != null) return   // ждут другого места
        // место, которое просили, не менять на начало его строки: от поворота к повороту оно ползло бы к началу книги
        if (byHand || done && b.anchor !in p.startOffset until p.endOffset) b.anchor = p.startOffset
        if (byHand) {
            rolledAt = SystemClock.uptimeMillis()
            val at = ReaderRules.onPage(p, now)
            if (at != kept.follow || done) { kept.follow = at; offerReading(); pill() }
        }
        val t = SystemClock.uptimeMillis()
        if (done || t - numbered >= 100) { numbered = t; number(); underline() }
        if (!done) return
        Looper.myQueue().addIdleHandler { if (kept.pages === b && pv.page === p && want == null) pv.prepare(p); false }
        if (byHand) return
        land(); pill()
        // пока ехал, место сменилось еще раз; то же самое не показывать заново
        ReaderRules.place(now).let { if (kept.follow && it != aim && !ReaderRules.onPage(p, now)) followVoice(it) }
    }
    private var numbered = 0L
    /** Место, к которому свиток ехал последним, и когда его вели рукой. */
    private var aim = -1
    private var rolledAt = 0L

    private fun number() {
        val page = pv.page ?: return; val b = kept.pages ?: return
        val about = b.estimated(); val of = b.number(page)   // null: сколько всего страниц, пока не ясно
        if (!about) of?.let { remember(it.second) }
        // до конца страницы: у последней 100, и после перехода к 43 % в шапке 43, хотя начинается страница чуть раньше
        val percent = ReaderRules.percent(page.endOffset, kept.doc!!.length)
        val doc = kept.doc!!; val at = if (kept.follow) ReaderRules.place(now) else page.startOffset
        fun time(end: Int, short: Int, long: Int) = left(at, end).ifEmpty { null }?.let { getString(short, it) to getString(long, it) }
        /** На экране и чтецу. */
        fun part(p: HeadPart): Pair<String, String>? = when (p) {
            HeadPart.PERCENT -> getString(R.string.books_percent, percent) to resources.getQuantityString(R.plurals.reader_percents, percent, percent)
            HeadPart.PAGE -> of?.let { (n, all) -> (if (about) "≈$n / $all" else "$n / $all") to getString(if (about) R.string.reader_page_about else R.string.reader_page_of, n, all).replaceFirstChar { it.lowercase(uiLocale) } }
            HeadPart.INSIDE -> b.inChapter(page)?.let { (n, all) -> getString(R.string.reader_head_chapter, "$n / $all") to getString(R.string.reader_page_inside, n, all) }
            HeadPart.CHAPTER -> time(Chapters.near(doc, at, 1) ?: doc.length, R.string.reader_head_chapter, R.string.reader_left_chapter)
            HeadPart.BOOK -> if (kept.part == null) time(doc.length, R.string.reader_head_book, R.string.reader_left_book) else time(doc.length, R.string.reader_head_file, R.string.reader_left_file)
            HeadPart.MARK -> null
        }
        val all = headParts.mapNotNull(::part)
        if (foot.parent != null) {
            fun nums(f: FootPart, h: HeadPart) = if (f in footParts) part(h)?.first else null
            foot.show(listOfNotNull(if (FootPart.TIME in footParts) android.text.format.DateFormat.getTimeFormat(this).format(java.util.Date()) else null, if (FootPart.BATTERY in footParts) charge() else null).joinToString("  "),
                listOfNotNull(if (FootPart.TITLE in footParts) doc.title else null, if (FootPart.NAME in footParts) chapterName(page.startOffset) else null).filter { it.isNotBlank() }.joinToString(" · "),
                listOfNotNull(nums(FootPart.PERCENT, HeadPart.PERCENT), nums(FootPart.PAGE, HeadPart.PAGE), nums(FootPart.INSIDE, HeadPart.INSIDE), nums(FootPart.CHAPTER, HeadPart.CHAPTER), nums(FootPart.BOOK, HeadPart.BOOK)), page.endOffset / doc.length.coerceAtLeast(1).toFloat())
        }
        // в тесноте переносится только между частями
        val text = all.map { it.first.replace(' ', '\u00a0') }
        // пустая шапка остается кнопкой "Перейти": чтецу у нее обычные слова
        val said = all.ifEmpty { listOfNotNull(part(HeadPart.PERCENT), part(HeadPart.PAGE)) }.joinToString(", ") { it.second }
        if (heading.parts == text && pageNumber.contentDescription == said) return
        heading.show(text)
        pageNumber.contentDescription = said
    }
    /** Заряд; телефон его не сказал - ничего. */
    private fun charge() = getSystemService(android.os.BatteryManager::class.java)?.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)?.takeIf { it in 0..100 }?.let { getString(R.string.books_percent, it) }
    /** Часам и заряду колонтитула хватает минуты. */
    private val minute = object : android.content.BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) = number() }
    private var ticking = false

    /** Книга сверстана целиком: при следующем открытии с тем же видом число страниц верно сразу. */
    private fun remember(all: Int) {
        val mine = all to kept.look.hashCode(); val uri = kept.uri ?: return
        if (kept.known == mine) return
        kept.known = mine
        disk({ PlayerService.store(this).update(uri) { it.copy(pages = mine.first, pagesFor = mine.second) } }) {}
    }

    /** Человек перешел на паузе, и новое место уже на экране: фокус чтеца на его абзац. С задержкой: окно, из которого
     * перешли, закрывается, и чтец в это время сам ищет, куда встать. */
    private fun land() {
        spot?.let { at -> if (want == null && pv.page?.let { at in it.startOffset until it.endOffset } == true) { spot = null; focusLater { pv.focusAt(at) } }; return }
        if (!landing || want != null || pv.page?.let { ReaderRules.onPage(it, now) } != true) return
        landing = false
        focusLater { if (!now.playing) pv.focusAt(ReaderRules.place(now)) }
    }

    private var focusing: Runnable? = null
    /** Поставить фокус чтеца, если до тех пор не сменились книга и страница и человек не занялся другим. */
    private fun focusLater(f: () -> Unit) {
        val doc = kept.doc; val at = pv.page?.startOffset
        keepFocus()
        focusing = Runnable { if (kept.doc === doc && pv.page?.startOffset == at) f() }.also { pv.postDelayed(it, 400) }
    }
    /** Отложенный фокус больше не нужен: человек уже делает другое. */
    private fun keepFocus() { deeds++; dropFocus() }
    private fun dropFocus() { focusing?.let(pv::removeCallbacks); focusing = null }
    private var deeds = 0

    /** К месту голоса, без звука. */
    private fun toVoice() { follow(land = true); show(ReaderRules.place(now), byVoice = now.playing); land(); pill() }

    /** Спрятанные кнопки после сна возвращаются, пока есть выбор, откуда читать; [declined] - здесь их спрятали снова. */
    private fun bottom() {
        if (!ReaderRules.asleep(now)) declined = null   // отказ был про этот сон, у следующего может быть тот же диапазон
        val show = !prefs.panelHidden && !alone() || ReaderRules.asleep(now) && now.slept != declined
        val focused = listOf(play, back, toVoice, asleep, forward, fromPage, timer).any { it.isAccessibilityFocused }
        timerPlace(show && player.panelTimer); headerPlace()
        // без шапки чтецу кнопок не вернуть, а экрану с ошибкой нужно меню
        val top = show || hidden || !prefs.hideHeader && !alone() || ScreenReaders.anyActive(this)
        if (top && !header.isVisible || show && panel.visibility != View.VISIBLE) shownAt = SystemClock.uptimeMillis()
        header.isVisible = top; controlsBack.isEnabled = !top
        foot.atEdge = if (prefs.footPlace == FootPlace.TOP) !top || prefs.headerPlace != HeaderPlace.TOP else !show && (!top || prefs.headerPlace == HeaderPlace.TOP)
        foot.isVisible = prefs.footAlways || !top
        if (Build.VERSION.SDK_INT >= 26) pv.defaultFocusHighlightEnabled = top   // с клавиатурой фокус тут больше негде показывать, а бумага от него серая
        if (show == (panel.visibility == View.VISIBLE)) return
        panel.visibility = if (show) View.VISIBLE else View.GONE   // страница сменит размер и переверстается под него
        if (!show && focused) focusPlay()
    }
    /** Когда под пальцем появились кнопки или шапка: касание, которое тогда уже шло к странице, их не нажимает. */
    private var shownAt = 0L; private var swallow = false
    private fun tooSoon(e: MotionEvent): Boolean {
        if (e.eventTime - shownAt > 400 || byTouch()) return false
        val r = Rect(); return listOf(panel, header).any { it.isShown && it.getGlobalVisibleRect(r) && r.contains(e.x.toInt(), e.y.toInt()) }
    }
    private val header: View by lazy { findViewById(R.id.header) }
    /** Шапка на своем месте среди страницы и кнопок ([HeaderPlace]). */
    private fun headerPlace() {
        val root = header.parent as ViewGroup; val low = root.indexOfChild(header) - root.indexOfChild(panel)
        val now = if (low > 0) HeaderPlace.BELOW else if (low == -1) HeaderPlace.ABOVE else HeaderPlace.TOP
        val want = prefs.headerPlace
        if (now == want) return
        root.removeView(header)
        root.addView(header, when (want) { HeaderPlace.TOP -> 0; HeaderPlace.ABOVE -> root.indexOfChild(panel); HeaderPlace.BELOW -> root.childCount })
    }
    private val leaving = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() { PlayerService.leave(); isEnabled = false; onBackPressedDispatcher.onBackPressed() }
    }
    /** Из поиска и после прыжка "Назад" сначала возвращает. Срок мог выйти и молча: тогда это обычное "Назад". */
    private val returning = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            if (!returns()) { isEnabled = false; onBackPressedDispatcher.onBackPressed() } else { if (kept.looked) toVoice() else goBack(); pill() }
        }
    }
    private fun returns() = kept.doc != null && !hidden && ReaderRules.returns(kept.jumpedAt, SystemClock.elapsedRealtime(), kept.looked, now.back != null, player.returnMin)
    private val selectBack = object : OnBackPressedCallback(false) { override fun handleOnBackPressed() = pv.deselect() }
    /** Спрятано все: первое "Назад" возвращает кнопки. */
    private val controlsBack = object : OnBackPressedCallback(false) { override fun handleOnBackPressed() = hidePanel(false) }

    /** Во весь экран; в половине экрана система этого не дает. */
    private fun full() = (prefs.fullScreen || alone() && prefs.twoFingers == TwoFingers.BOTH) && !(Build.VERSION.SDK_INT >= 24 && isInMultiWindowMode)
    private fun fullScreen() {
        val bars = WindowInsetsCompat.Type.systemBars()
        WindowCompat.getInsetsController(window, window.decorView).run {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (full()) hide(bars) else show(bars)
        }
        ViewCompat.requestApplyInsets(findViewById(R.id.root))
    }
    private var declined: IntRange? = null
    /** Таймер внизу, под "Читать", или в шапке на своем месте; кнопки внизу спрятаны - он в шапке, иначе до него не дотянуться. */
    private fun timerPlace(low: Boolean) {
        val was = timer.parent as LinearLayout; val to = (if (low) panel else header) as LinearLayout
        if (was === to) return
        was.removeView(timer)
        to.addView(timer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { gravity = Gravity.CENTER })
        if (low) timer.isVisible = true else heading.arrange()
    }

    /** Размер шрифта щипком: пальцы раздвинули в [by] раз. */
    private fun resize(by: Float) {
        val was = prefs.fontSizeSp; val new = ReaderRules.pinched(prefs.effFontSizeSp, by, prefs.large) ?: return
        prefs.fontSizeSp = new; fit()
        bar = snack(findViewById(R.id.root), getString(R.string.reader_font_now, new.toInt())) { low().setAction(R.string.reader_font_back) { prefs.fontSizeSp = was; fit() } }
    }

    /** Кнопка шапки, значок быстрого меню, жест. */
    @VisibleForTesting internal val autoOn get() = kept.auto
    @VisibleForTesting internal fun act(a: BookAct) {
        if (a.needsBook && (now.uri == null || kept.doc == null)) return
        when (a) {
            BookAct.VOICE -> ReaderSheets.voice(this, now.tempo, voicePick) { v -> link.run { it.setPlaybackSpeed(v) } }.own()
            BookAct.TIMER -> timerSheet()
            BookAct.DICT -> startActivity(Intent(this, SettingsActivity::class.java))
            BookAct.MARK -> mark()
            BookAct.CONTENTS -> contents()
            BookAct.FIND -> SearchDialog(this, kept.doc!!, ReaderRules.place(now), place = ::hitPlace, go = ::look).dialog.own()
            BookAct.FONT -> PlayerSettingsActivity.open(this, R.string.ps_size)
            BookAct.BRIGHT -> PlayerSettingsActivity.open(this, R.string.ps_bright_system)
            BookAct.NIGHT -> { prefs.toggleNight(systemNight()); recreate() }
            BookAct.FULL -> { prefs.fullScreen = !prefs.fullScreen; fullScreen() }
            BookAct.PREV -> previous()
            BookAct.ABOUT -> about()
            BookAct.BOOKS -> toBooks()
            BookAct.SETTINGS -> PlayerSettingsActivity.open(this)
            BookAct.AUTO -> if (kept.auto) autoStop() else autoStart()
            BookAct.QUICK -> ReaderSheets.quick(this, prefs.quick, { PlayerSettingsActivity.open(this, R.string.ps_quick) }, ::act).own()
        }
    }

    private fun about() {
        val doc = kept.doc ?: return; val u = kept.uri ?: return; val refocus = returning(); var next = false
        disk({ AboutDialog.read(this, u) }) { h -> if (kept.doc === doc) AboutDialog.show(this, h, doc.title, doc.author, { t -> disk({ AboutDialog.keep(applicationContext, u, doc.title, doc.author, t) }) { about() } }, { kept.inPicture = true }, notes = if (hasNotes()) ({ next = true; notes() }) else null).own().setOnDismissListener { if (!next) refocus() } }
    }
    /** К книге, которую открывали перед этой; оттуда - обратно сюда. */
    private fun previous() = disk({ PlayerService.store(this).last(now.uri) }) { e ->
        if (e == null) bar = snack(findViewById(R.id.root), getString(R.string.act_prev_none)) { low() } else takeFile(Uri.parse(e.uri), play = false)
    }

    /** Спрятать или вернуть кнопки внизу: жест по странице, пункт меню. */
    private fun hidePanel(hide: Boolean) {
        if (!hide && prefs.textOnly) { prefs.textOnly = false; fullScreen() }
        if (hide == prefs.panelHidden && hide == (panel.visibility == View.GONE)) return
        prefs.panelHidden = hide; declined = if (hide) now.slept else null
        bottom(); sayHidden(hide)
    }
    /** Шапки и кнопок сейчас нет из-за касания двумя пальцами; чтецу без них не обойтись. */
    private fun alone() = prefs.textOnly && prefs.twoFingers.hides && !ScreenReaders.anyActive(this)
    /** Касание двумя пальцами: спрятать выбранное или вернуть, как было; если и так ничего не было, показать все. */
    private fun twoFingers() {
        if (prefs.twoFingers == TwoFingers.QUICK) return act(BookAct.QUICK)
        if (prefs.twoFingers == TwoFingers.FULL) return act(BookAct.FULL)
        // один текст, а кнопки вернул сон: касание прячет их, как "Спрятать кнопки"
        if (alone() && panel.isVisible) { declined = now.slept; bottom(); sayHidden(true); return }
        val on = !alone()
        if (on && controlsBack.isEnabled) return hidePanel(false)
        prefs.textOnly = on; declined = if (on) now.slept else null
        fullScreen(); bottom(); sayHidden(on)
    }
    /** Сказать, что спрятано и как вернуть. */
    private fun sayHidden(hide: Boolean) {
        panelBar?.dismiss(); panelBar = null
        val all = controlsBack.isEnabled
        if (!hide || if (all) prefs.headerTold else prefs.panelTold) { tell(getString(if (hide) R.string.reader_panel_gone else R.string.reader_panel_here)); return }
        if (all) prefs.headerTold = true else prefs.panelTold = true
        panelBar = snack(findViewById(R.id.root), getString(if (all) R.string.reader_header_told else if (pv.scroll || !prefs.swipeUp) R.string.reader_panel_told_menu else R.string.reader_panel_told)) { low().setTextMaxLines(8).patient().setAction(R.string.reader_panel_back) { hidePanel(false) } }
    }
    private var panelBar: Snackbar? = null

    /** Плашка над всем, что стоит внизу, а без кнопок - у низа страницы, над тем, что лежит поверх нее. */
    private fun Snackbar.low() = setAnchorView(if (header.isVisible && prefs.headerPlace == HeaderPlace.ABOVE) header else if (panel.visibility == View.VISIBLE) panel else findViewById(R.id.over))
    /** Фокус чтеца - на "Читать"; кнопок нет - на меню, откуда их возвращают. */
    private fun focusPlay() { (if (panel.visibility == View.VISIBLE) play else findViewById(R.id.menu)).performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null) }
    /** Сказать чтецу. Не от кнопки внизу: спрятанную он может не услышать. Объявление обрывает его "читать далее": пока листает он сам, молчим. */
    private fun tell(text: String) { if (SystemClock.uptimeMillis() - pv.scrolledAt >= 2000) findViewById<View>(R.id.root).announceForAccessibility(text) }

    /** Молчащую книгу листают глазами: вместо шагов по предложениям "К месту голоса", а с этой страницы читает сама "Играть".
     * Листают во время чтения: "Читать с этой страницы" вместо шага вперед.
     * После сна на месте шага назад выбор, откуда читать: первое же чтение вернет шаг. */
    private fun sides() {
        val silent = !now.playing && now.uri != null && !hidden
        val away = silent && !kept.follow; val slept = silent && kept.follow && kept.doc != null && ReaderRules.asleep(now)
        val ahead = now.playing && !hidden && !kept.follow && pv.page?.let { !ReaderRules.onPage(it, now) } == true
        val had = asleep.visibility == View.VISIBLE
        bottom()
        playLabel()
        val on = listOf(toVoice to away, asleep to slept, back to (!away && !slept), fromPage to ahead, forward to (!away && !ahead))
        if (on.all { (v, show) -> show == (v.visibility == View.VISIBLE) }) return
        val focused = on.any { (v, stays) -> !stays && v.isAccessibilityFocused }
        for ((v, show) in on) v.visibility = if (show) View.VISIBLE else View.INVISIBLE
        if (had && !slept) tell(getString(R.string.reader_asleep_gone))
        if (focused) focusPlay()
    }

    /** Одна кнопка над панелью: возврат к чтению, когда страницу увели руками, или к месту, с которого только что прыгнули.
     * Видна ли она вообще - [ReaderRules.pops], кнопки под текстом - [sides]. */
    private fun pill() {
        sides(); returning.isEnabled = returns()
        val back = now.back?.takeIf { backShown() }; val ahead = now.ahead?.takeIf { SystemClock.uptimeMillis() < kept.aheadUntil }
        val label = if (hidden || now.uri == null || kept.doc == null || !ReaderRules.pops(player.backOver, now.playing)) 0 else if (!kept.follow && now.playing && readingShown()) R.string.reader_to_reading
            else if (back != null) R.string.reader_back_page else if (ahead != null) R.string.reader_ahead_page else 0
        val text = when (label) { 0 -> ""; R.string.reader_back_page -> backLabel(back!!.offset); R.string.reader_ahead_page -> backLabel(ahead!!.offset, ahead = true); else -> getString(label) }
        val had = pill.tag as? Int ?: 0
        val closes = label == R.string.reader_back_page && kept.backStays; val focused = pill.isAccessibilityFocused || pillClose.isAccessibilityFocused
        pillClose.visibility = if (closes) View.VISIBLE else View.GONE
        if (label == had && (label == 0 || pill.text.toString() == text)) return
        pill.tag = label
        if (label != 0) {
            pill.text = text
            pill.setOnClickListener {
                when (label) {
                    R.string.reader_back_page -> goBack()
                    R.string.reader_ahead_page -> goAhead()
                    else -> toVoice()
                }
            }
            pill.visibility = View.VISIBLE
            if (label == R.string.reader_back_page && label != had && back !== backTold) { backTold = back; tell(text) }
            return
        }
        pill.visibility = View.GONE
        if (had == R.string.reader_to_reading && kept.follow) tell(getString(R.string.reader_to_reading_gone))
        if (focused) focusPlay()
    }

    private var asleepPages: (() -> Unit)? = null

    /** После сна честных мест до четырех: где телефон шевельнулся последний раз (поворачиваются и во сне), где его трогали, где
     * завели таймер (больше не трогали - это и есть последнее касание) и где чтение встало. Слова - откуда и правда пойдет чтение, от отметки это чуть раньше. Везде одно предложение - спрашивать не о чем. */
    private fun askAsleep() {
        val doc = kept.doc ?: return; val s = now; val r = s.slept ?: return
        val timer = s.timerAt?.takeIf { it < s.offset }?.let { R.string.reader_asleep_timer to PlayerService.readFrom(it, asleep = true) }
        val touch = s.touch?.let { R.string.reader_asleep_touch to PlayerService.readFrom(it, asleep = true) }?.takeIf { it.second != timer?.second }
        val quiet = if (s.touch == r.first) null else (R.string.reader_asleep_quiet to PlayerService.readFrom(r.first, asleep = true)).takeIf { it.second != timer?.second }
        val places = listOfNotNull(quiet, touch, timer, R.string.reader_asleep_stop to PlayerService.readFrom(s.offset, asleep = false)).distinctBy { it.second }
        fun read(i: Int) = jump(places[i].second, play = true)
        if (places.size == 1) { read(0); return }
        fun rows() = places.map { (name, at) -> eventText(this, getString(name), ReaderRules.firstWords(doc, at), hitPlace(at)) }
        val list = ArrayAdapter(this, R.layout.item_event, ArrayList(rows())).apply { setNotifyOnChange(false) }
        // книгу только открыли: страницы еще считаются, номера встанут в открытое окно
        asleepPages = { val new = rows(); if (new.indices.any { "${new[it]}" != "${list.getItem(it)}" }) { list.clear(); list.addAll(new); list.notifyDataSetChanged(); list.setNotifyOnChange(false) } }
        MaterialAlertDialogBuilder(this).setTitle(R.string.reader_asleep_title).setAdapter(list) { _, i -> read(i) }
            .setNegativeButton(R.string.cancel, null).setOnDismissListener { asleepPages = null }.show().own().listView.run {
                divider = ColorDrawable(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOutlineVariant)); dividerHeight = resources.displayMetrics.density.toInt().coerceAtLeast(1)
            }
    }

    // --- где я, окна и меню ---

    private fun chapterName(offset: Int) = chapterName(kept.doc!!, offset)
    private fun chapterName(doc: BookDoc, offset: Int): String {
        val toc = ReaderRules.toc(doc)
        return ReaderRules.chapterName(toc, ReaderRules.tocIndex(toc, offset)) { getString(R.string.reader_chapter_n, it) }
    }

    private fun placeText(offset: Int): String {
        val b = kept.pages
        val page = b?.number(offset)?.let { (n, all) -> getString(if (b.estimated()) R.string.reader_page_about else R.string.reader_page_of, n, all) }
        return listOfNotNull(chapterName(offset), page).joinToString(". ")
    }

    /** "112", пока номера неточны - "≈112". */
    private fun pageShort(offset: Int): String? { val b = kept.pages; return b?.number(offset)?.let { (n) -> if (b.estimated()) "≈$n" else "$n" } }

    /** "43 %, стр. 112"; пока номера неточны - "стр. ≈112". */
    private fun hitPlace(offset: Int): String {
        val percent = getString(R.string.books_percent, ReaderRules.percent(offset, kept.doc?.length ?: 0))
        return pageShort(offset)?.let { getString(R.string.reader_hit_place, percent, it) } ?: percent
    }

    /** "12 мин", "5 ч 20 мин"; пусто, если считать нечего. */
    private fun left(from: Int, end: Int): String = hours(ReaderRules.leftMin(PlayerService.timeLeft(from, end)))

    /** "Где я": глава, страница и время до конца; если экран от чтения ушел, то и что на экране; сколько пропущено. */
    private fun where(): String? {
        if (kept.doc == null || now.uri == null) return null
        val away = pv.page?.takeIf { want == null && !ReaderRules.partly(it, now) }?.let { getString(R.string.reader_on_screen, placeText(it.startOffset)) }
        val at = ReaderRules.place(now); val doc = kept.doc!!
        val time = listOf(R.string.reader_left_chapter to (Chapters.near(doc, at, 1) ?: doc.length), (if (kept.part == null) R.string.reader_left_book else R.string.reader_left_file) to doc.length)
            .mapNotNull { (s, end) -> left(at, end).ifEmpty { null }?.let { getString(s, it) } }
        val part = kept.part?.let { p ->
            listOfNotNull(getString(R.string.reader_part, p.n, p.of), p.ahead.takeIf { it > 0 }?.let { resources.getQuantityString(R.plurals.reader_part_ahead, it, it) }).joinToString(", ")
        }
        val lost = now.skipped?.let { resources.getQuantityString(R.plurals.reader_skipped, it.count, it.count) }
        val wrong = ReaderRules.trouble(now)?.let { words(it, now.playing) }
        return listOfNotNull((listOf(placeText(at)) + time).joinToString(", "), part, away, lost, wrong).joinToString("\n")
    }

    private fun chapterNow() = ReaderRules.tocIndex(ReaderRules.toc(kept.doc!!), ReaderRules.place(now))

    @VisibleForTesting internal fun contents() {
        val doc = kept.doc ?: return
        val uri = now.uri ?: return; val store = PlayerService.store(this)
        // ответ диска и закрытие приходят позже: к тому времени открытым может быть уже другое оглавление
        lateinit var t: TocDialog
        val show = { e: BookEntry? -> if (toc === t) t.entry = e }
        t = TocDialog(this, doc, ::goTo, now.skipped, ::placeText, { jump(it) }, ::chapter,
            if (prefs.markNotes) { p -> editNote(p, p.note) {} } else null,
            { m -> disk({ store.update(uri) { e -> PlayerRules.unmark(e, m, System.currentTimeMillis()) }; PlayerService.marksChanged(); PlacesFolder.push(this); store.get(uri) }, then = show) }, { sendMarks(doc, it) }, { heads("") }, !OwnText.mine(uri), { if (toc === t) toc = null }, ::pageShort)
        toc = t; t.dialog.own(); t.update(::where, chapterNow())
        disk({ store.get(uri) }, then = show)
    }

    /** Заметка закладки, которая стоит в [at]; закладок в абзаце бывает несколько, тогда спросить, какой. */
    private fun openMark(at: List<Int>) {
        val doc = kept.doc ?: return; val uri = kept.uri ?: return; val store = PlayerService.store(this)
        PlayerService.awake()
        val refocus = returning()
        fun open(offset: Int) = disk({ store.get(uri)?.bookmarks.orEmpty().lastOrNull { it.offset == offset } }) { p -> if (p != null && kept.doc === doc && noting?.isShowing != true) editNote(p, p.note, refocus) }
        if (at.size == 1) { open(at[0]); return }
        MaterialAlertDialogBuilder(this).setTitle(R.string.reader_mark_note).setItems(at.map { markWords(doc, it) }.toTypedArray()) { _, i -> open(at[i]) }
            .setNegativeButton(R.string.cancel) { _, _ -> refocus() }.setOnCancelListener { refocus() }.show().own()
    }
    private fun markWords(doc: BookDoc, at: Int) = ReaderRules.firstWords(doc, at, 12).ifEmpty { getString(R.string.book_illustration) }

    /** Окно заметки к закладке [p] с текстом [text]. Чтение идет дальше. Пока не записано, текст цел: не вышло - окно вернется с ним. */
    private fun editNote(p: Place, text: String, refocus: () -> Unit) {
        val doc = kept.doc ?: return; val uri = kept.uri ?: return; val store = PlayerService.store(this)
        val view = layoutInflater.inflate(R.layout.dialog_note, null)
        view.findViewById<TextView>(R.id.words).text = markWords(doc, p.offset)
        val field = view.findViewById<TextView>(R.id.field)
        field.text = text; kept.draft = p to text
        field.doAfterTextChanged { PlayerService.awake(); kept.draft = p to field.text.toString() }
        fun save() {
            val new = field.text.toString(); kept.draft = null
            var failed = true
            disk({ writeNote(uri, p, new); failed = false; store.get(uri) },
                { if (failed && kept.doc === doc) { kept.draft = p to new; if (!isDestroyed) editNote(p, new, refocus) } }) { e -> toc?.run { entry = e; back(p) } ?: refocus() }
        }
        val d = MaterialAlertDialogBuilder(this).setTitle(R.string.reader_mark_note).setView(view)
            .setPositiveButton(R.string.save) { _, _ -> save() }.setNegativeButton(R.string.cancel) { _, _ -> kept.draft = null; refocus() }.setOnCancelListener { kept.draft = null; refocus() }.create()
        // готовую заметку сначала читают: клавиатура ее не закрывает
        d.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or if (text.isEmpty()) WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE else WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN)
        d.show(); noting = d.own()
        if (text.isEmpty()) field.requestFocus()
    }
    private fun writeNote(uri: String, p: Place, text: String) { PlayerService.store(this).update(uri) { PlayerRules.noted(it, p, text, System.currentTimeMillis()) }; PlacesFolder.push(this) }
    @VisibleForTesting internal var noting: Dialog? = null; private set

    private fun goTo() {
        val doc = kept.doc ?: return; val b = kept.pages ?: return; val p = pv.page ?: return
        val at = ReaderRules.place(now).takeIf { it in p.startOffset until p.endOffset } ?: p.startOffset   // страница издания кончается посреди экрана: важно, где голос
        GoDialog(this, doc.length, b, doc.printed, p, at, where(), now.skipped, ::placeText) { toc?.dialog?.dismiss(); jump(it) }.dialog.own()
    }

    private fun more() = command(PlayerService.TIMER_MORE, player.timerMoreMin)
    private fun timerSheet() = ReaderSheets.timer(this, timerLeft(), player, { command(PlayerService.TIMER, it) }, ::more, PlayerService.markAhead(), PlayerService::chaptersTime) { PlayerSettingsActivity.open(this, R.string.ps_timer) }.own().also { timerSheet = it }

    private fun menu(anchor: View) = PopupMenu(UiLook.menu(this), anchor).run {
        popup = this
        fun item(title: Int, run: () -> Unit) = menu.add(title).setOnMenuItemClickListener { run(); true }
        val gone = panel.visibility == View.GONE
        // кнопок внизу нет, и касание середины не читает: пауза только здесь
        if (gone && prefs.tapCenter != TapCenter.PLAY && now.uri != null) item(if (now.playing) R.string.player_pause else R.string.player_play) { play.performClick() }
        kept.doc?.takeIf { now.uri != null }?.let { doc ->
            now.back?.let { to -> menu.add(backLabel(to.offset)).setOnMenuItemClickListener { goBack(); true } }
            now.ahead?.let { to -> menu.add(backLabel(to.offset, ahead = true)).setOnMenuItemClickListener { goAhead(); true } }
            if (now.playing && !kept.follow) item(R.string.reader_to_reading, ::toVoice)
            item(R.string.player_mark, ::mark)
            // чтец отвечает сам, когда назовет то, куда вернулся фокус из меню; без него - голос книги
            if (player.whereAloud) item(R.string.reader_where) {
                if (ScreenReaders.anyActive(this@ReaderActivity)) pv.postDelayed({ where()?.let { findViewById<View>(R.id.root).announceForAccessibility(it) } }, 700)
                else command(PlayerService.WHERE, 0)
            }
            // фраза та, что звучит при выборе пункта, а не когда открыли меню: чтецом до него идут долго
            item(R.string.reader_phrase) { val s = now; textWindow(R.string.reader_phrase, s.sentence ?: s.offset..s.offset, s.sentence?.first ?: s.offset, repeat = true) }
            pv.examined?.let { at -> item(R.string.reader_paragraph) { ReaderRules.para(doc, at).let { textWindow(R.string.reader_paragraph, it.start..it.start + it.text.length, at) } } }
            if (!picture.isVisible) now.image?.takeIf { !it.key.isNullOrEmpty() }?.let { item(R.string.reader_picture) { showPicture(it) } }
            item(R.string.reader_search) { act(BookAct.FIND) }
            if (hasTerms()) item(R.string.reader_glossary) { glossary() }
            // сноски вслух не читают, а метка мелкая; пока шли по меню, голос мог пройти следующую
            if (!player.footnotes) ReaderRules.lastNote(doc, ReaderRules.place(now))?.let { id -> item(R.string.reader_last_note) { showNote(ReaderRules.lastNote(doc, ReaderRules.place(now)) ?: id) } }
        }
        val rec = recorder.state.value as? RecordState.Running
        if (rec != null) menu.add(getString(R.string.rec_menu_percent, rec.percent)).setOnMenuItemClickListener { showRecording(returning()); true }
        // новая запись стерла бы незаконченную: сначала решить с ней
        else (recorder.state.value as? RecordState.Stopped)?.let { s -> menu.add(getString(R.string.rec_menu_left, s.percent)).setOnMenuItemClickListener { unfinished(s); true } }
        item(R.string.ps_more) { extras(anchor) }
        if (gone && !now.playing && !kept.follow && now.uri != null) item(R.string.reader_to_voice, ::toVoice)   // без кнопок внизу больше неоткуда
        // спрятанные кнопки возвращают и отсюда: движения по странице у чтеца нет
        if (gone) item(R.string.reader_panel_show) { hidePanel(false) }
        else if (pv.scroll || !prefs.swipePanel) item(if (prefs.hideHeader && !ScreenReaders.anyActive(this@ReaderActivity)) R.string.reader_header_hide else R.string.reader_panel_hide) { hidePanel(true) }   // движением не спрятать
        if (!alone()) item(if (prefs.fullScreen) R.string.reader_full_off else R.string.ps_full) { act(BookAct.FULL) }
        item(R.string.player_settings) { PlayerSettingsActivity.open(this@ReaderActivity) }
        item(R.string.reader_books) { toBooks() }
        show(); dimPopup(prefs)
    }

    /** Что нужно реже, вторым окошком на том же месте: с крупным шрифтом длинное меню долго листать. */
    @VisibleForTesting internal fun extras(anchor: View) = PopupMenu(UiLook.menu(this), anchor).run {
        popup = this
        fun item(title: Int, run: () -> Unit) = menu.add(title).also { it.setOnMenuItemClickListener { run(); true } }
        fun check(title: Int, on: Boolean, run: () -> Unit) { item(title, run).setCheckable(true).isChecked = on }
        val doc = kept.doc?.takeIf { now.uri != null }
        check(R.string.reader_night, prefs.night(systemNight())) { act(BookAct.NIGHT) }
        if (doc != null) check(R.string.auto_title, kept.auto) { act(BookAct.AUTO) }
        check(R.string.reader_read_notes, player.footnotes) { player.footnotes = !player.footnotes; PlayerService.notesChanged() }
        if (doc != null) {
            if (Layers.of(doc.lang) === Layers.RU) item(R.string.signs_title) {
                SignsDialog(this@ReaderActivity, PlayerService.signs, doc.chess, PlayerService::setSigns, { PlayerSettingsActivity.open(this@ReaderActivity, R.string.signs_pairs) }) { it.own() }
            }
            item(R.string.fixes_title, ::fixes)
            // там имена слушают: книга говорила бы поверх
            item(R.string.audit_scan) { if (now.playing) link.run { it.pause() }; startActivity(SettingsActivity.names(this@ReaderActivity)) }
            item(R.string.homos_title, ::homos)
            kept.takes?.run {
                series?.let { t -> menu.add(getString(R.string.take_menu, t.book.title)).setOnMenuItemClickListener { takes(t.book.uri); true } }
                if (from.any { it !== series }) item(R.string.take_other) { takes(null) }
            }
            if (recorder.state.value.let { it !is RecordState.Running && it !is RecordState.Stopped }) {   // эти две - в самом меню
                item(R.string.rec_menu, ::record)
                // плашку и уведомление об итоге могли смахнуть, а мест бывает несколько
                recorder.missed(applicationContext)?.takeIf { it.head.uri == now.uri }?.let { menu.add(getString(R.string.rec_menu_missed, it.last.skipped)).setOnMenuItemClickListener { missed(); true } }
            }
        }
        PlayerService.mute.size.let { n -> if (n > 0 && kept.doc != null) menu.add(resources.getQuantityString(R.plurals.reader_skips, n, n)).setOnMenuItemClickListener { skipList(); true } }
        // правило на все книги включали давно и, может быть, ради другой
        kept.doc?.let { SkipRules.count(it, player.brackets) }?.takeIf { it > 0 }?.let { n -> menu.add(resources.getQuantityString(R.plurals.reader_brackets, n, n)).setOnMenuItemClickListener { PlayerSettingsActivity.open(this@ReaderActivity, R.string.ps_brackets); true } }
        if (doc != null && !OwnText.mine(kept.uri.orEmpty())) item(R.string.book_about, ::about)
        if (doc != null && hasNotes()) item(R.string.notes_title, ::notes)
        item(R.string.act_prev, ::previous)
        item(R.string.help_title) { Help.show(this@ReaderActivity).own() }
        show(); dimPopup(prefs)
    }

    /** Кусок книги обычным выделяемым текстом: чтец проходит его по словам и буквам своими средствами. Держит то, на чем
     * открыт; закрытие ничего не перематывает. */
    private fun textWindow(title: Int, range: IntRange, at: Int, repeat: Boolean = false) {
        val doc = kept.doc ?: return
        val refocus = returning()
        val para = ReaderRules.para(doc, range.first)
        val words = if (para.kind == ParaKind.IMAGE) emptyList() else Pronounce.WORD.findAll(para.text).map { para.start + it.range.first..para.start + it.range.last }.filter { it.first in range }.toList()
        lateinit var window: Dialog
        val fix = MaterialButton(this, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
            setText(R.string.pron_menu); minHeight = (48 * resources.displayMetrics.density).roundToInt()
            gravity = Gravity.START or Gravity.CENTER_VERTICAL; (24 * resources.displayMetrics.density).roundToInt().let { setPaddingRelative(it, paddingTop, it, paddingBottom) }   // под фразой, а не среди кнопок окна
            setOnClickListener { keepFocus(); window.dismiss(); pickWord(para.start, words) }   // фокус уходит в следующее окно
        }
        MaterialAlertDialogBuilder(this).setTitle(title).setMessage(ReaderRules.text(doc, range).ifEmpty { getString(R.string.book_illustration) })
            .apply { if (words.isNotEmpty()) setView(fix) }
            .setPositiveButton(R.string.reader_read_from_here) { _, _ -> jump(at, play = true) }
            .apply { if (repeat) setNeutralButton(R.string.reader_retry) { _, _ ->
                if (now.playing) { follow(); command(PlayerService.REPEAT, at) } else jump(at, play = true)   // не вышло и теперь - скажут почему
            } }
            .setNegativeButton(R.string.close, null)
            .setOnDismissListener { refocus() }
            .show().own().also { window = it }.findViewById<TextView>(android.R.id.message)?.run {
                selectable()   // стало целью касания: одна строка ниже 48 dp
                minHeight = (48 * resources.displayMetrics.density).roundToInt(); gravity = Gravity.CENTER_VERTICAL
            }
    }

    /** Слова куска книги списком (места в книге): какое исправить или, с [use], отдать дальше. */
    private fun pickWord(paraStart: Int, words: List<IntRange>, title: Int = R.string.pron_pick, use: (Pronounce) -> Unit = ::pronounce) {
        val doc = kept.doc ?: return
        val p = ReaderRules.para(doc, paraStart)
        val refocus = returning()
        val all = words.map { Pronounce(p, it.first - p.start..it.last - p.start) }
        if (all.size == 1) { use(all[0]); return }
        MaterialAlertDialogBuilder(this).setTitle(title).setItems(all.map { w -> if (all.count { it.word == w.word } > 1) (w.next(true)?.let { w + it } ?: w.next(false)?.let { w + it } ?: w).word else w.word }.toTypedArray()) { _, i -> use(all[i]) }
            .setNegativeButton(R.string.cancel) { _, _ -> refocus() }.setOnCancelListener { refocus() }.show().own()
    }

    /** Окно "Как читать": открывается, когда прочитаны правки книги. */
    private fun pronounce(word: Pronounce) = fixPhrase(word, replace = false)
    /** [replace] - сразу на замене. */
    private fun fixPhrase(word: Pronounce, replace: Boolean) {
        val doc = kept.doc ?: return; val uri = kept.uri ?: return
        val refocus = returning(); val turn = kept.turn
        disk({ PlayerService.store(this).get(uri)?.edits.orEmpty() }) { if (kept.doc === doc && kept.turn == turn && unwatch != null) pronounce(doc, uri, word, it, replace = replace, refocus = refocus) }
    }

    /** После записи плеер считает остаток книги заново: правка слышна сразу. Не записалась - окно вернется с выбранным ([draft]). */
    private fun pronounce(doc: BookDoc, uri: String, word: Pronounce, edits: List<ParaEdit>, draft: PronounceDialog.Draft? = null, replace: Boolean = false, refocus: () -> Unit) {
        val store = PlayerService.store(this); val turn = kept.turn
        lateinit var w: PronounceDialog
        w = PronounceDialog(this, doc, word, edits, whole = !OwnText.mine(uri), PlayerService.mute,
            pause = { now.playing.also { if (it) link.run { c -> c.pause() } } },
            resume = { if (kept.doc === doc && kept.turn == turn) sameBook { it.play() } },   // не ту, что просили открыть за это время
            draft, replace, keep = { kept.wording = it }) { p, scope, say, forms ->
            val was = kept.wording; kept.wording = null; var failed = true
            val to = Prefs(this).let { Dicts.Kind.values().associateWith(it::fixDict) }
            // запись и ее отмена; файлы - не на главном потоке
            // [done] - когда плеер взял новое
            fun write(work: () -> (() -> Unit), done: () -> Unit = {}, last: () -> Unit = {}, then: (() -> Unit) -> Unit) =
                disk(work, { last(); sameBook { it.send(PlayerService.REFRESH, 0).addListener(done, ContextCompat.getMainExecutor(this)) } }, then)
            write({
                if (scope != Pronounce.Scope.ALL && store.get(uri) == null) throw IOException("books.json")   // список не записывается с самого открытия: правке некуда лечь
                val lines = if (say != null && scope == Pronounce.Scope.ALL) (listOf(p.line(say)) + forms.map { it.line() }).groupBy({ it.first }, { it.second }) else emptyMap()
                var was = emptyList<ParaEdit>(); var new = was
                store.update(uri) { e ->
                    was = e.edits; new = if (say == null) p.remove(was) else OtherForm.save(p.save(was, say, scope), forms, scope)
                    if (OwnText.mine(uri)) new = new.map { if (it in was) it else it.copy(word = "") }   // слов своего текста в books.json нет
                    e.copy(edits = new)
                }
                // место вместе с остатком прежней фразы: как здесь читается по правкам [l]
                fun here(l: List<ParaEdit>) = Pronounce.at(p.para, was).let(p::over).here(Pronounce.at(p.para, l))
                val written = ArrayList<Dicts.Kind>()
                val back = {   // убрать только свое: списки и правки за это время могли поменять
                    for (k in written) Dicts.removeLines(filesDir, k, to.getValue(k), lines.getValue(k))
                    store.update(uri) { if (here(it.edits) == here(new)) it.copy(edits = it.edits - (new - was.toSet()).toSet() + (was - new.toSet())) else it }
                }
                // места нет - не остается ничего: ни половины падежей, ни снятых ради них правок
                try { for ((k, l) in lines) { Dicts.appendLines(filesDir, k, to.getValue(k), l); written += k } } catch (e: IOException) { back(); throw e }
                failed = false; back
            }, done = { if (!failed) w.goOn() }, last = {
                // экран скрыт - окно откроет onState, когда вернутся
                if (failed && kept.doc === doc && kept.wording == null) { kept.wording = was; if (was != null && unwatch != null) pronounce(doc, uri, word, edits, was, refocus = refocus) }
                // открыто это или другое слово: книга ждет, пока закроют его; за это время просили другого - не ждет ничего
                if (failed) pronouncing?.takeIf { it !== w && it.dialog.isShowing }?.let { if (kept.turn == turn) it.after(w) } ?: w.goOn()
            }) { undo ->
                val text = if (say == null) getString(R.string.pron_removed) else if (say.isEmpty()) getString(R.string.pron_saved_skip, if (p.stars.isEmpty()) p.word else p.key) else getString(R.string.pron_saved, say.split(" ").joinToString(" ", transform = DictLines::accentDisplay)).let { if (forms.isEmpty()) it else getString(R.string.pron_saved_forms, it, forms.size) }
                bar = snack(findViewById(R.id.root), text) { low().patient().setAction(R.string.undo) { write({ undo(); {} }) {} } }
            }
        }
        w.dialog.own(); pronouncing = w
        w.dialog.window?.decorView?.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {}
            override fun onViewDetachedFromWindow(v: View) = refocus()
        })
    }
    @VisibleForTesting internal var pronouncing: PronounceDialog? = null

    /** Какие свои строки сработали в книге; книгу сменили - окно закрывается вместе с остальными и счет бросает. */
    private fun fixes() {
        val doc = kept.doc ?: return; val uri = kept.uri ?: return
        val refocus = returning(); val turn = kept.turn
        disk({ PlayerService.store(this).get(uri)?.edits.orEmpty() }) {
            if (kept.doc === doc && kept.turn == turn && unwatch != null) FixesDialog(this, doc, it, PlayerService.mute, { at -> jump(at) }, { moveFixes(refocus) }, refocus).also { w -> fixing = w }.dialog.own()
        }
    }
    @VisibleForTesting internal var fixing: FixesDialog? = null; private set

    /** Правки "Только в этой книге" - в свои словари: их услышат все книги и "Книга с ударениями". */
    private fun moveFixes(refocus: () -> Unit) {
        val doc = kept.doc; val uri = kept.uri ?: return; val turn = kept.turn
        disk({ PlayerService.store(this).get(uri)?.edits.orEmpty().filter { it.movable } }) { all ->
            if (kept.doc !== doc || kept.turn != turn || unwatch == null || all.isEmpty()) return@disk
            var going = false
            choose(getString(R.string.fixes_move), all.map { rowText(Dicts.Kind.REPLACE, DictLines.formatReplace(it.word, it.replacement, false)) }, R.string.fixes_move_ok, { if (!going) refocus() }) { on ->
                if (on.isEmpty()) return@choose
                going = true
                val edits = on.map(all::get); val dicts = Prefs(this)
                fun ask(left: List<Dicts.Kind>) {
                    val k = left.firstOrNull() ?: run { moveFixes(uri, edits, dicts); refocus(); return }
                    var next = false
                    pickList(this, dicts, k, if (k == Dicts.Kind.STRESS) R.string.fixes_move_stress else R.string.fixes_move_replace) { next = true; ask(left.drop(1)) }.own().setOnDismissListener { if (!next) refocus() }
                }
                ask(edits.map { Pronounce.line(it.word, it.replacement).first }.distinct().sorted().filter { dicts.ownLists(it).size > 1 || dicts.fixDict(it) in dicts.off(it) })
            }
        }
    }

    /** Отмена убирает свои строки и возвращает правки, кроме слов, которые за это время поправили снова. */
    private fun moveFixes(uri: String, edits: List<ParaEdit>, dicts: Prefs) {
        val store = PlayerService.store(this); val fresh = { command(PlayerService.REFRESH, 0) }
        val to = Dicts.Kind.values().associateWith(dicts::fixDict)
        disk({
            val lines = edits.map { Pronounce.line(it.word, it.replacement) }.groupBy({ it.first }, { it.second }); val written = ArrayList<Dicts.Kind>()
            fun back() { for (k in written) Dicts.removeLines(filesDir, k, to.getValue(k), lines.getValue(k)) }
            try {
                for ((k, l) in lines) { Dicts.appendLines(filesDir, k, to.getValue(k), l); written += k }
                store.update(uri) { it.copy(edits = it.edits - edits.toSet()) }
            } catch (e: IOException) { back(); throw e }
            { back(); store.update(uri) { e -> e.copy(edits = edits.filter { m -> e.edits.none { it.whole && it.word == m.word } } + e.edits) } }
        }, fresh) { undo ->
            findTakes()
            bar = snack(findViewById(R.id.root), resources.getQuantityString(R.plurals.fixes_moved, edits.size, edits.size)) { low().setTextMaxLines(8).patient().setAction(R.string.undo) { disk({ undo(); Unit }, fresh) { findTakes() } } }
        }
    }

    /** Омографы главы, которая перед глазами, а если страница идет за голосом - той, что звучит. */
    private fun homos() {
        val doc = kept.doc ?: return; val uri = kept.uri ?: return; val turn = kept.turn
        val toc = ReaderRules.toc(doc); val here = pageStart().takeIf { playsPage() } ?: ReaderRules.place(now); val i = ReaderRules.tocIndex(toc, here)
        val at = (toc.getOrNull(i) ?: return).start until (toc.getOrNull(i + 1)?.start ?: doc.length)
        val refocus = returning(); val edits = { PlayerService.store(this).get(uri)?.edits.orEmpty() }
        disk(edits) {
            if (kept.doc === doc && kept.turn == turn && unwatch != null) HomosDialog(this, doc, chapterName(doc, here), at, it, PlayerService.mute, ::trial, { to -> jump(to) }, { word, known, then ->
                // запись правки уже стоит в той же очереди: прочитаем с ней
                pronounce(doc, uri, word, known) { if (homos?.dialog?.isShowing == true) disk(edits, then = then) }
            }, refocus).also { w -> homos = w }.dialog.own()
        }
    }
    @VisibleForTesting internal var homos: HomosDialog? = null; private set

    // --- правки из прошлого тома ---

    private var takeScan: TakeScan? = null
    /** Для какой книги [Kept.takes] уже ищут. */
    private var taking: BookDoc? = null

    /** Найти заново, что взять из других книг. */
    private fun findTakes(then: () -> Unit = {}) {
        val doc = kept.doc ?: return; val uri = kept.uri ?: return
        taking = doc
        (takeScan ?: TakeScan(this) { if (kept.doc === it.doc) { kept.takes = it; offerTakes() } }.also { takeScan = it }).of(doc, uri, then)
    }

    private val offering = Runnable { offerTakes() }
    /** Сказать о правках прошлого тома, один раз на книгу. Не поверх чтения, окна или другой плашки: тогда позже. */
    private fun offerTakes() {
        val t = kept.takes ?: return; val from = t.series ?: return
        if (t.offered || kept.takesTold || kept.doc !== t.doc || now.playing || unwatch == null) return
        pv.removeCallbacks(offering)
        if (!hasWindowFocus() || (findViewById<View>(R.id.root).rootView.getTag(R.id.snack) as? Snackbar)?.isShownOrQueued == true) { pv.postDelayed(offering, 1000); return }
        kept.takesTold = true
        disk({ PlayerService.store(this).update(t.uri) { it.copy(offered = true) } }) {}
        bar = snack(findViewById(R.id.root), getString(R.string.take_offer, from.book.title, from.picks.size), noticeMs().toInt()) { low().setTextMaxLines(8).patient().setAction(R.string.take_look) { takes(from.book.uri) } }
    }

    /** Выбрать правки книги [from], без нее - сперва книгу. Свои правки тем временем могли поменять, тогда счет заново. */
    private fun takes(from: String?) {
        val doc = kept.doc ?: return; val uri = kept.uri ?: return
        val refocus = returning(); val turn = kept.turn
        fun here() = kept.doc === doc && kept.turn == turn && unwatch != null
        fun open() {
            if (!here()) return
            val all = kept.takes?.from.orEmpty(); val one = all.firstOrNull { it.book.uri == from }
            if (one != null) { pickTakes(uri, one, refocus); return }
            if (all.isEmpty() || from != null) { Toast.makeText(this, R.string.take_none, Toast.LENGTH_LONG).show(); refocus(); return }
            val names = all.map { t -> getString(R.string.homos_word, listOf(t.book.title, t.book.author).filter { it.isNotBlank() }.joinToString(", "), resources.getQuantityString(R.plurals.take_count, t.picks.size, t.picks.size)) }
            MaterialAlertDialogBuilder(this).setTitle(R.string.take_other).setItems(names.toTypedArray()) { _, i -> pickTakes(uri, all[i], refocus) }
                .setNegativeButton(R.string.cancel) { _, _ -> refocus() }.setOnCancelListener { refocus() }.show().own()
        }
        disk({ PlayerService.store(this).get(uri)?.edits.orEmpty() }) { if (here()) { if (kept.takes?.own == it) open() else findTakes(::open) } }
    }

    private fun pickTakes(uri: String, from: TakeFrom, refocus: () -> Unit) {
        val names = from.picks.map { p -> getString(R.string.homos_reading, rowText(Dicts.Kind.REPLACE, DictLines.formatReplace(p.edit.word, p.edit.replacement, false)), resources.getQuantityString(R.plurals.fixes_times, p.n, p.n)) }
        choose(getString(R.string.take_menu, from.book.title), names, R.string.take_ok, refocus) { on -> take(uri, on.map { from.picks[it].edit }) }
    }

    /** Список правок с отметками, отмечены все; [then] - какие остались. */
    private fun choose(title: String, names: List<String>, ok: Int, refocus: () -> Unit, then: (List<Int>) -> Unit) {
        val on = BooleanArray(names.size) { true }
        lateinit var d: AlertDialog
        fun all() = d.getButton(AlertDialog.BUTTON_NEUTRAL).setText(if (on.all { it }) R.string.take_clear else R.string.take_all)
        d = MaterialAlertDialogBuilder(this).setTitle(title).setMultiChoiceItems(names.toTypedArray(), on) { _, i, yes -> on[i] = yes; all() }
            .setPositiveButton(ok) { _, _ -> then(on.indices.filter { on[it] }) }
            .setNegativeButton(R.string.cancel, null).setNeutralButton(R.string.take_clear, null).setOnDismissListener { refocus() }.show().own()
        // свой обработчик: от обычного окно закрылось бы
        d.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { val yes = !on.all { it }; for (i in on.indices) { on[i] = yes; d.listView.setItemChecked(i, yes) }; all() }
    }

    /** Записать выбранное; плеер берет его сразу, как обычную правку. Отмена убирает только взятое: правка, которую сделали после, цела. */
    private fun take(uri: String, edits: List<ParaEdit>) {
        if (edits.isEmpty()) return
        val store = PlayerService.store(this); val fresh = { command(PlayerService.REFRESH, 0) }
        disk({
            if (store.get(uri) == null) throw IOException("books.json")   // список не записывается с самого открытия
            var got = emptyList<ParaEdit>()
            store.update(uri) { e -> got = TakeRules.fresh(e.edits, edits); e.copy(edits = e.edits + got, offered = true) }
            got
        }, fresh) { got ->
            findTakes()
            if (got.isNotEmpty()) bar = snack(findViewById(R.id.root), resources.getQuantityString(R.plurals.take_done, got.size, got.size)) { low().setTextMaxLines(8).patient().setAction(R.string.undo) {
                disk({ store.update(uri) { it.copy(edits = it.edits - got.toSet()) } }, fresh) { findTakes() }
            } }
        }
    }

    /** Пунктир под исправленными словами страницы; посчитается - появится. */
    private fun underline() {
        if (isDestroyed) return   // начатое перелистывание доигрывается, когда окно уходит, уже после onDestroy
        val doc = kept.doc; val uri = kept.uri; val p = pv.page
        pv.fixed(if (!prefs.markFixes || doc == null || uri == null || p == null) emptyList()
            else (pageFixes ?: PageFixes(this, ::underline).also { pageFixes = it }).of(doc, uri, pv.spread ?: p.startOffset until p.endOffset))
    }
    private var pageFixes: PageFixes? = null

    // --- запись в аудиофайл ---

    /** Что записывать, пока выбирают куда: система за это время могла закрыть и экран, и все приложение. */
    private var asking: RecordRequest? = null
    private var askingHow = RecordMode.NEW
    private var afterRecord: () -> Unit = {}
    /** Запись начали здесь: показать ее ход, как только пойдет. */
    private var starting = false
    private var rec: RecordState = RecordState.Idle
    // к книге на экране не относятся: с ней не закрываются
    @VisibleForTesting internal var recording: RecordProgress? = null; private set
    @VisibleForTesting internal var unfinished: RecordLeft? = null; private set
    @VisibleForTesting internal var missing: MissedDialog? = null; private set
    private var recordBar: Snackbar? = null
    @VisibleForTesting internal var recordChoice: RecordDialog? = null; private set

    private val recordFile = registerForActivityResult(PickRecord(), ::record)
    private val recordFolder = registerForActivityResult(PickFolder(), ::record)

    @VisibleForTesting internal fun record() {
        val doc = kept.doc ?: return; val uri = kept.uri ?: return
        record(doc, uri, if (playsPage()) pageStart()!! else ReaderRules.place(now), returning())
    }
    /** Окно записи книги [uri], сначала глава с местом [at]. */
    private fun record(doc: BookDoc, uri: String, at: Int, refocus: () -> Unit) {
        recordChoice = RecordDialog(this, doc, at, PlayerPrefs(this).pace, refocus, BookRecording.voice(this, uri)) { chapter, split, tempo ->
            pickPlace(RecordRequest(uri, RecordDialog.range(doc, chapter), split, tempo, Uri.EMPTY, doc.title, PlayerPrefs(this).recordKbps), RecordMode.NEW, BookRecording.fileName(doc, chapter), refocus)
        }.also { it.dialog.own() }
    }

    /** Спросить, куда записать; [name] - имя файла, если он один. */
    private fun pickPlace(r: RecordRequest, mode: RecordMode, name: String, refocus: () -> Unit) {
        asking = r; askingHow = mode; afterRecord = refocus
        try { if (r.split == RecordSplit.ONE) recordFile.launch(name) else recordFolder.launch(App.recordPlace(this)) }
        catch (e: ActivityNotFoundException) { asking = null; recordBar(getString(R.string.books_no_picker)); refocus() }
    }

    /** Выбрали, куда записать; null - передумали. */
    private fun record(target: Uri?) {
        val r = asking; asking = null
        if (r == null || target == null) { afterRecord(); return }
        BookRecording.placeOf(target, r.split == RecordSplit.CHAPTERS)?.let { App.setRecordPlace(this, it) }
        go(r.copy(target = target), askingHow)
    }
    private fun go(r: RecordRequest, mode: RecordMode) { starting = true; recorder.start(applicationContext, r, mode); askNotify() }

    private fun onRecord(s: RecordState) {
        val was = rec; rec = s
        if (s is RecordState.Running) {
            recording?.show(s)
            if (starting && recording == null) showRecording(afterRecord)
        } else recording?.dialog?.dismiss()
        if (s !== RecordState.Idle) starting = false
        when {
            s === RecordState.Idle -> if (was is RecordState.Running) recordBar(of(was.request, getString(R.string.rec_cancelled)))
            s === recordTold -> {}   // итог висит до следующей записи, а сказать о нем надо один раз
            s is RecordState.Done -> tellDone()
            // встала на глазах - сказать всегда, осталась от прошлого раза - пока не надоели; поворот не в счет
            s is RecordState.Stopped && s !== recordAsked && !recorder.ask(applicationContext) && was !is RecordState.Running -> recordTold = s
            s is RecordState.Stopped || s is RecordState.Failed -> { recordAsked = s; unfinished(s) }
        }
    }

    /** Итог, плашка о котором сейчас на экране. */
    private var telling: RecordState? = null
    /** Плашка об итоге, когда ее видно: поверх экрана ничего нет. Сказано, когда она ушла сама или ее смахнули: с экраном, не в счет. */
    private fun tellDone() {
        val s = rec as? RecordState.Done ?: return
        if (s === recordTold || s === telling || !hasWindowFocus()) return
        telling = s
        val places = if (s.skipped > 0) recorder.missed(applicationContext) else null
        recordBar(of(s.request, RecordService.message(this, s)), { duration = noticeMs().toInt(); handOut(places?.let { { missed() } }) { recordTold = s } }) {
            if (it == Snackbar.Callback.DISMISS_EVENT_TIMEOUT || it == Snackbar.Callback.DISMISS_EVENT_SWIPE) recordTold = s
            if (telling === s) telling = null
        }
    }

    override fun onWindowFocusChanged(on: Boolean) {
        super.onWindowFocusChanged(on)
        if (!on) return
        if (full()) fullScreen()   // закрывшееся окно строку состояния за собой не прячет
        tellDone(); if (!now.playing) batteryHint()
    }

    /** Чья запись: на экране может быть уже другая книга. */
    private fun of(r: RecordRequest, text: String) = listOf(r.title, text).filter { it.isNotBlank() }.joinToString("\n")

    private fun showRecording(refocus: () -> Unit) {
        val s = recorder.state.value as? RecordState.Running ?: return   // пока шли до пункта меню, закончилась
        recording = RecordProgress(this, s, { recorder.cancel(applicationContext) }) { recording = null; refocus() }
        batteryHint()
    }

    /** Окном, а не плашкой: причину надо успеть прочитать, а записанное ждет решения. Поворот его закроет, и новый экран покажет снова. */
    private fun unfinished(s: RecordState) {
        val refocus = returning(); val r = (s as? RecordState.Stopped)?.request ?: (s as RecordState.Failed).request
        unfinished?.let { unfinished = null; it.dialog.dismiss() }
        unfinished = RecordLeft(this, s, r.title, { afterRecord = refocus; go(r, it) },
            { pickPlace(r, RecordMode.MOVE, BookRecording.folderName(r.title) + ".m4a", refocus) }, { recorder.discard(applicationContext) }) {
            if (unfinished != null) { unfinished = null; recordTold = s; if (!it) refocus() }
        }
    }

    /** Что осталось непрочитанным в записях книги: из плашки, уведомления и меню. Как и в меню, не при незаконченной записи: новая из
     * списка стерла бы ее. */
    private fun missed() {
        if (missing != null) return
        kept.missed = false
        if (recorder.state.value.let { it is RecordState.Running || it is RecordState.Stopped }) return
        val log = recorder.missed(applicationContext) ?: return
        val uri = log.head.uri; val refocus = returning(); kept.missed = true
        missing = MissedDialog(this, log, { at -> if (now.uri == uri && kept.doc != null) jump(at) else { again = false; kept.turn++; open(Uri.parse(uri), at) } }, { doc, at -> record(doc, uri, at, refocus) }) {
            if (missing != null) { missing = null; kept.missed = false; if (!it) refocus() }
        }
    }

    private fun recordBar(text: String, also: Snackbar.() -> Unit = {}, gone: (Int) -> Unit = {}) {
        recordBar = snack(findViewById(R.id.root), text) {
            low().setTextMaxLines(8).patient().also()
            addCallback(object : Snackbar.Callback() { override fun onDismissed(bar: Snackbar?, event: Int) = gone(event) })
        }
    }

    private fun showNote(id: String) {
        val note = noteWords(id) ?: return
        PlayerService.awake()
        val refocus = returning()
        MaterialAlertDialogBuilder(this).setTitle(R.string.reader_note_title).setMessage(note)
            .setPositiveButton(R.string.close, null).setOnDismissListener { refocus() }.show().own()
    }
    private fun noteWords(id: String) = kept.doc?.notes?.get(id)?.joinToString("\n") { if (prefs.tidySpaces) Spaces.drop(it.text) else it.text }

    /** Карточка над панелью с текстом сноски, чья метка в [at] (их там бывает и две); null - убрать. Чтецу о ней не говорится. */
    private fun noteCard(at: Int?) {
        val card = findViewById<View>(R.id.noteCard)
        if (at == kept.note && (at != null) == (card.visibility == View.VISIBLE)) return
        val text = at?.let { ReaderRules.para(kept.doc!!, it) }?.let { p -> p.notes.filter { p.start + it.at == at }.mapNotNull { noteWords(it.id) } }.orEmpty().joinToString("\n")
        kept.note = at
        val focused = noteText.isAccessibilityFocused || noteClose.isAccessibilityFocused
        noteText.text = text; (noteText.parent as View).scrollTo(0, 0)
        card.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
        if (focused && text.isEmpty()) focusPlay()
    }

    /** Куда вернуть фокус чтеца, когда закроется окно, которое сейчас откроют. О закрытии узнаем позже самого закрытия: если
     * человек уже перешел, листает или открыта другая книга, фокус не трогать. С задержкой, как в [land]. */
    private fun returning(): () -> Unit { val id = pv.returnNode; val at = deeds; return { if (id != null && deeds == at) focusLater { pv.refocus(id) } } }

    private fun showPicture(ref: ImageRef) {
        val doc = kept.doc ?: return
        val at = doc.images.entries.firstOrNull { it.value === ref }?.key ?: return
        kept.inPicture = true; ImageActivity.open(this, doc, at)
    }

    /** Долгое нажатие на текст или двойное касание: выделить или сразу то, что выбрали ([ReadingPrefs.holdText]). Слова под пальцем нет - меню. */
    private fun pressed(offset: Int, x: Float, y: Float) {
        when (prefs.holdText) {
            HoldText.MENU -> {}
            HoldText.READ -> { readHere(offset); return }
            HoldText.PLAY -> { play.performClick(); return }
            HoldText.FIX -> wordAt(offset)?.let { pronounce(it); return }
        }
        selectWord(offset, x, y)
    }
    /** Чтецу выделение не вести: ему меню слова, как и на картинке. */
    private fun selectWord(offset: Int, x: Float, y: Float) { if (ScreenReaders.anyActive(this) || !pv.select(offset)) wordMenu(offset, x, y) }

    @VisibleForTesting internal val selectBar by lazy { SelectionBar(pv, ::selectItems) }
    private fun selectItems(menu: Menu, r: IntRange) {
        val doc = kept.doc ?: return
        /** [main] - на самой панели, остальное в "Еще". Выделение свое дело сделало и снимается. */
        fun item(title: Int, main: Boolean = false, act: () -> Unit) = menu.add(0, title, 0, title).setOnMenuItemClickListener { if (title != R.string.reader_read_from_here) pv.deselect(); act(); true }
            .setShowAsAction(if (main) MenuItem.SHOW_AS_ACTION_IF_ROOM else MenuItem.SHOW_AS_ACTION_NEVER)
        val word = if (PageSelection.single(doc, r)) wordAt(r.first) else null
        fun text() = PageSelection.text(doc, r)
        item(R.string.reader_read_from_here, main = true) { readHere(r.first) }   // снимет его сам, см. [follow]
        item(android.R.string.copy, main = true) { copy(text()) }
        item(R.string.rec_share, main = true) { startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text()), null)) }
        word?.let { w -> item(R.string.reader_stress, main = true) { pronounce(w) } } ?: PageSelection.phrase(doc, r)?.let { w -> item(R.string.reader_replace, main = true) { fixPhrase(w, replace = true) } }
        item(lookupName()) { lookup(word?.word ?: text()) }
        word?.let { w ->
            item(R.string.reader_was) { was(w) }
            if (hasTerms()) item(R.string.reader_term) { glossary(w.word) }
        }
        if (prefs.spellWord) ReaderRules.para(doc, r.first).let { p -> SignBySign.at(p.text, r.first - p.start)?.takeIf { r.last - p.start in it }?.let { s -> item(R.string.reader_signs) { bySigns(p.text.substring(s)) } } }
        if (SkipRules.at(doc, r.first, r.last).any(::canSkip)) item(R.string.reader_skip) { askSkip(r.first, r.last + 1) }
        headAt(r)?.let { p -> item(R.string.reader_head) { askHeads(p) } }
    }
    private fun was(w: Pronounce) { kept.doc?.let { SearchDialog(this, it, w.para.start + w.range.first, w.word, ::hitPlace, ::look).dialog.own() } }

    private fun wordAt(offset: Int): Pronounce? = kept.doc?.let { ReaderRules.para(it, offset) }?.takeIf { it.kind != ParaKind.IMAGE }
        ?.let { p -> Pronounce.wordAt(p.text, offset - p.start)?.let { Pronounce(p, it) } }

    @VisibleForTesting internal fun wordMenu(offset: Int, x: Float, y: Float) {
        val host = findViewById<ViewGroup>(R.id.page)
        val at = View(this).apply { translationX = x; translationY = y }
        host.addView(at, 1, 1)
        PopupMenu(UiLook.menu(this), at).run {
            popup = this
            menu.add(R.string.reader_read_from_here).setOnMenuItemClickListener { readHere(offset); true }
            kept.doc?.let { ReaderRules.para(it, offset) }?.takeIf { it.kind != ParaKind.IMAGE }?.let { p ->
                val word = wordAt(offset)
                fun lookup() { word?.let { w -> menu.add(lookupName()).setOnMenuItemClickListener { lookup(w.word); true } } }
                word?.let { w -> menu.add(getString(R.string.pron_word, w.word)).setOnMenuItemClickListener { pronounce(w); true } }
                if (!prefs.wordApps) lookup()
                word?.let { w -> menu.add(R.string.reader_was).setOnMenuItemClickListener { was(w); true } }
                if (hasTerms()) word?.let { w -> menu.add(R.string.reader_term).setOnMenuItemClickListener { glossary(w.word); true } }
                menu.add(R.string.reader_copy).setOnMenuItemClickListener { copyPhrase(offset, offset + 1); true }
                menu.add(R.string.reader_select).setOnMenuItemClickListener { textWindow(R.string.reader_select, p.start..p.start + p.text.length, offset); true }
                if (prefs.spellWord) SignBySign.at(p.text, offset - p.start)?.let { r -> menu.add(R.string.reader_signs).setOnMenuItemClickListener { bySigns(p.text.substring(r)); true } }
                if (SkipRules.at(kept.doc!!, offset).any(::canSkip)) menu.add(R.string.reader_skip).setOnMenuItemClickListener { askSkip(offset, offset + 1); true }
                headAt(offset..offset)?.let { menu.add(R.string.reader_head).setOnMenuItemClickListener { _ -> askHeads(it); true } }
                if (prefs.wordApps) lookup()
            }
            setOnDismissListener { host.removeView(at) }
            show(); dimPopup(prefs)
        }
    }

    // --- слово и фраза наружу, что не читать ---

    private fun hasNotes() = kept.doc?.let { d -> d.chapters.any { c -> c.paras.any { p -> p.notes.any { it.id in d.notes } } } } == true
    private fun notes() { kept.doc?.let { NotesDialog(this, it, ReaderRules.place(now), prefs.tidySpaces, ::hitPlace, ::look, returning()).dialog.own() } }
    private fun hasTerms() = !kept.doc?.glossary.isNullOrEmpty()
    private fun glossary(word: String = "") { kept.doc?.let { GlossaryDialog(this, it.glossary, word, returning()).dialog.own() } }

    private fun lookupName() = if (prefs.wordApps) R.string.reader_word_apps else R.string.reader_lookup

    /** Отдать слово словарю или переводчику, который есть на телефоне. С [ReadingPrefs.wordApps] - и тем, кого нет в меню
     * выделенного текста: они отвечают на "объяснить" и "перевести". */
    private fun lookup(word: String) {
        val process = Intent(Intent.ACTION_PROCESS_TEXT).setType("text/plain").putExtra(Intent.EXTRA_PROCESS_TEXT, word).putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true)
        val more = if (prefs.wordApps) WORD_ACTIONS.map { Intent(it).putExtra(Intent.EXTRA_TEXT, word) } else emptyList()
        val seen = HashSet<String>()
        val found = (listOf(process) + more + Intent(DICTIONARY).putExtra("EXTRA_QUERY", word)).map { ask -> ask to packageManager.queryIntentActivities(ask, 0).map { it.activityInfo }.filter { it.exported } }
            .filter { (ask, l) -> l.map { seen.add(it.packageName) }.any { it } || ask.action != DICTIONARY }   // словарь, который уже ответил на общую просьбу, второй раз не нужен
        val asks = found.filter { (_, l) -> l.any { it.packageName != packageName } }.map { it.first }
        val (own, others) = found.flatMap { it.second }.map { ComponentName(it.packageName, it.name) }.distinct().partition { it.packageName == packageName }
        // ponytail: на Android 6 исключить себя из списка нельзя, там среди программ будет и RuVoice
        val go = if (others.size == 1) asks[0].setComponent(others[0]) else if (asks.isEmpty()) null else Intent.createChooser(asks[0], null)
            .putExtra(Intent.EXTRA_ALTERNATE_INTENTS, asks.drop(1).toTypedArray()).putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, own.toTypedArray())
        try { if (go == null) throw ActivityNotFoundException(); startActivity(go) }
        catch (e: ActivityNotFoundException) { Toast.makeText(this, R.string.reader_no_lookup, Toast.LENGTH_LONG).show() }
        catch (e: SecurityException) { Toast.makeText(this, R.string.reader_no_lookup, Toast.LENGTH_LONG).show() }   // чужое окно закрыто разрешением
    }

    private fun copy(s: String) {
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(kept.doc?.title, s))
        if (Build.VERSION.SDK_INT < 33) Toast.makeText(this, R.string.reader_copied, Toast.LENGTH_SHORT).show()   // новее говорит сама система
    }

    /** Скопировать предложение; если в куске с [from] до [to] их несколько - спросить, какое. */
    private fun copyPhrase(from: Int, to: Int) {
        val doc = kept.doc ?: return
        val all = PlayerService.phrases(from, to).ifEmpty { ReaderRules.para(doc, from).let { listOf(it.start until it.start + it.text.length) } }.map { ReaderRules.text(doc, it) }.filter { it.isNotEmpty() }
        if (all.size < 2) { all.firstOrNull()?.let(::copy); return }
        val refocus = returning()
        MaterialAlertDialogBuilder(this).setTitle(R.string.reader_copy).setItems(all.toTypedArray()) { _, i -> copy(all[i]); refocus() }
            .setNegativeButton(R.string.cancel) { _, _ -> refocus() }.setOnCancelListener { refocus() }.show().own()
    }

    /** Какое слово куска с [from] до [to] прочитать по знакам. */
    private fun pickSigns(from: Int, to: Int) {
        val p = ReaderRules.para(kept.doc ?: return, from)
        val all = SignBySign.all(p.text).filter { p.start + it.first in from until to }.map { p.text.substring(it) }
        if (all.size < 2) { all.firstOrNull()?.let(::bySigns); return }
        val refocus = returning()
        MaterialAlertDialogBuilder(this).setTitle(R.string.reader_signs).setItems(all.toTypedArray()) { _, i -> bySigns(all[i]) }
            .setNegativeButton(R.string.cancel) { _, _ -> refocus() }.setOnCancelListener { refocus() }.show().own()
    }

    /** Прочитать слово [word] по знакам, как оно написано в книге: ни ее правил, ни словарей это не меняет. Книга ждет закрытия окна. */
    private fun bySigns(word: String) {
        val doc = kept.doc ?: return
        val refocus = returning(); val t = trial(); var said: String? = null
        val w = MaterialAlertDialogBuilder(this).setTitle(R.string.reader_signs).setMessage(word.replace("\u00AD", "")).setPositiveButton(R.string.close, null)
            .setNeutralButton(R.string.lead_again, null).setOnDismissListener { t.close(); t.goOn(); refocus() }.show().own()
        fun trouble(text: Int) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()
        fun play() {
            val text = said ?: return
            t.silence()
            if (!t.take()) { trouble(R.string.reader_trouble_focus); return }
            // по буквам слушают, чтобы расслышать: темп книги сюда не идет, медленнее обычного - можно
            fun start() = t.play(t.reader(SoundTrial.one(text, doc.lang)) { trouble(R.string.reader_trouble_failed) }.apply { tempo = tempo.coerceAtMost(1f) })
            if (ScreenReaders.anyActive(this)) t.quiet(300, 4000) { start() } else start()   // чтец называет открывшееся окно
        }
        w.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { play() }
        // имена знаков приходят с данными движка
        disk({ SileroModels.shared(this).data; SignBySign.say(word, Layers.of(bookLang(this))) }) {
            // пока имена читались, с экрана уходили: скажет кнопка
            if (w.isShowing) { said = it; if (!t.left) play() }
        }
    }

    /** Звук из окна поверх книги: на первый звук она встает, окно закрыли - читает дальше. [stopped] - звук кончился. */
    private fun trial(stopped: () -> Unit = {}): SoundTrial {
        val doc = kept.doc; val turn = kept.turn
        return SoundTrial(this, { now.playing.also { if (it) link.run { c -> c.pause() } } }, { if (kept.doc === doc && kept.turn == turn) sameBook { it.play() } }, stopped).also { trial = it }
    }
    @VisibleForTesting internal var trial: SoundTrial? = null; private set
    /** Голос и движок меняют поверх книги. */
    private val voicePick by lazy { VoicePick(this, { it() }) { d, t -> d?.own(); trial = t } }

    /** Правила еще нет; строку своего текста в книги не записать: их список уходит в облачную копию. */
    private fun canSkip(r: SkipRule) = r !in PlayerService.mute && r !in player.brackets && !(r is SkipRule.Line && OwnText.mine(kept.uri.orEmpty()))

    /** Чего не читать: что нашлось в этом месте и сколько такого в книге. */
    private fun askSkip(from: Int, to: Int) {
        val doc = kept.doc ?: return
        val all = SkipRules.offer(doc, from, to - 1).filter { canSkip(it.rule) }
        if (all.isEmpty()) return
        val refocus = returning()
        val names = all.map { o -> resources.getQuantityString(when (o.rule) { is SkipRule.Line -> R.plurals.reader_skip_line; is SkipRule.Brackets -> if (o.rule.square) R.plurals.reader_skip_square else R.plurals.reader_skip_round }, o.count, o.count) }
        MaterialAlertDialogBuilder(this).setTitle(R.string.reader_skip).setItems(names.toTypedArray()) { _, i ->
            val rule = all[i].rule
            skips({ it - rule + rule }) { bar = snack(findViewById(R.id.root), getString(R.string.reader_skip_done)) { low().setTextMaxLines(8).patient().setAction(R.string.undo) { skips({ it - rule }) } } }
            refocus()
        }.setNegativeButton(R.string.cancel) { _, _ -> refocus() }.setOnCancelListener { refocus() }.show().own()
    }

    /** Абзац вокруг [r], если это может быть заголовок: один и короткий. Свой текст не делить: образец - его строка, а запись о книге уходит в облачную копию. */
    private fun headAt(r: IntRange): Para? = kept.doc?.takeIf { !OwnText.mine(kept.uri.orEmpty()) }?.let { ReaderRules.para(it, r.first) }?.takeIf { !it.kind.stub && it.text.trim().length in 1..HeadLike.MAX && r.last <= it.start + it.text.length }

    /** По образцу [p] нашлись другие заголовки: показать их и разделить книгу. */
    private fun askHeads(p: Para) {
        val doc = kept.doc ?: return; val refocus = returning()
        disk({ HeadLike.find(doc, p.text).map { ReaderRules.para(doc, it).text.trim() } }) { all ->
            if (kept.doc !== doc) return@disk
            val b = MaterialAlertDialogBuilder(this)
            if (all.size < 2) b.setTitle(R.string.reader_head).setMessage(R.string.reader_heads_none).setPositiveButton(R.string.close) { _, _ -> refocus() }
            else b.setTitle(resources.getQuantityString(R.plurals.reader_heads_found, all.size, all.size)).setMessage(all.take(20).joinToString("\n") + if (all.size > 20) "\n…" else "")
                .setPositiveButton(R.string.reader_heads_split) { _, _ -> heads(p.text, p.start) }.setNegativeButton(R.string.cancel) { _, _ -> refocus() }
            b.setOnCancelListener { refocus() }.show().own()
        }
    }
    /** Поделить книгу на главы по образцу [sample], "" - как в файле. Она откроется заново на том же месте, и чтение пойдет дальше.
     * Кто читал глазами, увидит место [at] - заголовок, который он выбрал и который теперь начинает страницу. */
    private fun heads(sample: String, at: Int? = null) {
        val uri = kept.uri ?: return; val store = PlayerService.store(this)
        val view = if (now.playing || kept.follow) -1 else at ?: pv.page?.startOffset ?: -1
        disk({
            // файл мог пропасть (облако без сети, вынутая карта): открытую книгу тогда не закрывать
            val there = try { BookFiles.content(this, Uri.parse(uri)); true } catch (e: Exception) { false }
            if (there) store.update(uri) { it.copy(heads = sample, view = view) }; there
        }) { there -> if (there) PlayerService.reopen() else bar = snack(findViewById(R.id.root), getString(R.string.reader_heads_gone)) { low() } }
    }

    /** Сменить правила книги; остаток ее плеер считает заново. */
    private fun skips(change: (List<SkipRule>) -> List<SkipRule>, then: () -> Unit = {}) {
        val uri = kept.uri ?: return; val store = PlayerService.store(this)
        disk({ store.update(uri) { it.copy(skips = change(it.skips)) } }, { command(PlayerService.REFRESH, 0) }) { then() }
    }

    /** Чего книга не читает: снятая отметка возвращает. */
    private fun skipList() {
        val all = PlayerService.mute; val on = BooleanArray(all.size) { true }
        val refocus = returning()
        val names = all.map { when (it) { is SkipRule.Line -> getString(R.string.reader_skipped_line, it.text); is SkipRule.Brackets -> getString(if (it.square) R.string.reader_skipped_square else R.string.reader_skipped_round) } }
        MaterialAlertDialogBuilder(this).setTitle(R.string.reader_skips_title).setMultiChoiceItems(names.toTypedArray(), on) { _, i, yes -> on[i] = yes }
            .setPositiveButton(R.string.reader_skips_ok) { _, _ -> all.filterIndexed { i, _ -> !on[i] }.toSet().let { gone -> if (gone.isNotEmpty()) skips({ it - gone }) } }
            .setNegativeButton(R.string.cancel, null).setOnDismissListener { refocus() }.show().own()
    }

    /** Закладки простым текстом в любую программу. */
    private fun sendMarks(doc: BookDoc, marks: List<Place>) {
        val image = getString(R.string.book_illustration)
        disk({ MarksText.build(doc, marks, { at -> PlayerService.phrases(at).firstOrNull() ?: ReaderRules.para(doc, at).let { it.start..it.start + it.text.length } }, { chapterName(doc, it) }, image, if (prefs.markNotes) { s -> getString(R.string.reader_mark_line, s) } else null) { n, of -> getString(R.string.reader_marks_cut, n, of) } }) {
            val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, it).putExtra(Intent.EXTRA_SUBJECT, doc.title)
            startActivity(Intent.createChooser(send, null))
        }
    }

    // --- яркость, касания, кнопки громкости ---

    /** Палец ведет по левому или правому краю: яркость только этого окна; ниже минимума затемняется все окно. */
    private fun brighten(dy: Float) {
        val from = level ?: prefs.brightness.takeIf { it > -1f } ?: (Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128) / 255f)
        // от верхней трети до верха пальцу идти мало: чем меньше полоса, тем короче ход на всю яркость
        level = (from - dy / (pv.height * (1 + prefs.edgeThirds) / 4f)).coerceIn(-0.6f, 1f)
        window.bright(prefs, level!!)
    }

    /** Касание страницы или панели: человек не спит. Шапка не в счет: "+10 минут" не должно заодно завести таймер заново. */
    private fun touched(e: MotionEvent) {
        val r = Rect(); header.getGlobalVisibleRect(r)
        if (header.isVisible && e.y <= r.bottom && (prefs.headerPlace == HeaderPlace.TOP || e.y >= r.top)) return
        timer.getGlobalVisibleRect(r)   // и внизу он как в шапке: посмотреть на срок не значит продлить его
        if (!timer.isShown || !r.contains(e.x.toInt(), e.y.toInt())) PlayerService.awake()
    }

    override fun dispatchTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN) { level = null; swallow = tooSoon(e); touched(e) }
        if (swallow) return true
        val r = super.dispatchTouchEvent(e)
        // в настройки - один раз: до Android 8 каждая запись - целый файл, и уход с экрана ждал бы их все
        if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) level?.let { prefs.brightness = it }
        return r
    }

    /** Чтец водит пальцем по экрану: касаний при этом нет, есть наведение. */
    override fun dispatchGenericMotionEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_HOVER_ENTER) { keepFocus(); touched(e) }
        return super.dispatchGenericMotionEvent(e)
    }

    private val volumeKeys = VolumeKeys()
    /** При экранном чтеце, если не просили иного, это всегда громкость. */
    private fun ours() = prefs.volumeKeysWithReader || !byTouch()
    private fun turns() = prefs.volumeKeysTurnPages && ours() && pv.page != null && !hidden   // листать нечего или страница прежней книги спрятана - клавиша меняет громкость
    private fun steps() = prefs.volumeKeysAloud.act != null && ours()
    /** Включен экранный чтец с исследованием касанием. */
    private fun byTouch() = getSystemService(AccessibilityManager::class.java).isTouchExplorationEnabled

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (volumeKeys.down(keyCode, event.repeatCount, now.playing, turns(), steps())) {
            VolumeKeys.Does.VOLUME -> return super.onKeyDown(keyCode, event)
            VolumeKeys.Does.NOTHING -> return true
            // съеденная клавиша громкости не меняет, и таймер сна о ней не узнал бы
            VolumeKeys.Does.STEP -> { PlayerService.awake(); prefs.volumeKeysAloud.act?.let { step(it, on = keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) }; return true }
            VolumeKeys.Does.TURN -> turnByHand(if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) Zone.PREV else Zone.NEXT)
        }
        // фокус чтеца в тексте сам переходит на новую страницу; стоял на кнопке - поставить, иначе страница сменится молча
        if (byTouch() && pv.focusedNode == null) focusLater { if (pv.focusedNode == null) pv.page?.let { pv.focusAt(it.startOffset) } }
        return true
    }
    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean = volumeKeys.up(keyCode, now.playing, turns(), steps()) || super.onKeyUp(keyCode, event)

    companion object {
        /** Intent.ACTION_DEFINE и ACTION_TRANSLATE: константы есть с Android 10, программы с ними - раньше. */
        /** Словари: действие придумал ColorDict, его понимает и GoldenDict, а выделенный текст оба не принимают. */
        private const val DICTIONARY = "colordict.intent.action.SEARCH"
        private val WORD_ACTIONS = listOf("android.intent.action.DEFINE", "android.intent.action.TRANSLATE")
        @VisibleForTesting internal val io = Executors.newSingleThreadExecutor { Thread(it, "reader-disk") }
        private val LATE = setOf("paperDay", "paperNight", "typeface")
        private val TOLD = setOf("tapAsked", "helpTold", "panelTold", "headerTold")
        private val NOTHING = LiveState(null, 0, 0, null, 0, false, 1f)

        /** Открыть книгу [uri] на экране с сохраненного места, без звука. */
        fun open(ctx: Context, uri: Uri) = ctx.startActivity(Intent(ctx, ReaderActivity::class.java).setData(uri))
        /** То же и сразу читать вслух. Не в Intent: экран открыт наружу, чужая программа звук не включает (кроме "Поделиться" с [PlayerPrefs.readShared]). */
        fun aloud(ctx: Context, uri: Uri) { aloud = uri; open(ctx, uri) }
        private var aloud: Uri? = null
        /** Ярлык книги на главном экране. */
        private const val PINNED = "ru.kost.ruvoice.PINNED"
        fun pinned(ctx: Context, uri: Uri): Intent = Intent(PINNED, uri, ctx, ReaderActivity::class.java)

        /** Читать последнюю книгу: res/xml/shortcuts.xml. Экран открыт наружу: чужой программе он ничего не отвечает. */
        private const val CONTINUE = "ru.kost.ruvoice.CONTINUE"
        @VisibleForTesting @Volatile var calmForTest: Long? = null
        /** Открыть список непрочитанного в последней записи. */
        private const val MISSED = "ru.kost.ruvoice.MISSED"
        fun missed(ctx: Context): Intent = Intent(ctx, ReaderActivity::class.java).setAction(MISSED)
        private const val RECORD = "record"
        private const val DRAFT = "draft"
        @VisibleForTesting internal var recorder = Recorder()
        /** Итог записи, о котором уже сказали: живет, пока жив сам итог. */
        private var recordTold: RecordState? = null
        /** Итог, окно о котором уже посчитано ([Recorder.ask]). */
        private var recordAsked: RecordState? = null
        private const val PASTE = "ru.kost.ruvoice.PASTE"
        private const val PICKED = "ru.kost.ruvoice.PICKED"
        /** Не в Intent: длинный текст и тысяча файлов через binder не пролезут. */
        private var pasted: String? = null
        private var picked: List<Uri>? = null
        /** Открыть выбранные файлы: несколько читаются подряд. */
        fun open(ctx: Context, uris: List<Uri>) { picked = uris; ctx.startActivity(Intent(ctx, ReaderActivity::class.java).setAction(PICKED)) }
        /** Читать вставленный текст. */
        fun paste(ctx: Context, text: String) { pasted = text; ctx.startActivity(Intent(ctx, ReaderActivity::class.java).setAction(PASTE)) }
    }
}
