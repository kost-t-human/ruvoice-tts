package ru.kost.ruvoice.reader

import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.PopupMenu
import androidx.core.view.ViewCompat
import androidx.core.view.descendants
import androidx.core.widget.doAfterTextChanged
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.AppBarLayout
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import ru.kost.ruvoice.R
import ru.kost.ruvoice.action
import ru.kost.ruvoice.asHeading
import ru.kost.ruvoice.clearActions
import ru.kost.ruvoice.clickLabel
import ru.kost.ruvoice.library.LibBook
import ru.kost.ruvoice.library.LibBy
import ru.kost.ruvoice.library.LibFolder
import ru.kost.ruvoice.library.LibIndex
import ru.kost.ruvoice.library.LibPlace
import ru.kost.ruvoice.library.LibRow
import ru.kost.ruvoice.library.LibRules
import ru.kost.ruvoice.library.LibSort
import ru.kost.ruvoice.library.LibStage
import ru.kost.ruvoice.library.LibState
import ru.kost.ruvoice.library.Library
import ru.kost.ruvoice.player.BookEntry
import ru.kost.ruvoice.player.PlayerPrefs
import ru.kost.ruvoice.snack
import ru.kost.ruvoice.uiLocale
import java.util.concurrent.Executor

/** Вкладка "Библиотека" списка книг. Строки готовит [io]: на тысячах книг это не для главного потока. [pick] открывает системное
 * окно выбора папки, [acts] говорит, что можно сделать с книгой, [count] получает, сколько книг в библиотеке. */
