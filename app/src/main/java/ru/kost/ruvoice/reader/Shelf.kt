package ru.kost.ruvoice.reader

import android.app.Activity
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.widget.PopupMenu
import androidx.appcompat.widget.TooltipCompat
import androidx.core.view.MenuCompat
import androidx.core.view.ViewCompat
import androidx.core.view.descendants
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.AppBarLayout
import com.google.android.material.button.MaterialButton
import ru.kost.ruvoice.R
import ru.kost.ruvoice.UiLook
import ru.kost.ruvoice.clickLabel
import ru.kost.ruvoice.tip
import ru.kost.ruvoice.library.LibCounts
import ru.kost.ruvoice.library.LibFilter
import ru.kost.ruvoice.library.LibOrder
import ru.kost.ruvoice.library.LibShow
import ru.kost.ruvoice.library.LibSort
import ru.kost.ruvoice.player.PlayerPrefs
import kotlin.reflect.KMutableProperty0

/** Поиск, фильтр и порядок над списком книг, одни и те же у вкладок "Последние" и "Библиотека". [root] - вкладка, [list] - ее
 * строки, [status] - строка под кнопками, [keptFilter] и [keptOrder] - ее настройки, [folders] - книги знают свою папку, [changed] - показать строки заново. */
class Shelf(private val a: Activity, private val root: ViewGroup, private val list: RecyclerView, private val status: TextView,
            private val keptFilter: KMutableProperty0<LibFilter>, private val keptOrder: KMutableProperty0<LibOrder>, private val folders: Boolean, private val changed: () -> Unit) {
    /** Пункт меню; из одной [group] отмечен один. */
    class Item(val text: String, val on: Boolean, val group: Int = 0, val set: () -> Unit)

    private val prefs = PlayerPrefs(a)
    private val input: EditText = root.findViewById(R.id.shelfQuery)
    private val all: View = root.findViewById(R.id.shelfAll)
    private val back: MaterialButton = root.findViewById(R.id.shelfBack)
    private val none: View = root.findViewById(R.id.shelfNone)
    private val head = root.descendants.first { it is AppBarLayout } as AppBarLayout
    private val shows = a.resources.getStringArray(R.array.library_stages)
    private val sorts = a.resources.getStringArray(R.array.library_sorts)
    /** Подписать кнопки заново. */
    private val tools = ArrayList<() -> Unit>()

    var order = keptOrder.get(); private set
    /** Без настройки живет вместе с экраном: назавтра прятал бы книги неизвестно почему. */
    var filter = if (prefs.keepFilter) keptFilter.get() else LibFilter(); private set
    /** Числа для меню фильтра: считаются после строк, null - еще не посчитаны. */
    var counts: LibCounts? = null
    /** Что сменили: когда строки сменятся, чтец скажет это и сколько книг. */
    var chosen: String? = null; private set
    /** Строка, с книгой которой что-то сделали: уйдет из показа - фокус чтеца перейдет на соседнюю. */
    var acted: String? = null
    val query get() = input.text.toString().trim()
    private val type = Runnable { changed() }

    init {
        // у вкладок одни и те же id: система вернула бы обеим текст и отметку одной
        input.isSaveEnabled = false; back.isSaveEnabled = false
        input.doAfterTextChanged { root.removeCallbacks(type); root.postDelayed(type, 300) }
        input.setOnEditorActionListener { _, id, _ -> if (id == EditorInfo.IME_ACTION_SEARCH) { root.removeCallbacks(type); changed(); hideKeys() }; false }
        tool(R.id.shelfFilter, R.string.library_show, ::words, ::filters)
        tool(R.id.shelfSort, R.string.library_sort, { sorts[order.by.ordinal] }) { SORTS.filter { folders || it != LibSort.FOLDER }.map { s -> Item(sorts[s.ordinal], s == order.by) { order = order.copy(by = s) } } }
        tools += { back.isChecked = order.back }; back.isChecked = order.back
        TooltipCompat.setTooltipText(back, a.getString(R.string.shelf_back))
        back.setOnClickListener { choose(::sorted) { order = order.copy(back = back.isChecked) } }
        for (b in listOf(all, root.findViewById(R.id.shelfNoneAll))) b.setOnClickListener {
            choose(::words) { filter = LibFilter() }
            // нажатой кнопки больше нет
            root.postDelayed({ root.findViewById<View>(R.id.shelfFilter).takeIf { it.isShown }?.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null) }, 500)
        }
    }

    /** Кнопка над списком: на ней [now], по касанию меню из [items]. [label] - что она меняет, для чтеца. */
    fun tool(id: Int, label: Int, now: () -> String, items: () -> List<Item>) = root.findViewById<MaterialButton>(id).run {
        fun name() { text = now(); contentDescription = a.getString(label, text); tip() }
        tools += ::name; name(); visibility = View.VISIBLE
        clickLabel(a.getString(R.string.library_choose))
        setOnClickListener {
            val all = items()
            PopupMenu(UiLook.menu(a), this).run {
                all.forEachIndexed { i, x -> menu.add(x.group, i, i, x.text).isChecked = x.on }
                for (g in all.map { it.group }.distinct()) menu.setGroupCheckable(g, true, true)
                MenuCompat.setGroupDividerEnabled(menu, true)
                setOnMenuItemClickListener { m -> all[m.itemId].let { x -> if (!x.on) choose(if (id == R.id.shelfSort) ::sorted else now, x.set) }; true }
                show()
            }
        }
    }

    private fun choose(said: () -> String, set: () -> Unit) { set(); keptOrder.set(order); chosen = said(); acted = null; tools.forEach { it() }; hideKeys(); changed() }

    /** Фильтр словами: "Начатые, FB2". */
    private fun words() = listOf(filter.show?.let { shows[it.ordinal + 1] }.orEmpty(), filter.format).filter { it.isNotEmpty() }.joinToString(a.getString(R.string.list_comma)).ifEmpty { shows[0] }
    private fun sorted() = sorts[order.by.ordinal].let { if (order.back) a.getString(R.string.shelf_order_back, it) else it }

    private fun filters(): List<Item> {
        val c = counts
        fun name(s: String, n: Int?) = if (n == null) s else a.getString(R.string.shelf_count, s, n)
        val formats = c?.formats?.keys ?: setOf("", filter.format)
        return (listOf(null) + LibShow.entries).map { s -> Item(name(shows[s?.let { it.ordinal + 1 } ?: 0], c?.shows?.get(s)), s == filter.show) { filter = filter.copy(show = s) } } +
            // формат один на всех - выбирать не из чего
            (if (formats.size < 3 && filter.format.isEmpty()) emptyList() else formats.map { f -> Item(name(f.ifEmpty { a.getString(R.string.shelf_formats) }, c?.formats?.get(f)), f == filter.format, 1) { filter = filter.copy(format = f) } })
    }

    fun save(b: Bundle, tab: String) { b.putString(tab + "Filter", filter.text()); b.putString(tab + "Query", input.text.toString()) }
    fun restore(b: Bundle, tab: String) { filter = LibFilter.parse(b.getString(tab + "Filter").orEmpty()); input.setText(b.getString(tab + "Query")); tools.forEach { it() } }
    /** Экран закрывают. */
    fun stop() { root.removeCallbacks(type); keptFilter.set(if (prefs.keepFilter) filter else LibFilter()) }

    fun clearQuery() { input.setText("") }
    fun hideKeys() { input.clearFocus(); a.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(input.windowToken, 0) }
    fun books(n: Int): String = a.resources.getQuantityString(R.plurals.library_books, n, n)

    /** Что видно над списком, пока он не пуст сам по себе. */
    fun bar(search: Boolean, tools: Boolean) {
        val row = root.findViewById<View>(R.id.shelfTools)
        // сняли фильтр, а книг мало: кнопки ушли вместе с той, на которой стоял чтец
        if (row.isVisible && !tools && chosen != null) focus(false) { 0 }
        root.findViewById<View>(R.id.shelfSearch).isVisible = search; row.isVisible = tools
    }

    /** Итог поиска или фильтра, когда в строках [n] книг; "" - ни того, ни другого. */
    fun result(n: Int): String = when {
        query.isNotEmpty() -> if (n == 0) a.getString(R.string.library_not_found) else a.getString(R.string.library_found, books(n))
        filter.on -> a.getString(R.string.library_shown, words(), books(n))
        else -> ""
    }

    /** Строки сменились, в них [n] книг. [say] - что написать под кнопками, [any] - без фильтра и поиска книги есть. */
    fun shown(n: Int, say: String, any: Boolean) {
        // итог поиска чтец говорит сам, остальное - когда до строки дойдут
        ViewCompat.setAccessibilityLiveRegion(status, if (query.isNotEmpty()) ViewCompat.ACCESSIBILITY_LIVE_REGION_POLITE else ViewCompat.ACCESSIBILITY_LIVE_REGION_NONE)
        status.isVisible = say.isNotEmpty()
        if (status.text.toString() != say) status.text = say
        val bare = n == 0 && filter.on && any
        list.importantForAccessibility = if (n == 0) View.IMPORTANT_FOR_ACCESSIBILITY_NO else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO   // пустой список чтец называл словом "список"
        none.isVisible = bare; all.isVisible = filter.on && !bare
        if (bare) root.findViewById<TextView>(R.id.shelfNoneText).text = a.getString(R.string.shelf_none, words())
        // меню закрывается, и чтец сперва называет кнопку: сказанное раньше она перебила бы
        chosen?.let { s -> val out = a.getString(R.string.library_shown, s, books(n)); root.postDelayed({ root.announceForAccessibility(out) }, 700) }
        chosen = null
    }

    /** Другой показ: список с начала или со строки [line]. Раскрытая шапка сдвигает его вниз, и строка ниже первого экрана ушла бы за край. */
    fun scroll(line: Int) { list.scrollToPosition(line); head.setExpanded(line == 0, false) }

    /** Строка [acted] пропала из показа: фокус чтеца - на ту, что встала на ее место, а не осталось ни одной - на "Показать все". */
    fun moved(old: List<String>, new: List<String>) {
        val key = acted ?: return; val at = old.indexOf(key)
        if (at < 0 || key in new) return
        acted = null; focus(true) { minOf(at, new.size - 1) }
    }

    /** Фокус чтеца на строку [at], а строк нет - на то, что можно нажать. [gently] - если чтец еще ни на чем не стоит: ни в списке, ни в поиске. [idle] - и если человек не печатает в поиске. */
    fun focus(gently: Boolean, idle: Boolean = false, at: () -> Int) = list.postDelayed({
        if ((!gently || !busy()) && !(idle && input.hasFocus())) (list.findViewHolderForAdapterPosition(at())?.itemView?.findViewById(R.id.book)
            ?: listOf(R.id.shelfNoneAll, R.id.open).firstNotNullOfOrNull { id -> root.findViewById<View?>(id)?.takeIf { it.isShown } })
            ?.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null)
    }, 500)
    /** Стоит ли чтец уже на чем то здесь. Обычный фокус не в счет: курсор остается в поиске, когда чтец давно в списке. */
    private fun busy() = (list.descendants + head.descendants).any { it.isAccessibilityFocused }

    private companion object {
        /** Порядок пунктов в меню: в [LibSort] он другой, по номерам в настройках. */
        val SORTS = listOf(LibSort.OPENED, LibSort.ADDED, LibSort.NAME, LibSort.AUTHOR, LibSort.SERIES, LibSort.READ, LibSort.LEFT, LibSort.SIZE, LibSort.FOLDER)
    }
}
