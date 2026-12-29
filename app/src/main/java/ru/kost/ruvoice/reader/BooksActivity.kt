package ru.kost.ruvoice.reader

import android.app.ActivityManager
import android.content.ActivityNotFoundException
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.text.format.DateFormat
import android.view.LayoutInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.addCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.ActivityResultLauncher
import androidx.annotation.VisibleForTesting
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.PopupMenu
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.color.DynamicColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.tabs.TabLayout
import ru.kost.ruvoice.App
import ru.kost.ruvoice.R
import ru.kost.ruvoice.tip
import ru.kost.ruvoice.SettingsActivity
import ru.kost.ruvoice.UserError
import ru.kost.ruvoice.action
import ru.kost.ruvoice.clearActions
import ru.kost.ruvoice.clickLabel
import ru.kost.ruvoice.errorText
import ru.kost.ruvoice.library.LibBook
import ru.kost.ruvoice.library.LibOrder
import ru.kost.ruvoice.library.LibRules
import ru.kost.ruvoice.library.LibSort
import ru.kost.ruvoice.library.LibStage
import ru.kost.ruvoice.library.LibState
import ru.kost.ruvoice.library.Library
import ru.kost.ruvoice.player.BookEntry
import ru.kost.ruvoice.player.BookFiles
import ru.kost.ruvoice.player.BookRecording
import ru.kost.ruvoice.player.BooksFile
import ru.kost.ruvoice.player.LiveState
import ru.kost.ruvoice.player.OwnText
import ru.kost.ruvoice.player.PlacesFolder
import ru.kost.ruvoice.player.PlayerPrefs
import ru.kost.ruvoice.player.PlayerRules
import ru.kost.ruvoice.player.PlayerService
import ru.kost.ruvoice.player.RecordState
import ru.kost.ruvoice.patient
import ru.kost.ruvoice.say
import ru.kost.ruvoice.snack
import ru.kost.ruvoice.stackIfTight
import ru.kost.ruvoice.uiLocale
import java.io.File
import java.util.Date
import java.util.concurrent.Executors

/** "RuVoice Книги": последние книги и открытие файла, вторая вкладка - библиотека ([LibraryPane]). Книга, до которой больше не дотянуться, остается в списке со своим
 * местом: файл можно выбрать снова, убирает ее только человек. */
class BooksActivity : AppCompatActivity() {
    /** [twin] - чем отличить от книги с тем же названием и автором ([BookRules.twins]), "" - такой нет. */
    private class Row(val book: BookEntry, val lost: Boolean, val twin: String)

    /** Переживает поворот, но не смерть процесса: выбранное (uri), null - не выбирают, и убранное, что еще можно вернуть. */
    class Kept : ViewModel() { var picked: Set<String>? = null; val bin = BookBin() }
    private val kept: Kept by lazy { ViewModelProvider(this)[Kept::class.java] }

    /** Строки на экране. */
    private var rows = emptyList<Row>()
    /** Все последние книги; только для потока [io]. */
    private var all = emptyList<Row>()
    /** Записи прочесть заново. */
    @Volatile private var stale = true
    /** Сколько последних книг без поиска и фильтра. */
    private var total = 0
    /** Номер просьбы: строки по прежней не показываются. */
    @Volatile private var turn = 0
    /** Что показывают [rows]: поиск, фильтр и порядок. */
    private var view: Any? = null
    private val prefs by lazy { PlayerPrefs(this) }
    private val shelf by lazy { Shelf(this, findViewById(R.id.recent), findViewById(R.id.books), findViewById(R.id.recentStatus), prefs::recentFilter, prefs::recentSort) { fill() } }
    private val adapter = Adapter()
    /** Книга, открытая в плеере, и звучит ли она. */
    private var live: Pair<String, Boolean>? = null
    private var unwatch: (() -> Unit)? = null
    private val trouble by lazy { TroubleRow(findViewById(R.id.trouble)) }
    private val now by lazy { NowReading(findViewById(R.id.nowReading)) }
    /** Файл потерянной книги выбирают тем же путем: место к новому uri переносит плеер, узнав книгу по содержимому. */
    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { if (it != null) ReaderActivity.open(this, it) }
    /** Файлов можно выбрать несколько, они читаются подряд. */
    private val many = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { if (it.isNotEmpty()) ReaderActivity.open(this, it) }

    /** Только память телефона и карта: в облачной папке каждое название пришлось бы скачивать. */
    private val folder: ActivityResultLauncher<Uri?> = registerForActivityResult(PickFolder(local = true)) { if (it != null) library.added(it) }
    @VisibleForTesting internal val covers by lazy { Covers(this) }
    @VisibleForTesting internal val library by lazy { LibraryPane(this, io, covers, { choose { folder.launch(null) } }, { b, e -> acts(e, b) }) { n ->
        count(1, R.string.library_tab, n)
        val now = Library.index.folders.map { it.tree }; if (folders != null && folders != now) load(); folders = now
    } }
    /** Папки библиотеки: с ними приходит и уходит право открывать последние книги из них. */
    private var folders: List<String>? = null
    private val tabs by lazy { findViewById<TabLayout>(R.id.tabs) }