class LibraryPane(private val a: AppCompatActivity, private val io: Executor, private val pick: () -> Unit,
                  private val acts: (LibBook, BookEntry?) -> List<Pair<Int, () -> Unit>>, private val count: (Int) -> Unit) : Library.Watcher {
    /** Одно и то же место, поиск, отбор и порядок. */
    private data class Shown(val place: LibPlace, val query: String, val stage: LibStage?, val sort: LibSort)
    private val root: View = a.findViewById(R.id.library)
    private val field: EditText = root.findViewById(R.id.libraryQuery)
    private val where: TextView = root.findViewById(R.id.libraryWhere)
    private val status: TextView = root.findViewById(R.id.libraryStatus)
    private val list: RecyclerView = root.findViewById(R.id.libraryRows)
    private val empty: View = root.findViewById(R.id.libraryEmpty)
    private val adapter = Adapter()
    private val back = object : OnBackPressedCallback(false) { override fun handleOnBackPressed() = up() }
    /** Подписать кнопки над списком заново. */
    private val tools = ArrayList<() -> Unit>()

    private val prefs = PlayerPrefs(a)
    private var place = LibPlace("", by = prefs.libraryBy)
    /** Какие книги показывать, null - все. Живет вместе с экраном: назавтра отбор прятал бы книги неизвестно почему. */
    private var stage: LibStage? = null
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
    /** Что выбрали на кнопке над списком: когда строки сменятся, чтец скажет это и сколько книг. */
    private var chosen: String? = null
    /** Строка, с книгой которой что-то сделали: спрячет ее отбор - фокус чтеца перейдет на соседнюю. */
    private var acted: String? = null
    private val query get() = field.text.toString().trim()
    private val type = Runnable { fill() }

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
        field.doAfterTextChanged { root.removeCallbacks(type); root.postDelayed(type, 300) }
        field.setOnEditorActionListener { _, id, _ -> if (id == EditorInfo.IME_ACTION_SEARCH) { root.removeCallbacks(type); fill(); hideKeys() }; false }
        a.onBackPressedDispatcher.addCallback(a, back)
        tool(R.id.libraryStage, R.array.library_stages, R.string.library_show, { stage?.let { it.ordinal + 1 } ?: 0 }) { stage = LibStage.entries.getOrNull(it - 1) }
        tool(R.id.libraryBy, R.array.library_bys, R.string.library_by, { place.by.ordinal }) { LibBy.entries[it].let { by -> prefs.libraryBy = by; place = LibPlace("", by = by) } }
        tool(R.id.librarySort, R.array.library_sorts, R.string.library_sort, { prefs.librarySort.ordinal }) { prefs.librarySort = LibSort.entries[it] }
    }

    /** Кнопка над списком: на ней [now] из [names], по касанию меню. [label] - что она меняет, для чтеца. */
    private fun tool(id: Int, names: Int, label: Int, now: () -> Int, set: (Int) -> Unit) = root.findViewById<MaterialButton>(id).run {
        val all = resources.getStringArray(names)
        fun name() { text = all[now()]; contentDescription = a.getString(label, text) }
        tools += ::name; name()
        clickLabel(a.getString(R.string.library_choose))
        setOnClickListener {
            PopupMenu(a, this).run {
                all.forEachIndexed { i, s -> menu.add(0, i, i, s).isChecked = i == now() }
                menu.setGroupCheckable(0, true, true)
                setOnMenuItemClickListener { m -> if (m.itemId != now()) { set(m.itemId); chosen = all[m.itemId]; acted = null; name(); hideKeys(); fill() }; true }
                show()
            }
        }
    }

    fun save(b: Bundle) { b.putString(TREE, place.tree); b.putString(DIR, place.dir); b.putInt(BY, place.by.ordinal); b.putInt(STAGE, stage?.ordinal ?: -1) }
    fun restore(b: Bundle) {
        place = LibPlace(b.getString(TREE).orEmpty(), b.getString(DIR).orEmpty(), LibBy.entries[b.getInt(BY)]); stage = LibStage.entries.getOrNull(b.getInt(STAGE, -1))
        tools.forEach { it() }
    }

    fun start() { sort = true; unwatch = Library.watch(this); if (visible) Library.refresh(a) else Library.load(a) }
    /** Экран закрывают: обход и названия подождут. После поворота их начнет заново [start] нового экрана. */
    fun stop() { unwatch?.invoke(); unwatch = null; root.removeCallbacks(type); if (!a.isChangingConfigurations) Library.stop() }

    fun show(on: Boolean) {
        if (on == visible) return
        root.visibility = if (on) View.VISIBLE else View.GONE
        if (on) { if (unwatch != null) Library.refresh(a); fill() } else { back.isEnabled = false; hideKeys() }
    }

    fun refresh() { waiting = true; sort = true; Library.refresh(a, byUser = true); fill() }

    fun added(uri: Uri) = Library.add(a, uri) { r ->
        if (a.isDestroyed) return@add
        r.fold({ holder ->
            if (holder != null) say(a.getString(R.string.library_inside, holder)) else { waiting = true; landing = true; field.setText(""); hideKeys(); place = LibPlace("", by = place.by) }
        }) { say(a.getString(R.string.library_no_right)) }
        fill()
    }
    private fun say(text: String) = snack(root, text)

    override fun onIndex() { if (Library.loaded) count(Library.index.books.size); if (visible) fill() }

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
        if (query.isNotEmpty()) { field.setText(""); return }
        val from = Library.index.settle(place); val to = Library.index.up(from) ?: return
        go(to, if (from.dir.isEmpty()) from.tree else (if (from.by == LibBy.FOLDERS) from.dir.substringAfterLast('/') else from.dir) + "/")
    }

    private fun go(p: LibPlace, from: String? = null) { place = p; enter = true; gently = false; left = from; hideKeys(); fill() }

    private fun fill() {
        if (!Library.loaded) return   // иначе сохраненное место ушло бы наверх пустой библиотеки
        val me = ++turn; val order = sort; val i = Library.index; val q = query; val old = rows; val shown = view; val done = progress; val at = place
        val only = stage; val by = prefs.librarySort; val speed = prefs.bookPerMin
        val read = { b: LibBook -> done[b.file]?.let { BookRules.state(it, speed) } ?: LibState() }
        io.execute {
            if (me != turn) return@execute
            // где стоят, решает вся библиотека: отбор ничего не нашел - из папки не выносит
            val p = i.settle(at); val to = Shown(p, q, only, by)
            val some = if (only == null) i else i.books.filter { read(it).stage == only }.let { l -> val has = l.mapTo(HashSet()) { it.tree }; LibIndex(i.folders.filter { it.tree in has }, l) }
            val want = if (q.isEmpty()) some.rows(p, read, by) else some.search(q, read, by)
            val same = shown == to
            val new = if (same && !order) LibRules.calm(old, want) { it.key } else want
            // DiffUtil квадратичен по числу перемен: тысячи строк, которые переставились или появились разом, рисуются заново
            val diff = if (same && new.size + old.size < 1000 || same && few(old, new)) DiffUtil.calculateDiff(Diff(old, new), false) else null
            root.post {
                if (me != turn || a.isDestroyed) return@post
                rows = new; view = to; place = p; sort = false; Library.near = p
                if (diff != null) diff.dispatchUpdatesTo(adapter) else adapter.notifyDataSetChanged()
                val key = left; val line = rows.indexOfFirst { it.key == key }.coerceAtLeast(0)
                // раскрытая шапка сдвигает список вниз, и строка ниже первого экрана ушла бы за край
                if (!same && shown != null) { list.scrollToPosition(line); root.findViewById<AppBarLayout>(R.id.libraryHead).setExpanded(line == 0, false) }
                around(p, q, enter || chosen != null)
                if (enter) focus(rows.getOrNull(line)?.key, gently)
                val gone = acted?.let { k -> old.indexOfFirst { it.key == k }.takeIf { it >= 0 && rows.none { r -> r.key == k } } }
                if (gone != null) { acted = null; focus(rows.getOrNull(minOf(gone, rows.size - 1))?.key, true) }
                // меню закрывается, и чтец сперва называет кнопку: сказанное раньше она перебила бы
                chosen?.let { s -> val say = a.getString(R.string.library_shown, s, books(total())); root.postDelayed({ root.announceForAccessibility(say) }, 700) }
                enter = false; left = null; chosen = null
            }
        }
    }

    /** Все вокруг списка: где стоим, что происходит, почему пусто. */
    private fun around(p: LibPlace, q: String, enter: Boolean) {
        val i = Library.index; val only = stage; val none = i.folders.isEmpty(); val inside = q.isEmpty() && i.up(p) != null
        root.findViewById<View>(R.id.librarySearch).visibility = if (none) View.GONE else View.VISIBLE
        root.findViewById<View>(R.id.libraryPath).visibility = if (inside) View.VISIBLE else View.GONE
        root.findViewById<View>(R.id.libraryTools).visibility = if (i.books.isEmpty()) View.GONE else View.VISIBLE
        where.text = i.name(p)
        root.findViewById<View>(R.id.libraryUp).contentDescription = a.getString(if (p.by == LibBy.FOLDERS) R.string.library_up else R.string.library_up_stack, i.name(p))
        if (enter) ViewCompat.setAccessibilityPaneTitle(list, i.name(p).ifEmpty { a.getString(R.string.library_tab) })   // чтец назовет, куда вошли
        back.isEnabled = visible && (q.isNotEmpty() || inside)
        val say = when {
            q.isNotEmpty() -> if (rows.isEmpty()) a.getString(R.string.library_not_found) else a.getString(R.string.library_found, books(rows.size))
            Library.scanning && (waiting || i.books.isEmpty()) && !none -> a.getString(R.string.library_scanning)
            i.folders.any { it.tree == p.tree && it.lost } -> a.getString(R.string.library_lost)
            only != null && i.books.isNotEmpty() -> a.getString(R.string.library_shown, a.resources.getStringArray(R.array.library_stages)[only.ordinal + 1], books(total()))
            Library.full -> a.getString(R.string.library_full, books(i.books.size))
            else -> ""
        }
        // итог поиска чтец говорит сам, остальное - когда до строки дойдут
        ViewCompat.setAccessibilityLiveRegion(status, if (q.isNotEmpty()) ViewCompat.ACCESSIBILITY_LIVE_REGION_POLITE else ViewCompat.ACCESSIBILITY_LIVE_REGION_NONE)
        status.visibility = if (say.isEmpty()) View.GONE else View.VISIBLE
        if (status.text.toString() != say) status.text = say
        val bare = Library.loaded && rows.isEmpty() && q.isEmpty() && !Library.scanning && (only == null || i.books.isEmpty())
        empty.visibility = if (bare) View.VISIBLE else View.GONE
        root.findViewById<TextView>(R.id.libraryEmptyText).text = if (!none) a.getString(R.string.library_none)
            else a.getString(R.string.library_empty) + if (Build.VERSION.SDK_INT >= 30) "\n\n" + a.getString(R.string.library_empty_11) else ""
        root.findViewById<MaterialButton>(R.id.libraryPick).setText(if (none) R.string.library_pick else R.string.library_add)
    }

    /** Одни и те же строки или почти: перестановок нет, новых и пропавших немного. */
    private fun few(old: List<LibRow>, new: List<LibRow>): Boolean {
        val had = old.mapTo(HashSet()) { it.key }; val has = new.mapTo(HashSet()) { it.key }
        return had.count { it !in has } + has.count { it !in had } < 200 && old.filter { it.key in has }.map { it.key } == new.filter { it.key in had }.map { it.key }
    }

    private fun focus(key: String?, gently: Boolean) = list.postDelayed({ if (!gently || !busy()) list.findViewHolderForAdapterPosition(rows.indexOfFirst { it.key == key })?.itemView?.findViewById<View>(R.id.book)?.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null) }, 500)
    private fun busy() = field.hasFocus() || (list.descendants + root.findViewById<ViewGroup>(R.id.libraryHead).descendants).any { it.isAccessibilityFocused }
    private fun hideKeys() { field.clearFocus(); a.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(field.windowToken, 0) }
    private fun books(n: Int) = a.resources.getQuantityString(R.plurals.library_books, n, n)
    /** Сколько книг в строках вместе с теми, что внутри папок. */
    private fun total() = rows.sumOf { if (it.folder != null) it.count else 1 }

    /** Что можно сделать с книгой строки [r]: одно и то же в меню и в действиях чтеца. */
    private fun acts(r: LibRow) = r.book?.let { b -> acts(b, progress[b.file]).map { (name, run) -> name to { acted = r.key; run() } } }.orEmpty()
    private fun menu(anchor: View, r: LibRow) = PopupMenu(a, anchor).run {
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
            val title: TextView = v.findViewById<TextView>(R.id.title).apply { maxLines = 4 }   // имена файлов длинные, а отличаются концом
            val author: TextView = v.findViewById(R.id.author)
            val meta: TextView = v.findViewById(R.id.meta)
            val more: View = v.findViewById(R.id.more)
        }
        override fun getItemCount() = rows.size
        override fun onCreateViewHolder(parent: ViewGroup, type: Int) = VH(LayoutInflater.from(parent.context).inflate(R.layout.item_book, parent, false))
        override fun onBindViewHolder(h: VH, i: Int) {
            val r = rows[i]; val dir = r.folder; val b = r.book
            h.cover.setBackgroundResource(if (dir != null) R.drawable.bg_folder else R.drawable.bg_cover)
            h.cover.text = if (dir != null) "" else r.title.firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: ""
            h.title.text = r.title
            h.author.text = r.author; h.author.visibility = if (r.author.isBlank()) View.GONE else View.VISIBLE
            val meta = if (dir != null) listOfNotNull(a.getString(when (dir.by) { LibBy.FOLDERS -> R.string.library_folder; LibBy.SERIES -> R.string.library_series; LibBy.AUTHORS -> R.string.library_author }),
                books(r.count), if (r.lost) a.getString(R.string.library_lost_row) else null)
                else listOfNotNull(b?.series?.ifEmpty { null }?.let { s -> b.number?.let { a.getString(R.string.library_in_series, s, LibRules.number(it, a.uiLocale)) } ?: s },
                    live?.takeIf { it.first == b?.file }?.let { BooksActivity.sound(a, it.second) }, BooksActivity.state(a, r.state), r.where.ifEmpty { null })
            h.meta.text = meta.joinToString(" · "); h.meta.visibility = if (meta.isEmpty()) View.GONE else View.VISIBLE
            h.row.setOnClickListener { if (dir != null) go(dir) else if (b != null) ReaderActivity.open(a, Library.uri(b)) }
            h.row.clickLabel(a.getString(if (dir == null) R.string.books_open_this else if (dir.by == LibBy.FOLDERS) R.string.library_open_folder else R.string.library_open_stack))
            h.row.clearActions(); for ((name, run) in acts(r)) h.row.action(a.getString(name), run)
            h.row.setOnLongClickListener(if (b == null) null else View.OnLongClickListener { menu(h.more, r); true })
            h.more.visibility = if (b == null) View.GONE else View.VISIBLE
            h.more.contentDescription = a.getString(R.string.books_more, r.title)
            h.more.setOnClickListener { menu(h.more, r) }
        }
    }

    private companion object { const val TREE = "libraryTree"; const val DIR = "libraryDir"; const val BY = "libraryBy"; const val STAGE = "libraryStage" }
}
