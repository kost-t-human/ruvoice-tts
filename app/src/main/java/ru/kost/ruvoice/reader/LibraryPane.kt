package ru.kost.ruvoice.reader

import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.SpannableString
import android.text.TextUtils
import android.text.style.StyleSpan
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.PopupMenu
import androidx.core.view.ViewCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import ru.kost.ruvoice.R
import ru.kost.ruvoice.UiLook
import ru.kost.ruvoice.tip
import ru.kost.ruvoice.action
import ru.kost.ruvoice.asHeading
import ru.kost.ruvoice.clearActions
import ru.kost.ruvoice.clickLabel
import ru.kost.ruvoice.library.LibBook
import ru.kost.ruvoice.library.LibBy
import ru.kost.ruvoice.library.LibFilter
import ru.kost.ruvoice.library.LibFolder
import ru.kost.ruvoice.library.LibOrder
import ru.kost.ruvoice.library.LibPlace
import ru.kost.ruvoice.library.LibRow
import ru.kost.ruvoice.library.LibRules
import ru.kost.ruvoice.library.LibSeen
import ru.kost.ruvoice.library.Library
import ru.kost.ruvoice.library.LibraryService
import ru.kost.ruvoice.player.BookEntry
import ru.kost.ruvoice.player.PlayerPrefs
import ru.kost.ruvoice.snack
import ru.kost.ruvoice.uiLocale
import java.util.concurrent.Executor

/** Вкладка "Библиотека" списка книг. Строки готовит [io]: на тысячах книг это не для главного потока. [pick] открывает системное
 * окно выбора папки, [acts] говорит, что можно сделать с книгой, [count] получает, сколько книг в библиотеке. */