    private val saver = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { if (it != null) savePlaces(it) }
    private val loader = registerForActivityResult(ActivityResultContracts.OpenDocument()) { if (it != null) readPlaces(it) }
    private val places: PlacesDialog = PlacesDialog(this, ::snack) { load(); shareTrouble() }

    private val look by lazy { ReadingPrefs(this) }
    override fun attachBaseContext(base: Context) { nightWithBook(base); super.attachBaseContext(base) }
    /** Поверх открылось меню или окно, а не другой экран: притушить и его. До Android 10 оно остается ярким. */
    override fun onWindowFocusChanged(on: Boolean) { super.onWindowFocusChanged(on); if (!on && lifecycle.currentState == Lifecycle.State.RESUMED) dimPopup(look) }

    override fun onCreate(savedInstanceState: Bundle?) {
        DynamicColors.applyToActivityIfAvailable(this)
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_books)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        // система по "Назад" только прячет экран со значка, и значок показал бы снова список. Раньше library: там свой "Назад" по папкам
        onBackPressedDispatcher.addCallback(this) { if (kept.picked != null) endPick() else if (tabs.selectedTabPosition == 0 && shelf.query.isNotEmpty()) shelf.clearQuery() else { PlayerService.leave(); finish() } }
        // itemAnimator null: строка меняется на месте, и фокус чтеца остается на ней
        findViewById<RecyclerView>(R.id.books).let { it.layoutManager = LinearLayoutManager(this); it.adapter = adapter; it.itemAnimator = null }
        adapter.stateRestorationPolicy = RecyclerView.Adapter.StateRestorationPolicy.PREVENT_WHEN_EMPTY   // поворот: строки приходят позже экрана
        findViewById<LinearLayout>(R.id.buttons).stackIfTight()
        findViewById<View>(R.id.open).setOnClickListener { choose { many.launch(arrayOf("*/*")) } }
        toolbar.menu.run {
            several = add(R.string.books_pick_many).setOnMenuItemClickListener { pickMany(null); true }
            refresh = add(R.string.library_refresh).setOnMenuItemClickListener { library.refresh(); true }
            add(R.string.library_folders).setOnMenuItemClickListener { tabs.selectTab(tabs.getTabAt(1)); library.folders(); true }
            add(R.string.books_save).setOnMenuItemClickListener { askSave(); true }
            add(R.string.books_load).setOnMenuItemClickListener { choose { loader.launch(arrayOf("application/json", "text/*", "*/*")) }; true }
            add(R.string.places_folder).setOnMenuItemClickListener { places.show(); true }
        }
        findViewById<View>(R.id.paste).setOnClickListener { paste() }
        findViewById<View>(R.id.pickAll).setOnClickListener { select(BookRules.pickAll(kept.picked.orEmpty(), rows.map { it.book.uri })) }
        findViewById<View>(R.id.pickRemove).setOnClickListener { val uris = kept.picked.orEmpty(); io.execute { val l = all.filter { it.book.uri in uris }; runOnUiThread { if (!isDestroyed && l.isNotEmpty()) askRemove(l) } } }
        // у библиотеки свои действия с теми же книгами: убранное к этому времени убрано
        fun tab(i: Int) { shelf.hideKeys(); picking(null); drop(); findViewById<View>(R.id.recent).visibility = if (i == 0) View.VISIBLE else View.GONE; bars(); library.show(i == 1) }
        tabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(t: TabLayout.Tab) = tab(t.position)
            override fun onTabUnselected(t: TabLayout.Tab) {}
            override fun onTabReselected(t: TabLayout.Tab) {}
        })
        savedInstanceState?.let { library.restore(it); shelf.restore(it, RECENT); tabs.selectTab(tabs.getTabAt(it.getInt(TAB))) }
        bars(); offerUndo()
        if (savedInstanceState == null) { onIntent(intent); if (intent.component?.className == ICON && !PlayerPrefs(this).openList) toLast() }
    }

    /** Открыли значком: сразу последняя книга, список под ней по "Назад". */
    private fun toLast() {
        val app = applicationContext
        io.execute {
            val e = PlayerService.store(app).last(); val granted = granted(app)
            if (BookRules.resumes(e) { lost(it, granted) }) runOnUiThread { if (!isFinishing && !isDestroyed) ReaderActivity.open(this, Uri.parse(e!!.uri)) }
        }
    }

    private fun granted(ctx: Context) = ctx.contentResolver.persistedUriPermissions.filter { it.isReadPermission }.map { it.uri.toString() }.toSet()
    private fun lost(uri: String, granted: Set<String>) = BookRules.lost(uri, granted) { File(it).exists() }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); onIntent(intent) }
    private fun onIntent(i: Intent) {
        if (i.getBooleanExtra(PICK, false)) { i.removeExtra(PICK); pick() }
        if (i.getBooleanExtra(LINK, false)) { i.removeExtra(LINK); linkOnly() }
    }

    override fun onSaveInstanceState(outState: Bundle) { super.onSaveInstanceState(outState); outState.putInt(TAB, tabs.selectedTabPosition); library.save(outState); shelf.save(outState, RECENT) }

    override fun onStart() {
        super.onStart(); nightWithBook(); window.bright(look)   // тему и яркость могли сменить в книге
        covers.start(); now.start(); unwatch = PlayerService.watch(::onLive); trouble.check(); shareTrouble(); load(); library.start()
        PlacesFolder.pull(this) { news -> if (!isDestroyed) { shareTrouble(); if (news) load() } }
    }
    /** Уходят с экрана или открывают книгу: отменить уже нельзя, и убранное не должно закрыть ее, если это она же. Раньше, чем откроется
     * следующий экран. */
    override fun onPause() { super.onPause(); if (!isChangingConfigurations) drop() }
    override fun onStop() { PlacesFolder.push(this); covers.stop(); library.stop(); shelf.stop(); now.stop(); unwatch?.invoke(); unwatch = null; super.onStop() }

    /** Состояние приходит на каждое слово; строки перерисовываются, только когда сменилась книга или пауза, и только ее. */
    private fun onLive(s: LiveState) {
        val old = live; live = s.uri?.let { it to s.playing }
        if (live == old) return
        rows.forEachIndexed { i, r -> if (r.book.uri == old?.first || r.book.uri == live?.first) adapter.notifyItemChanged(i) }
        library.live = live?.let { (uri, on) -> Library.file(uri)?.let { it to on } }
    }

    /** Чтецу вкладка [i] называется с числом книг. */
    private fun count(i: Int, name: Int, n: Int) {
        val say = getString(R.string.library_tab_count, getString(name), resources.getQuantityString(R.plurals.library_books, n, n))
        tabs.getTabAt(i)?.run { if (contentDescription != say) contentDescription = say }
    }

    private fun load() { stale = true; fill() }

    private fun fill() {
        val app = applicationContext; val me = ++turn; val f = shelf.filter; val o = shelf.order; val q = shelf.query; val speed = prefs.bookPerMin; val tempo = prefs.tempo; val shared = prefs.sharedTempo; val gone = kept.bin.hidden
        io.execute {
            if (me != turn) return@execute
            if (stale) {
                stale = false
                val granted = granted(app)
                val saved = PlayerService.store(app).all().filter { it.uri !in gone }
                // отмеченная дочитанной без открытия видна только в библиотеке
                val shown = saved.filter { it.openedAt > 0 }; val twins = BookRules.twins(shown, ::about)
                all = shown.map { Row(it, lost(it.uri, granted), twins[it.uri].orEmpty()) }
                val read = saved.asReversed().mapNotNull { e -> Library.file(e.uri)?.let { it to e } }.toMap()   // у одного файла две записи - верх за последней
                runOnUiThread { library.progress = read }
            }
            // мало книг - выбирать не из чего: ни кнопок, ни чужого порядка
            val bar = all.size >= FEW || f.on || q.isNotEmpty(); val order = if (bar) o else LibOrder(LibSort.OPENED)
            // серию и день добавления знает только библиотека, ее индекс читается с диска
            val known = if (bar && (q.isNotEmpty() || order.by == LibSort.SERIES || order.by == LibSort.ADDED)) Library.now(app).books.associateBy { it.file } else emptyMap()
            val by = all.associateBy { it.book.uri }; val seen = by.mapValues { BookRules.seen(BookRules.paced(it.value.book, shared), speed, tempo) }
            val read = { b: LibBook -> seen.getValue(b.id) }
            val books = all.map { r -> r.book.run { val b = Library.file(uri)?.let(known::get); LibBook("", uri, "", name(uri), b?.size ?: -1, -1, title, author, true, b?.series.orEmpty(), b?.number, b?.added ?: 0) } }
            val found = if (q.isEmpty()) books else LibRules.found(books, q)
            val list = LibRules.sorted(found.filter { f.fits(it, read(it)) }, order, read).map { by.getValue(it.id) }
            runOnUiThread { if (me == turn && !isDestroyed) { show(list, by.keys, bar, listOf(f, order, q)) } }
            if (!bar) return@execute
            val counts = LibRules.counts(found, f, read)
            runOnUiThread { if (me == turn) shelf.counts = counts }
            // по номеру из "Загрузок" формата не видно: спросить имена, показ их не ждет
            val nameless = all.filter { r -> r.book.uri.let { !r.lost && it.startsWith("content:") && it !in names && BookRules.format(name(it)).isEmpty() } }
            for (r in nameless) { if (me != turn) return@execute; names[r.book.uri] = BookFiles.name(app, Uri.parse(r.book.uri)) }
            if (nameless.any { BookRules.format(name(it.book.uri)).isNotEmpty() }) runOnUiThread { if (me == turn && !isDestroyed) fill() }
        }
    }
    /** Имя файла без запроса к его программе: последнее из пути. */
    private fun name(uri: String) = names[uri] ?: (Library.file(uri)?.substringAfter('\n') ?: Uri.parse(uri).lastPathSegment.orEmpty()).substringAfterLast('/')

    /** Формат, папка и когда открывали. Имя файла спрашивают у его программы, поэтому не на главном потоке. */
    private fun about(e: BookEntry) = listOf(BookRules.format(BookFiles.name(applicationContext, Uri.parse(e.uri))),
        Library.file(e.uri)?.let { BookRules.folder(it.substringAfter('\n')) }.orEmpty().let { if (it.isEmpty()) "" else getString(R.string.books_in_folder, it) },
        getString(R.string.books_opened, day(this, e.openedAt), DateFormat.getTimeFormat(this).format(Date(e.openedAt))))

    /** [here] - книги (uri) без фильтра и поиска, [bar] - видны ли над ним кнопки, [to] - вид, который показывают строки. */
    private fun show(list: List<Row>, here: Set<String>, bar: Boolean, to: Any) {
        total = here.size; kept.picked = kept.picked?.intersect(here)?.takeIf { total > 0 }
        val old = rows.map { it.book.uri }; val new = list.map { it.book.uri }; val was = view
        rows = list; view = to
        // те же строки меняются на месте, и фокус чтеца не прыгает
        if (new == old) adapter.notifyItemRangeChanged(0, new.size) else adapter.notifyDataSetChanged()
        count(0, R.string.library_recent, total)
        shelf.bar(bar, bar); shelf.shown(list.size, shelf.result(list.size), total > 0)
        if (was != null && was != to) shelf.scroll(0)
        shelf.moved(old, new); bars()
        // кнопка "Отменить" исчезла из-под фокуса чтеца
        if (undone.isNotEmpty()) { val at = new.indexOfFirst { it in undone }.coerceAtLeast(0); undone = emptySet(); findViewById<RecyclerView>(R.id.books).scrollToPosition(at); shelf.focus(true) { at } }
        findViewById<View>(R.id.empty).visibility = if (total == 0) View.VISIBLE else View.GONE
    }

    private fun pick() = choose { picker.launch(arrayOf("*/*")) }
    private fun choose(start: () -> Unit) { try { start() } catch (e: ActivityNotFoundException) { snack(getString(R.string.books_no_picker)) } }
    private fun snack(text: String) { snack(findViewById(R.id.root), text) }

    // --- файл мест и закладок для другого телефона ---

    private fun askSave() {
        MaterialAlertDialogBuilder(this).setMessage(R.string.books_save_ask)
            .setPositiveButton(R.string.save) { _, _ -> choose { saver.launch("ruvoice-books.json") } }
            .setNegativeButton(R.string.cancel, null).show()
    }

    /** Работа с файлом не на главном потоке; [then] - на главном, если экран еще открыт. */
    private fun <T> disk(work: () -> T, then: (T) -> Unit) = files.execute {
        val r = runCatching(work)
        runOnUiThread { if (!isDestroyed) r.fold(then) { snack(errorText(it)) } }
    }

    private fun savePlaces(uri: Uri) = disk({
        val file = BooksFile.build(applicationContext)
        contentResolver.openOutputStream(uri, "wt")?.use { it.write(file) } ?: throw UserError("файл не открылся", R.string.err_write_file)
    }) { snack(getString(R.string.books_saved)) }

    private fun readPlaces(uri: Uri) = disk({
        contentResolver.openInputStream(uri)?.use { BooksFile.read(it) } ?: throw UserError("файл не открылся", R.string.err_open_file)
    }, ::askLoad)

    private fun askLoad(f: BooksFile) {
        val pad = (20 * resources.displayMetrics.density).toInt()
        val prefs = MaterialCheckBox(this).apply { setText(R.string.books_load_prefs); isChecked = true }
        MaterialAlertDialogBuilder(this).setTitle(R.string.books_load).setMessage(getString(R.string.books_load_ask, f.books.size))
            .apply { if (f.hasPrefs) setView(FrameLayout(context).apply { setPadding(pad, 0, pad, 0); addView(prefs) }) }
            .setPositiveButton(R.string.books_load_yes) { _, _ ->
                PlayerService.merge(this, f, f.hasPrefs && prefs.isChecked) { r ->
                    if (!isDestroyed) { load(); snack(r.fold({ getString(R.string.books_loaded, it) }, { errorText(it) })) }
                }
            }
            .setNegativeButton(R.string.cancel, null).show()
    }

    // --- общая папка мест ([PlacesFolder]) ---

    /** Места в папку не попадают: строка над списком, уведомлений нет. */
    private fun shareTrouble() = trouble.show(PlacesFolder.trouble?.let(::getString), R.string.places_folder_pick) { places.show() }

    /** Буфер читается только по нажатию: система показывает человеку, кто в него заглянул. */
    private fun paste() {
        val clip = getSystemService(ClipboardManager::class.java).primaryClip
        val text = clip?.let { c -> (0 until c.itemCount).mapNotNull { c.getItemAt(it).text }.joinToString("\n") }.orEmpty()
        when (OwnText.prepare(text)) {
            null -> linkOnly()
            "" -> snack(getString(R.string.books_no_text))
            else -> ReaderActivity.paste(this, text)
        }
    }

    private fun linkOnly() { MaterialAlertDialogBuilder(this).setMessage(R.string.books_link_only).setPositiveButton(R.string.close, null).show() }

    // --- выбор нескольких ---

    private val toolbar by lazy { findViewById<MaterialToolbar>(R.id.toolbar) }
    private lateinit var several: MenuItem
    private lateinit var refresh: MenuItem

    /** Шапка и кнопки внизу: свои, пока выбирают. */
    private fun bars() {
        val n = kept.picked?.size; val on = n != null; val i = tabs.selectedTabPosition
        toolbar.title = if (n != null) getString(R.string.books_picked, n) else getString(R.string.books_title)
        if (!on) toolbar.navigationIcon = null else if (toolbar.navigationIcon == null) {
            toolbar.setNavigationIcon(R.drawable.ic_close); toolbar.setNavigationContentDescription(R.string.books_pick_end); toolbar.setNavigationOnClickListener { endPick() }
        }
        toolbar.menu.setGroupVisible(0, !on)
        if (!on) { several.isVisible = i == 0 && total > 1; refresh.isVisible = i == 1 }
        findViewById<View>(R.id.buttons).isVisible = !on
        val bar = findViewById<LinearLayout>(R.id.pickBar); bar.isVisible = on
        if (n == null) return
        findViewById<MaterialButton>(R.id.pickAll).run { isEnabled = rows.isNotEmpty(); setText(if (BookRules.allPicked(kept.picked!!, rows.map { it.book.uri })) R.string.books_pick_none else R.string.books_pick_all) }
        findViewById<MaterialButton>(R.id.pickRemove).run { isEnabled = n > 0; text = getString(R.string.books_remove_n, n) }
        bar.stackIfTight()
    }

    /** Начать выбирать; [first] - с этой книги, ее меню и открывали. */
    private fun pickMany(first: Row?) {
        shelf.hideKeys(); picking(setOfNotNull(first?.book?.uri)); land(first?.book?.uri)
        // меню закрывается, и сказанное раньше чтец перебил бы, как в [Shelf.shown]
        toolbar.postDelayed({ kept.picked?.let { toolbar.announceForAccessibility(getString(R.string.books_picked, it.size)) } }, 700)
    }
    private fun endPick() { picking(null); land(null) }
    private fun picking(to: Set<String>?) { if (kept.picked != to) { kept.picked = to; bars(); adapter.notifyItemRangeChanged(0, rows.size) } }
    /** Нажатой кнопки больше нет: фокус чтеца на строку книги [uri] или на первую видимую. */
    private fun land(uri: String?) = shelf.focus(true) {
        rows.indexOfFirst { it.book.uri == uri }.takeIf { it >= 0 } ?: (findViewById<RecyclerView>(R.id.books).layoutManager as LinearLayoutManager).findFirstVisibleItemPosition()
    }
    private fun select(to: Set<String>) { picking(to); toolbar.announceForAccessibility(getString(R.string.books_picked, to.size)) }

    // --- убрать из списка ---

    private fun askRemove(l: List<Row>) {
        val one = l.singleOrNull(); val uris = l.mapTo(LinkedHashSet()) { it.book.uri }; val unseen = uris.size - rows.count { it.book.uri in uris }
        val record = when (val s = BookRecording.state.value) { is RecordState.Running -> s.request.uri; is RecordState.Stopped -> s.request.uri; else -> null }
        MaterialAlertDialogBuilder(this)
            .setTitle(if (one != null) getString(R.string.books_remove_ask, fullTitle(one)) else resources.getQuantityString(R.plurals.books_remove_many, uris.size, uris.size))
            .setMessage(listOfNotNull(if (unseen > 0) getString(R.string.books_remove_unseen, unseen) else null, loses(l.map { it.book }),
                if (record in uris) getString(R.string.books_remove_record) else null).joinToString(" "))
            .setPositiveButton(R.string.books_remove) { _, _ -> remove(uris) }
            .setNegativeButton(R.string.cancel, null).show()
    }

    private var undoBar: Snackbar? = null
    /** Книги, которые только что вернули: на первую встанет фокус чтеца. */
    private var undone = emptySet<String>()

    /** Со списка книги пропадают сразу, открытая закрывается, а убирает их [drop], когда плашка с "Отменить" уйдет ([BookBin]). */
    private fun remove(uris: Set<String>) {
        drop(); kept.bin.put(uris)
        PlayerService.close(uris.map(Uri::parse))
        picking(null)
        // фокус чтеца - на соседнюю с первой из убранных ([Shelf.moved]), а все они не видны из-за фильтра - на первую видимую
        shelf.acted = rows.firstOrNull { it.book.uri in uris }?.book?.uri; if (shelf.acted == null) land(null)
        load(); offerUndo()
    }

    private fun offerUndo() {
        val uris = kept.bin.waiting; if (uris.isEmpty()) return
        undoBar = snack(findViewById(R.id.root), getString(R.string.books_removed, uris.size), UNDO_MS) {
            setTextMaxLines(4); setAnchorView(R.id.buttons)
            setAction(R.string.undo) { undone = kept.bin.waiting; kept.bin.undo(); load() }
            addCallback(object : Snackbar.Callback() { override fun onDismissed(s: Snackbar?, e: Int) { if (kept.bin.waiting === uris && !isDestroyed && !isChangingConfigurations) drop() } })
            patient()
        }
    }

    /** Отменить больше нельзя: убрать насовсем. */
    private fun drop() {
        val uris = kept.bin.take(); if (uris.isEmpty()) return
        undoBar?.dismiss(); undoBar = null
        PlayerService.remove(this, uris.map(Uri::parse)) { r ->
            kept.bin.done(uris)
            if (r.isFailure && !isDestroyed) { load(); snack(getString(R.string.books_remove_failed)) }
        }
    }

    /** Что пропадет вместе с записями [l] и что останется; чего нет, того не называет. */
    private fun loses(l: List<BookEntry>): String {
        fun count(id: Int, n: Int) = if (n == 0) null else resources.getQuantityString(id, n, n)
        fun some(n: Int, one: Int, more: Int) = if (n == 0) null else getString(if (n == 1) one else more)
        val own = l.count { OwnText.mine(it.uri) }
        val list = listOfNotNull(some(l.count { it.position > 0 || it.view > 0 }, R.string.books_lose_place, R.string.books_lose_places),
            count(R.plurals.books_lose_marks, l.sumOf { it.bookmarks.size }), count(R.plurals.books_lose_edits, l.sumOf { it.edits.size }), some(own, R.string.books_lose_text, R.string.books_lose_texts))
        return listOfNotNull(if (list.isEmpty()) null else getString(R.string.books_lose, list.joinToString(getString(R.string.list_comma))),
            some(l.size - own, R.string.books_remove_text, R.string.books_remove_texts)).joinToString(" ")
    }

    /** Что можно сделать с книгой, кроме как открыть и убрать: [e] - ее запись, [b] - файл в библиотеке, [lost] - файла не достать.
     * Дошедшую до конца отмечать не нужно, а "играть" прочла бы одну последнюю фразу. */
    private fun acts(e: BookEntry?, b: LibBook? = null, lost: Boolean = false): List<Pair<Int, () -> Unit>> {
        val app = applicationContext; val store = PlayerService.store(app)
        val uri = e?.uri ?: Library.uri(b ?: return emptyList()).toString()
        fun change(said: Int, work: () -> Unit) = said to { disk(work) { load(); snack(getString(if (said == R.string.books_mark) R.string.books_marked else R.string.books_unmarked)) } }
        val sounds = live?.let { (open, on) -> on && (open == uri || b != null && Library.file(open) == b.file) } == true
        return listOfNotNull(
            if (lost || sounds || e != null && BookRules.finished(e)) null
                else (if (e != null && e.position > 0) R.string.books_aloud_on else R.string.books_aloud) to { ReaderActivity.aloud(this, Uri.parse(uri)) },
            if (e == null || !BookRules.finished(e)) change(R.string.books_mark) {
                // файл читается до замка списка: пока он читается, книгу могли и открыть
                val fresh = if (b == null || store.get(uri) != null) null else BookEntry(uri, b.label, b.author, 0, 0, emptyList(), null, false, emptyList(), content = BookFiles.content(app, Uri.parse(uri)))
                var gone = emptyList<String>()
                store.edit { l -> PlayerRules.marked(l, uri, fresh, System.currentTimeMillis(), PlayerService.openUri).also { n -> gone = l.map { it.uri } - n.mapTo(HashSet()) { it.uri } } }
                gone.forEach { BookFiles.delete(app, Uri.parse(it)) }
            } else if (!BookRules.atEnd(e)) change(R.string.books_unmark) {
                store.update(uri) { it.copy(finishedAt = 0, unfinishedAt = maxOf(System.currentTimeMillis(), it.finishedAt)) }
            } else null,
            if (e != null && e.position > 0) R.string.books_restart to {
                PlayerService.restart(app, Uri.parse(uri)) { r -> if (!isDestroyed) { load(); snack(r.fold({ getString(R.string.books_restarted) }, { errorText(it) })) } }
            } else null,
            if (lost) null else R.string.book_about to { about(uri, if (e != null) title(e) else b!!.label, (e?.author ?: b?.author).orEmpty()) },
            if (pins && !lost) R.string.books_pin to { pin(uri, if (e != null) title(e) else b!!.label, if (b != null) Covers.of(b) else Covers.of(uri)) } else null)
    }

    private fun about(uri: String, title: String, author: String) {
        disk({ AboutDialog.read(this, uri) }) { h ->
            AboutDialog.show(this, h, title, author, { t -> disk({ AboutDialog.keep(applicationContext, uri, title, author, t) }) { about(uri, title, author) } }) { ReaderActivity.open(this, Uri.parse(uri)) }
        }
    }

    /** Лаунчер ставит ярлыки по просьбе программы (Android 8+). */
    private val pins by lazy { ShortcutManagerCompat.isRequestPinShortcutSupported(this) }

    /** Ярлык книги [uri] на главный экран: согласие спрашивает сам лаунчер. */
    private fun pin(uri: String, title: String, cover: Covers.Book?) = covers.icon(cover, (108 * resources.displayMetrics.density).toInt()) { pic ->
        val s = ShortcutInfoCompat.Builder(this, uri).setShortLabel(title).setActivity(ComponentName(this, ICON)).setIntent(ReaderActivity.pinned(this, Uri.parse(uri)))
            .setIcon(if (pic != null) IconCompat.createWithAdaptiveBitmap(pic) else IconCompat.createWithResource(this, R.mipmap.ic_books)).build()
        // пока обложка читалась, с экрана могли уйти: лаунчер просит только у видимого
        val asked = try { ShortcutManagerCompat.requestPinShortcut(this, s, null) } catch (e: IllegalStateException) { false }
        if (!asked && !isDestroyed) snack(getString(R.string.books_pin_failed))
    }

    private fun acts(r: Row) = acts(r.book, lost = r.lost).map { (name, run) -> name to { shelf.acted = r.book.uri; run() } }

    private fun title(e: BookEntry) = e.title.ifBlank { getString(R.string.player_no_title) }
    private fun fullTitle(r: Row) = title(r.book) + if (r.twin.isEmpty()) "" else " (${r.twin})"

    private fun meta(r: Row): String {
        val e = r.book
        if (r.lost) return getString(R.string.books_reopen)
        val read = state(this, BookRules.state(BookRules.paced(e, prefs.sharedTempo), prefs.bookPerMin)) ?: BookRules.percent(e)?.let { getString(R.string.books_percent, it) }
        return listOfNotNull(live?.takeIf { it.first == e.uri }?.let { sound(this, it.second) }, read, day(this, e.openedAt)).joinToString(" · ")
    }

    private inner class Adapter : RecyclerView.Adapter<Adapter.VH>() {
        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val book: View = v.findViewById(R.id.book)
            val cover: TextView = v.findViewById(R.id.cover)
            val title: TextView = v.findViewById(R.id.title)
            val pic = covers.Slot(cover, title, 2)
            val author: TextView = v.findViewById(R.id.author)
            val meta: TextView = v.findViewById(R.id.meta)
            val more: View = v.findViewById(R.id.more)
            val picked: MaterialCheckBox = v.findViewById(R.id.picked)
            /** Новый текст той же высоты, что прежний, высоту не пересчитывает, а ширина от "⋮" сменилась: View взял бы высоту, запомненную
             * для этой ширины при прошлом тексте, и вторая строка пропала бы. */
            fun remeasure() { for (t in listOf(title, author, meta)) t.requestLayout() }
        }
        override fun getItemCount() = rows.size
        override fun onCreateViewHolder(parent: ViewGroup, type: Int) = VH(LayoutInflater.from(parent.context).inflate(R.layout.item_book, parent, false))
        override fun onBindViewHolder(h: VH, i: Int) {
            val r = rows[i]; val name = title(r.book)
            h.cover.text = name.firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: ""
            h.pic.put(if (r.lost) null else Covers.of(r.book.uri))
            h.title.text = name
            h.author.text = listOf(r.book.author, r.twin).filter { it.isNotBlank() }.joinToString(" · "); h.author.visibility = if (h.author.text.isEmpty()) View.GONE else View.VISIBLE
            h.meta.text = meta(r)
            h.book.clearActions()
            val picked = kept.picked; val on = picked != null && r.book.uri in picked
            h.more.isVisible = picked == null; h.picked.isVisible = picked != null; h.picked.isChecked = on
            h.remeasure()
            h.book.say(if (picked == null) null else getString(if (on) R.string.books_pick_on else R.string.books_pick_off))
            if (picked != null) {
                h.book.setOnClickListener { kept.picked?.let { select(BookRules.pick(it, r.book.uri)) } }
                h.book.clickLabel(getString(if (on) R.string.books_unpick else R.string.library_choose))
                h.book.setOnLongClickListener(null); h.book.isLongClickable = false
                return
            }
            h.book.setOnClickListener { if (r.lost) pick() else ReaderActivity.open(this@BooksActivity, Uri.parse(r.book.uri)) }
            h.book.clickLabel(getString(if (r.lost) R.string.books_pick_again else R.string.books_open_this))
            h.book.setOnLongClickListener { menu(h.more, r); true }
            for ((name, run) in acts(r)) h.book.action(getString(name), run)
            h.book.action(getString(R.string.books_remove)) { askRemove(listOf(r)) }
            if (total > 1) h.book.action(getString(R.string.books_pick_many)) { pickMany(r) }
            h.more.contentDescription = getString(R.string.books_more, fullTitle(r)); h.more.tip()
            h.more.setOnClickListener { menu(h.more, r) }
        }
    }

    private fun menu(anchor: View, r: Row) = PopupMenu(this, anchor).run {
        if (r.lost) menu.add(R.string.books_pick_again).setOnMenuItemClickListener { pick(); true }
        for ((name, run) in acts(r)) menu.add(name).setOnMenuItemClickListener { run(); true }
        menu.add(R.string.books_remove).setOnMenuItemClickListener { askRemove(listOf(r)); true }
        if (total > 1) menu.add(R.string.books_pick_many).setOnMenuItemClickListener { pickMany(r); true }
        show()
    }

    companion object {
        private const val PICK = "pick"
        private const val LINK = "link"
        private const val TAB = "tab"
        private const val RECENT = "recent"
        /** С какого числа последних книг над ними есть поиск и кнопки. */
        @VisibleForTesting internal const val FEW = 6
        /** Сколько видна плашка с "Отменить"; с чтецом дольше ([patient]). */
        private const val UNDO_MS = 10_000
        /** Имена файлов, за которыми пришлось сходить к их программам, по uri; только для потока [io]. */
        private val names = HashMap<String, String>()
        private val io = Executors.newSingleThreadExecutor { Thread(it, "books-list") }
        /** Чтение книги целиком и файл мест, он бывает в облаке: списки этого не ждут. */
        private val files = Executors.newSingleThreadExecutor { Thread(it, "books-files") }

        /** День словами: сегодня, вчера или дата. */
        fun day(ctx: Context, at: Long): String = when (BookRules.day(at, System.currentTimeMillis())) {
            BookRules.Day.TODAY -> ctx.getString(R.string.books_today)
            BookRules.Day.YESTERDAY -> ctx.getString(R.string.books_yesterday)
            BookRules.Day.EARLIER -> DateFormat.format(DateFormat.getBestDateTimePattern(ctx.uiLocale, "d MMM yyyy"), Date(at)).toString()
        }

        /** Что с книгой, открытой в плеере. */
        fun sound(ctx: Context, on: Boolean): String = ctx.getString(if (on) R.string.books_sounds else R.string.books_paused)

        /** "дочитана", "43 %, осталось 5 ч 20 мин"; null - не начата или сказать нечего. */
        fun state(ctx: Context, s: LibState): String? = if (s.stage == LibStage.FINISHED) ctx.getString(R.string.books_finished)
            else s.percent?.let { if (s.left > 0) ctx.getString(R.string.books_percent_left, it, ctx.hours(s.left)) else ctx.getString(R.string.books_percent, it) }

        /** Кнопка "Книги" в настройках движка. Их открывают и из настроек книги, тогда они сами лежат в задаче книг: значок показал
         * бы то, что уже на экране, поэтому там - список книг вместо всего, что под ним. */
        fun fromSettings(a: SettingsActivity): Intent {
            val base = a.getSystemService(ActivityManager::class.java).appTasks.firstNotNullOfOrNull { t ->
                runCatching { t.taskInfo }.getOrNull()?.takeIf { @Suppress("DEPRECATION") it.id == a.taskId }?.baseIntent?.component?.className }
            return if (base == null || base == SettingsActivity::class.java.name) launcher(a)
                else Intent(a, BooksActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        }

        private const val ICON = "ru.kost.ruvoice.Books"

        /** То же, что значок "RuVoice Книги": плеер в своей задаче, открытая книга остается на экране. */
        private fun launcher(ctx: Context): Intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            .setClassName(ctx, ICON).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)

        /** Список книг; [pick] - сразу выбрать файл, [link] - сказать, что вместо текста пришла ссылка. */
        fun open(ctx: Context, pick: Boolean = false, link: Boolean = false) =
            ctx.startActivity(Intent(ctx, BooksActivity::class.java).putExtra(PICK, pick).putExtra(LINK, link).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
    }
}

/** Системный выбор папки. [local] - только память телефона и карта. */
internal class PickFolder(private val local: Boolean = false) : ActivityResultContracts.OpenDocumentTree() {
    override fun createIntent(context: Context, input: Uri?) = super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, local)
        .putExtra("android.content.extra.SHOW_ADVANCED", true)   // Android 6-9: иначе памяти телефона в окне не видно
}

/** Системный выбор файла для записи, сначала - папка прошлой. С Android 8; где папки уже нет, окно открывается как обычно. */
internal class PickRecord : ActivityResultContracts.CreateDocument("audio/mp4") {
    override fun createIntent(context: Context, input: String) = super.createIntent(context, input)
        .apply { if (Build.VERSION.SDK_INT >= 26) App.recordPlace(context)?.let { putExtra(DocumentsContract.EXTRA_INITIAL_URI, it) } }
}