class LibraryPane(private val a: AppCompatActivity, private val io: Executor, private val covers: Covers, private val pick: () -> Unit,
                  private val acts: (LibBook, BookEntry?) -> List<Pair<Int, () -> Unit>>, private val count: (Int) -> Unit) : Library.Watcher {
    /** Одно и то же место, поиск, фильтр и порядок. */
    private data class Shown(val place: LibPlace, val query: String, val filter: LibFilter, val sort: LibOrder, val lines: Int)
    private val root: ViewGroup = a.findViewById(R.id.library)
    private val where: TextView = root.findViewById(R.id.libraryWhere)
    private val list: RecyclerView = root.findViewById(R.id.libraryRows)
    private val empty: View = root.findViewById(R.id.libraryEmpty)
    private val adapter = Adapter()
    private val back = object : OnBackPressedCallback(false) { override fun handleOnBackPressed() = up() }

    private val prefs = PlayerPrefs(a)
    private val shelf = Shelf(a, root, list, root.findViewById(R.id.libraryStatus), prefs::libraryFilter, prefs::librarySort, folders = true) { fill() }
    private var place = LibPlace("", by = prefs.libraryBy)
    private var rows = emptyList<LibRow>()
    /** Что показывают [rows]: тот же вид обновляется на месте, другой рисуется заново. */
    private var view: Shown? = null
    /** Номер просьбы: строки по прежней не показываются. */
    @Volatile private var turn = 0
    private var unwatch: (() -> Unit)? = null
    /** Человек просил обновить и ждет ответа: без просьбы строка "идет поиск" только дергала бы список. */
    private var waiting = false
    /** Вошли в другую папку: ее назвать и поставить фокус чтеца. Гаснет, только когда строки показаны: просьбу перебивает каждая
     * новость от [Library]. */
    private var enter = false
    /** Вошли не по касанию, а потому что обход закончился: фокус чтеца не отбирать, если человек уже в списке или в поиске. */
    private var gently = false
    /** Строка папки, из которой вышли: список и фокус вернутся на нее. */
    private var left: String? = null
    /** Папку только что выбрали: когда книги найдутся, фокус чтеца на первую строку, нажатой кнопки уже нет. */
    private var landing = false
    /** Строки можно переставить: на экран вернулись или попросили обновить. Иначе [LibRules.calm]. */
    private var sort = false

    /** Записи открытых и отмеченных книг, по [LibBook.file]; список последних книг читает экран. */
    var progress: Map<String, BookEntry> = emptyMap()
        set(v) { if (v != field) { field = v; if (visible) fill() } }
    /** Книга, открытая в плеере ([LibBook.file]), и звучит ли она. */
    var live: Pair<String, Boolean>? = null
        set(v) {
            val old = field; field = v
            if (v != old) rows.forEachIndexed { i, r -> r.book?.file?.let { if (it == old?.first || it == v?.first) adapter.notifyItemChanged(i) } }
        }
    val visible get() = root.visibility == View.VISIBLE

    init {
        list.layoutManager = LinearLayoutManager(a); list.adapter = adapter
        adapter.stateRestorationPolicy = RecyclerView.Adapter.StateRestorationPolicy.PREVENT_WHEN_EMPTY   // поворот: строки приходят позже экрана
        list.itemAnimator = null   // строка меняется на месте, и фокус чтеца остается на ней
        where.asHeading()
        root.findViewById<View>(R.id.libraryUp).setOnClickListener { up() }
        root.findViewById<View>(R.id.libraryPick).setOnClickListener { pick() }
        a.onBackPressedDispatcher.addCallback(a, back)
        val bys = a.resources.getStringArray(R.array.library_bys)
        shelf.tool(R.id.libraryBy, R.string.library_by, { bys[place.by.ordinal] }) { LibBy.entries.map { by -> Shelf.Item(bys[by.ordinal], by == place.by) { prefs.libraryBy = by; place = LibPlace("", by = by) } } }
    }

    fun save(b: Bundle) { b.putString(TREE, place.tree); b.putString(DIR, place.dir); b.putInt(BY, place.by.ordinal); shelf.save(b, TAB) }
    fun restore(b: Bundle) { place = LibPlace(b.getString(TREE).orEmpty(), b.getString(DIR).orEmpty(), LibBy.entries[b.getInt(BY)]); shelf.restore(b, TAB) }

    fun start() { sort = true; unwatch = Library.watch(this); if (visible) Library.refresh(a) else Library.load(a) }
    /** Обход и чтение названий идут дальше: тысячи книг за одно открытие экрана не прочесть. */
    fun stop() { unwatch?.invoke(); unwatch = null; shelf.stop() }

    fun show(on: Boolean) {
        if (on == visible) return
        root.visibility = if (on) View.VISIBLE else View.GONE
        if (on) { if (unwatch != null) Library.refresh(a); fill() } else { back.isEnabled = false; shelf.hideKeys() }
    }

    fun refresh() { waiting = true; sort = true; Library.refresh(a, byUser = true); fill() }

    fun added(uri: Uri) = Library.add(a, uri) { r ->
        if (a.isDestroyed) return@add
        r.fold({ holder ->
            if (holder != null) say(a.getString(R.string.library_inside, holder)) else { waiting = true; landing = true; shelf.clearQuery(); shelf.hideKeys(); place = LibPlace("", by = place.by) }
        }) { say(a.getString(R.string.library_no_right)) }
        fill()
    }
    private fun say(text: String) = snack(root, text)

    override fun onIndex() { if (Library.loaded) count(Library.index.books.size); if (visible) fill() }

    override fun onProgress() {
        if (Library.progress != null) LibraryService.hold(a)
        if (visible && view != null) status(place)
    }

    override fun onScanned(news: Boolean) {
        waiting = false
        if (!visible) return
        val lost = Library.index.folders.filter { it.lost }
        if (news && Library.index.folders.isNotEmpty()) root.announceForAccessibility(listOfNotNull(a.getString(R.string.library_done, books(Library.index.books.size)),
            if (lost.isEmpty()) null else a.getString(R.string.library_done_lost, lost.joinToString(", ") { it.name })).joinToString(". "))
        if (landing && news) { landing = false; gently = !enter; enter = true }
        fill()
    }

    private fun up() {
        if (shelf.query.isNotEmpty()) { shelf.clearQuery(); return }
        val from = Library.index.settle(place); val to = Library.index.up(from) ?: return
        go(to, if (from.dir.isEmpty()) from.tree else (if (from.by == LibBy.FOLDERS) from.dir.substringAfterLast('/') else from.dir) + "/")
    }

    private fun go(p: LibPlace, from: String? = null) { place = p; enter = true; gently = false; left = from; shelf.hideKeys(); fill() }

    private fun fill() {
        if (!Library.loaded) return   // иначе сохраненное место ушло бы наверх пустой библиотеки
        val me = ++turn; val order = sort; val i = Library.index; val q = shelf.query; val old = rows; val shown = view; val done = progress; val at = place
        val only = shelf.filter; val by = shelf.order; val speed = prefs.bookPerMin; val tempo = prefs.tempo; val shared = prefs.sharedTempo; val lines = prefs.aboutLines
        io.execute {
            if (me != turn) return@execute
            val seen = done.mapValues { BookRules.seen(BookRules.paced(it.value, shared), speed, tempo) }; val unseen = LibSeen()
            val read = { b: LibBook -> seen[b.file] ?: unseen }
            // где стоят, решает вся библиотека: фильтр ничего не нашел - из папки не выносит
            val p = i.settle(at); val to = Shown(p, q, only, by, lines); val name = i.name(p)
            val some = i.only(only, read)
            val words = HashMap<String, Set<String>>(); val about = { w: String -> words.getOrPut(w) { Library.about(a).with(w) } }
            val found = LibRules.words(q); val parts = if (lines == 0 && found.isEmpty()) emptyMap() else Library.about(a).parts(found, 80 * (if (lines == 0) FOUND else lines), all = lines > 0)
            val want = (if (q.isEmpty()) some.rows(p, read, by) else some.search(q, read, by, about)).let { l -> if (parts.isEmpty()) l else l.map { r ->
                r.book?.let { parts[it.file] }?.let { (s, mid) -> LibRules.excerpt(s, mid, found) }?.let { (s, m) -> r.copy(about = s, marks = m) } ?: r
            } }
            val same = shown == to
            val new = if (same && !order) LibRules.calm(old, want) { it.key } else want
            // DiffUtil квадратичен по числу перемен: тысячи строк, которые переставились или появились разом, рисуются заново
            val diff = if (same && new.size + old.size < 1000 || same && few(old, new)) DiffUtil.calculateDiff(Diff(old, new), false) else null
            root.post {
                if (me != turn || a.isDestroyed) return@post
                rows = new; view = to; place = p; sort = false; Library.near = p
                if (diff != null) diff.dispatchUpdatesTo(adapter) else adapter.notifyDataSetChanged()
                val key = left; val line = rows.indexOfFirst { it.key == key }.coerceAtLeast(0)
                if (!same && shown != null) shelf.scroll(line)
                around(p, q, name, enter || shelf.chosen != null)
                if (enter) rows.getOrNull(line)?.key.let { k -> shelf.focus(gently, idle = gently) { rows.indexOfFirst { it.key == k } } }
                if (shelf.acted != null) shelf.moved(old.map { it.key }, rows.map { it.key })
                enter = false; left = null
            }
            // числа для меню - после строк, показ их не ждет
            val counts = LibRules.counts(i.within(p, q, about), only, read)
            root.post { if (me == turn) shelf.counts = counts }
        }
    }

    /** Все вокруг списка: где стоим ([name] - имя места: ищется по всем книгам, не на главном потоке), что происходит, почему пусто. */
    private fun around(p: LibPlace, q: String, name: String, enter: Boolean) {
        val i = Library.index; val none = i.folders.isEmpty(); val inside = q.isEmpty() && i.up(p) != null
        shelf.bar(search = !none, tools = i.books.isNotEmpty())
        root.findViewById<View>(R.id.libraryPath).visibility = if (inside) View.VISIBLE else View.GONE
        where.text = name
        root.findViewById<View>(R.id.libraryUp).run { contentDescription = a.getString(if (p.by == LibBy.FOLDERS) R.string.library_up else R.string.library_up_stack, name); tip() }
        if (enter) ViewCompat.setAccessibilityPaneTitle(list, name.ifEmpty { a.getString(R.string.library_tab) })   // чтец назовет, куда вошли
        back.isEnabled = visible && (q.isNotEmpty() || inside)
        status(p)
        val bare = Library.loaded && rows.isEmpty() && q.isEmpty() && !Library.scanning && (!shelf.filter.on || i.books.isEmpty())
        empty.visibility = if (bare) View.VISIBLE else View.GONE
        root.findViewById<TextView>(R.id.libraryEmptyText).text = if (!none) a.getString(R.string.library_none)
            else a.getString(R.string.library_empty) + if (Build.VERSION.SDK_INT >= 30) "\n\n" + a.getString(R.string.library_empty_11) else ""
        root.findViewById<MaterialButton>(R.id.libraryPick).setText(if (none) R.string.library_pick else R.string.library_add)
    }

    /** Строка над списком. */
    private fun status(p: LibPlace) {
        val i = Library.index; val only = shelf.filter.on; val none = i.folders.isEmpty(); val q = shelf.query; val now = Library.progress
        var bad = false; var line = false
        val say = when {
            q.isNotEmpty() -> shelf.result(rows.size)
            Library.scanning && now != null -> now.text(a).also { line = true }
            Library.scanning && (waiting || i.books.isEmpty()) && !none -> a.getString(R.string.library_scanning)
            i.folders.any { it.tree == p.tree && it.lost } -> a.getString(R.string.library_lost)
            only && i.books.isNotEmpty() -> shelf.result(total())
            Library.full -> a.getString(R.string.library_full, books(i.books.size))
            Library.failed.isNotEmpty() && !none -> Library.failed.size.let { n -> a.resources.getQuantityString(R.plurals.library_failed, n, n) }.also { bad = true }
            now != null -> now.text(a)
            else -> ""
        }
        root.findViewById<TextView>(R.id.libraryStatus).run {
            // имена папок разной длины: список не должен прыгать, число книг впереди
            maxLines = if (line) 1 else Int.MAX_VALUE; ellipsize = if (line) TextUtils.TruncateAt.END else null
            minHeight = if (bad) (48 * resources.displayMetrics.density).toInt() else 0
            setOnClickListener(if (bad) View.OnClickListener { failed() } else null); isClickable = bad; isFocusable = bad
        }
        shelf.shown(total(), say, i.books.isNotEmpty())
    }

    /** Одни и те же строки или почти: перестановок нет, новых и пропавших немного. */
    private fun few(old: List<LibRow>, new: List<LibRow>): Boolean {
        val had = old.mapTo(HashSet()) { it.key }; val has = new.mapTo(HashSet()) { it.key }
        return had.count { it !in has } + has.count { it !in had } < 200 && old.filter { it.key in has }.map { it.key } == new.filter { it.key in had }.map { it.key }
    }

    private fun books(n: Int) = shelf.books(n)
    /** Сколько книг в строках вместе с теми, что внутри папок. */
    private fun total() = rows.sumOf { if (it.folder != null) it.count else 1 }

    /** Что можно сделать с книгой строки [r]: одно и то же в меню и в действиях чтеца. */
    private fun acts(r: LibRow) = r.book?.let { b -> acts(b, progress[b.file]).map { (name, run) -> name to { shelf.acted = r.key; run() } } }.orEmpty()
    private fun menu(anchor: View, r: LibRow) = PopupMenu(UiLook.menu(a), anchor).run {
        for ((name, run) in acts(r)) menu.add(name).setOnMenuItemClickListener { run(); true }
        show()
    }

    // --- папки библиотеки ---

    var dialog: AlertDialog? = null; private set

    fun folders() {
        val i = Library.index; val n = i.books.groupingBy { it.tree }.eachCount()
        val d = MaterialAlertDialogBuilder(a).setTitle(R.string.library_folders)
            .setPositiveButton(R.string.library_add) { _, _ -> pick() }.setNegativeButton(R.string.close, null)
        if (i.folders.isEmpty()) d.setMessage(R.string.library_empty) else d.setView(ScrollView(a).apply { addView(LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            for (f in i.folders) addView(LayoutInflater.from(a).inflate(R.layout.item_library_folder, this, false).apply {
                // путь отличит одноименные папки; его начало "primary:" человеку ни к чему
                findViewById<TextView>(R.id.title).text = listOfNotNull(f.name, f.id.substringAfter(':').takeIf { it != f.name && '/' in it }, books(n[f.tree] ?: 0), if (f.lost) a.getString(R.string.library_lost_row) else null).joinToString(", ")
                findViewById<View>(R.id.action).run { contentDescription = a.getString(R.string.library_remove_name, f.name); setOnClickListener { dialog?.dismiss(); askRemove(f) } }
            })
        }) })
        dialog = d.show()
    }

    /** Какие папки не прочлись и что с этим делать. */
    private fun failed() {
        dialog = MaterialAlertDialogBuilder(a).setTitle(R.string.library_failed_title).setMessage(a.getString(R.string.library_failed_text) + "\n\n" + Library.failed.take(100).joinToString("\n"))
            .setPositiveButton(R.string.library_refresh) { _, _ -> refresh() }.setNegativeButton(R.string.close, null).show()
    }

    private fun askRemove(f: LibFolder) {
        dialog = MaterialAlertDialogBuilder(a).setTitle(a.getString(R.string.library_remove_ask, f.name)).setMessage(R.string.library_remove_text)
            .setPositiveButton(R.string.library_remove) { _, _ -> Library.remove(a, f.tree) }.setNegativeButton(R.string.cancel, null).show()
    }

    private class Diff(val old: List<LibRow>, val new: List<LibRow>) : DiffUtil.Callback() {
        override fun getOldListSize() = old.size
        override fun getNewListSize() = new.size
        override fun areItemsTheSame(o: Int, n: Int) = old[o].key == new[n].key
        override fun areContentsTheSame(o: Int, n: Int) = old[o] == new[n]
    }

    private inner class Adapter : RecyclerView.Adapter<Adapter.VH>() {
        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val row: View = v.findViewById(R.id.book)
            val cover: TextView = v.findViewById(R.id.cover)
            val title: TextView = v.findViewById(R.id.title)
            val pic = covers.Slot(cover, title, 4)   // имена файлов длинные, а отличаются концом
            val author: TextView = v.findViewById(R.id.author)
            val meta: TextView = v.findViewById(R.id.meta)
            val about: TextView = v.findViewById(R.id.about)
            val more: View = v.findViewById(R.id.more)
            fun remeasure() { for (t in listOf(title, author, meta, about)) t.requestLayout() }   // см. BooksActivity
        }
        override fun getItemCount() = rows.size
        override fun onCreateViewHolder(parent: ViewGroup, type: Int) = VH(LayoutInflater.from(parent.context).inflate(R.layout.item_book, parent, false))
        override fun onBindViewHolder(h: VH, i: Int) {
            val r = rows[i]; val dir = r.folder; val b = r.book
            h.cover.setBackgroundResource(if (dir != null) R.drawable.bg_folder else R.drawable.bg_cover)
            h.cover.text = if (dir != null) "" else r.title.firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: ""
            h.pic.put(b?.let(Covers::of))
            h.title.text = r.title
            h.author.text = r.author; h.author.visibility = if (r.author.isBlank()) View.GONE else View.VISIBLE
            val meta = if (dir != null) listOfNotNull(a.getString(when (dir.by) { LibBy.FOLDERS -> R.string.library_folder; LibBy.SERIES -> R.string.library_series; else -> R.string.library_author }),
                books(r.count), if (r.lost) a.getString(R.string.library_lost_row) else null)
                else listOfNotNull(b?.series?.ifEmpty { null }?.let { s -> b.number?.let { a.getString(R.string.library_in_series, s, LibRules.number(it, a.uiLocale)) } ?: s }, if (r.byAbout) a.getString(R.string.library_by_about) else null,
                    live?.takeIf { it.first == b?.file }?.let { BooksActivity.sound(a, it.second) }, BooksActivity.state(a, r.state), r.where.ifEmpty { null })
            h.meta.text = meta.joinToString(" · "); h.meta.visibility = if (meta.isEmpty()) View.GONE else View.VISIBLE
            h.about.visibility = if (r.about.isEmpty()) View.GONE else View.VISIBLE; h.about.maxLines = view?.lines?.takeIf { it > 0 } ?: FOUND
            h.about.text = if (r.marks.isEmpty()) r.about else SpannableString(r.about).apply { for (m in r.marks) setSpan(StyleSpan(Typeface.BOLD), m.first, m.last + 1, 0) }
            h.row.setOnClickListener { if (dir != null) go(dir) else if (b != null) ReaderActivity.open(a, Library.uri(b)) }
            h.row.clickLabel(a.getString(if (dir == null) R.string.books_open_this else if (dir.by == LibBy.FOLDERS) R.string.library_open_folder else R.string.library_open_stack))
            h.row.clearActions(); for ((name, run) in acts(r)) h.row.action(a.getString(name), run)
            h.row.setOnLongClickListener(if (b == null) null else View.OnLongClickListener { menu(h.more, r); true }); h.row.isLongClickable = b != null
            h.more.visibility = if (b == null) View.GONE else View.VISIBLE
            h.remeasure()
            h.more.contentDescription = a.getString(R.string.books_more, r.title); h.more.tip()
            h.more.setOnClickListener { menu(h.more, r) }
        }
    }

    private companion object { const val TREE = "libraryTree"; const val DIR = "libraryDir"; const val BY = "libraryBy"; const val TAB = "library"
        /** Строк описания вокруг найденного слова, когда в списке описаний не просили. */
        const val FOUND = 3 }
}
