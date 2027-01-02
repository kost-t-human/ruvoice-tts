package ru.kost.ruvoice.reader

import android.content.Context
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.SpannableString
import android.text.style.BackgroundColorSpan
import android.text.style.StyleSpan
import android.text.style.UnderlineSpan
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.PopupMenu
import androidx.core.graphics.ColorUtils
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import ru.kost.ruvoice.R
import ru.kost.ruvoice.UiLook
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.clickLabel
import ru.kost.ruvoice.text.WordForms
import ru.kost.ruvoice.uiLocale
import java.util.concurrent.Executors

/** Порядок найденного до места чтения: [ReadingPrefs.searchNear] нет и да. */
internal val SEARCH_ORDERS = listOf(R.string.search_order_book, R.string.search_order_near)

/** Поиск по книге. Сначала уже прочитанное до места чтения [from], по ходу книги или ближнее первым; дальше по книге - только кнопкой, чтобы
 * не раскрыть сюжет. Пока поле пустое - недавние запросы ([SearchPast]). По [LIMIT] совпадений за раз. [word] - слово книги с места [from]: где оно, в любом падеже, было раньше, и первой
 * строкой - самое первое место. В поле оно без окончания; поправили поле - ищется написанное.
 * [place] - где найденное, для человека. */
class SearchDialog(private val ctx: Context, private val doc: BookDoc, private val from: Int, private val word: String? = null, private val place: (Int) -> String, private val go: (Int) -> Unit) {
    /** Найденное, кнопка, недавний запрос [past] или, если нет ничего, черта на месте чтения. */
    private class Row(val hit: BookSearch.Hit?, val button: Int = 0, val past: String? = null, val run: () -> Unit = {})

    private val view = LayoutInflater.from(ctx).inflate(R.layout.dialog_search, null)
    private val field: TextView = view.findViewById(R.id.query)
    private val found: TextView = view.findViewById(R.id.found)
    private val list: RecyclerView = view.findViewById(R.id.hits)
    private val order: TextView = view.findViewById(R.id.searchOrder)
    private val prefs = ReadingPrefs(ctx); private val past = SearchPast(ctx)
    /** Где слово было раньше - всегда ближние первыми. */
    private val near get() = word != null || prefs.searchNear
    private val type = Runnable { search() }
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { Thread(it, "book-search") }
    private var rows = emptyList<Row>()
    private val stem = word?.let(WordForms::stem)
    /** Найденное до места чтения и после него и откуда продолжать в каждую сторону; null - там больше нет. */
    private val behind = ArrayList<Row>(); private val front = ArrayList<Row>()
    private var backAt: Int? = null; private var aheadAt: Int? = null
    /** Самое раннее совпадение, для [word]: во всех порциях оно одно, вверху. */
    private var first: BookSearch.Hit? = null
    /** Номер запроса: ответ на прежний не показывается, сам он бросает работу. */
    @Volatile private var id = 0
    val dialog: AlertDialog

    init {
        list.layoutManager = LinearLayoutManager(ctx); list.adapter = Adapter()
        field.text = stem
        // найденное по прежним словам уже не ответ: ни нажать его, ни продолжить нельзя
        field.doAfterTextChanged { clear(); main.removeCallbacks(type); main.postDelayed(type, 400) }
        field.setOnEditorActionListener { _, a, _ -> if (a == EditorInfo.IME_ACTION_SEARCH) { main.removeCallbacks(type); keep(); hideKeys(); search() }; false }
        order.setOnClickListener { askOrder() }
        dialog = MaterialAlertDialogBuilder(ctx).setTitle(if (word == null) R.string.reader_search else R.string.reader_was).setView(view).setNegativeButton(R.string.close, null)
            .setOnDismissListener { keep(); id++; main.removeCallbacks(type); io.shutdown() }.create()
        dialog.window?.setSoftInputMode((if (word == null) WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE else WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN)
            or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        dialog.show(); if (word == null) { field.requestFocus(); recent() } else search()
    }

    /** Запрос, по которому искали, а не каждая буква по дороге к нему. */
    private fun keep() { if (word == null) past.add(field.text.toString()) }

    private fun recent() {
        val all = if (word == null && field.text.isBlank()) past.all else return
        rows = if (all.isEmpty()) emptyList() else all.map { q -> Row(null, past = q) { ask(q) } } + Row(null, R.string.reader_search_clear) { past.clear(); clear(); focusFound() }
        found.text = if (all.isEmpty()) "" else ctx.getString(R.string.reader_search_past)
        list.adapter!!.notifyDataSetChanged()
    }
    private fun ask(q: String) {
        field.text = q; (field as? EditText)?.setSelection(field.length()); main.removeCallbacks(type)
        hideKeys(); search(); focusFound()
    }
    /** Клавиатура закрывает половину найденного. */
    private fun hideKeys() { ctx.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(field.windowToken, 0) }
    /** Нажатой строки больше нет: фокус чтеца на подпись над списком. */
    private fun focusFound() { list.postDelayed({ found.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null) }, 200) }

    private fun askOrder() = PopupMenu(UiLook.menu(ctx), order).run {
        for ((i, o) in SEARCH_ORDERS.withIndex()) menu.add(1, 0, 0, ctx.getString(o)).setChecked(prefs.searchNear == (i == 1)).setOnMenuItemClickListener { prefs.searchNear = i == 1; search(); true }
        menu.setGroupCheckable(1, true, true)
        show(); dimPopup(prefs)
    }

    /** Слово, с которого открыли, дальше по книге не ищется: на него и нажали. */
    private fun clear() { id++; rows = emptyList(); behind.clear(); front.clear(); backAt = null; aheadAt = if (word == null) from else from + 1; first = null; order.isVisible = false; list.adapter!!.notifyDataSetChanged(); found.text = ""; recent() }

    private fun search() { clear(); if (field.text.isNotBlank()) more(ahead = false, at = if (near) from else 0) }

    /** Следующая порция прочитанного от [at] в выбранную сторону или, если [ahead], того, что дальше. */
    private fun more(ahead: Boolean, at: Int) {
        val me = ++id; val q = field.text.toString(); val known = first; val near = near
        found.setText(R.string.reader_searching)
        io.execute {
            val s = BookSearch(doc, q, if (q == stem) WordForms.all(word!!.lowercase()) else null) { id != me }
            val top = known ?: if (word != null && !ahead) s.after(0, 1).firstOrNull { it.offset < from } else null
            // на одно больше: есть ли что показывать дальше
            val hits = (if (ahead) s.after(at, LIMIT + 1) else if (near) s.before(at, LIMIT + 1) else s.after(at, LIMIT + 1, from)).filter { it.offset != top?.offset }
            main.post { if (id == me) add(hits.take(LIMIT), hits.size > LIMIT, ahead, me, top) }
        }
    }

    private fun add(hits: List<BookSearch.Hit>, rest: Boolean, ahead: Boolean, me: Int, top: BookSearch.Hit?) {
        val again = rows.any { it.hit != null } || ahead; val new = hits.map { Row(it) }
        if (first == null && top != null) behind += Row(top)
        first = top
        if (ahead) { front += new; aheadAt = if (rest) hits.last().offset + 1 else null } else { behind += new; backAt = if (rest) hits.last().offset + (if (near) 0 else 1) else null }
        rows = behind + listOfNotNull(backAt?.let { at -> Row(null, R.string.reader_search_more) { keep(); more(false, at) } }) + (if (word == null) listOf(Row(null)) else emptyList()) + front +
            listOfNotNull(aheadAt?.let { at -> Row(null, if (front.isEmpty()) R.string.reader_search_ahead else R.string.reader_search_more) { keep(); more(true, at) } })
        order.isVisible = word == null && (behind.size > 1 || backAt != null)
        order.text = ctx.getString(R.string.marks_order, ctx.getString(SEARCH_ORDERS[if (prefs.searchNear) 1 else 0]).replaceFirstChar { it.lowercase(ctx.uiLocale) })
        list.adapter!!.notifyDataSetChanged()
        if (again) {   // нажатой кнопки больше нет: фокус чтеца на первое новое, а без него - на "не найдено"
            val at = rows.indexOf(new.firstOrNull())
            if (at >= 0) list.scrollToPosition(at)
            list.postDelayed({
                if (id == me) (if (at < 0) found else list.findViewHolderForAdapterPosition(at)?.itemView)?.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null)
            }, 200)
        }
        // вместе с прежними порциями, но в каждую сторону свой счет
        val n = (if (ahead) front else behind).size
        found.text = when {
            n == 0 -> ctx.getString(if (ahead) R.string.reader_found_ahead_none else if (word != null) R.string.reader_was_none else R.string.reader_found_none)
            ahead -> ctx.getString(if (rest) R.string.reader_found_ahead_near else R.string.reader_found_ahead, n)
            word != null -> ctx.getString(if (rest) R.string.reader_was_near else R.string.reader_was_found, n)
            else -> ctx.getString(if (rest) R.string.reader_found_near else R.string.reader_found, n)
        }
    }

    private inner class Adapter : RecyclerView.Adapter<Adapter.VH>() {
        inner class VH(v: View) : RecyclerView.ViewHolder(v)
        override fun getItemCount() = rows.size
        override fun onCreateViewHolder(parent: ViewGroup, type: Int) = VH(LayoutInflater.from(ctx).inflate(type, parent, false))
        override fun getItemViewType(i: Int) = rows[i].run { if (past != null) R.layout.item_place else if (hit == null && button == 0) R.layout.item_here else R.layout.item_hit }
        override fun onBindViewHolder(h: VH, i: Int) { when (h.itemViewType) { R.layout.item_hit -> hit(h.itemView, rows[i]); R.layout.item_place -> past(h.itemView, rows[i]) } }
        private fun past(v: View, r: Row) = v.run {
            findViewById<TextView>(R.id.line).run { text = r.past; clickLabel(ctx.getString(R.string.reader_search)); setOnClickListener { r.run() } }
            findViewById<View>(R.id.remove).run {
                isVisible = true; contentDescription = ctx.getString(R.string.reader_search_forget, r.past)
                setOnClickListener { past.remove(r.past!!); clear(); focusFound() }
            }
        }
        private fun hit(v: View, r: Row) = v.run {
            val line: TextView = findViewById(R.id.hitText); val where: TextView = findViewById(R.id.hitPlace); val hit = r.hit
            where.isVisible = hit != null; where.text = hit?.let { h -> place(h.offset).let { if (h.note) ctx.getString(R.string.reader_hit_note, it) else it } }
            line.setTypeface(null, if (hit == null) Typeface.BOLD else Typeface.NORMAL)
            val lead = if (hit != null && hit === first) ctx.getString(R.string.reader_was_first) + " " else ""
            line.text = if (hit == null) ctx.getString(r.button) else SpannableString(lead + hit.snippet).apply {
                // жирного мало: на мелком шрифте его не видно
                val fill = ColorUtils.setAlphaComponent(MaterialColors.getColor(line, androidx.appcompat.R.attr.colorPrimary), 56)
                for (s in if (word == null) listOf(StyleSpan(Typeface.BOLD), UnderlineSpan(), BackgroundColorSpan(fill)) else listOf(StyleSpan(Typeface.BOLD))) setSpan(s, lead.length + hit.mark.first, lead.length + hit.mark.last + 1, 0)
            }
            clickLabel(if (hit == null) null else ctx.getString(R.string.reader_go_place))
            setOnClickListener { if (hit == null) r.run() else { go(hit.offset); dialog.dismiss() } }
        }
    }

    private companion object { const val LIMIT = 20 }
}

/** Последние [MAX] запросов поиска по книге, свежий первым; для всех книг. Свой файл: в выгрузку настроек они не попадают. */
internal class SearchPast(ctx: Context) {
    private val p = ctx.applicationContext.getSharedPreferences("search", Context.MODE_PRIVATE)
    val all: List<String> get() = p.getString("past", "")!!.split('\n').filter { it.isNotEmpty() }
    private fun put(l: List<String>) = p.edit().putString("past", l.joinToString("\n")).apply()
    fun add(q: String) = put(with(all, q))
    fun remove(q: String) = put(all - q)
    fun clear() = put(emptyList())

    companion object {
        const val MAX = 10
        /** [q] наверх; то же другими буквами (е и ё, заглавные) не повторяется. */
        fun with(all: List<String>, q: String): List<String> {
            val t = q.trim().replace(Regex("\\s+"), " "); if (t.isEmpty()) return all
            return (listOf(t) + all.filter { BookSearch.fold(it) != BookSearch.fold(t) }).take(MAX)
        }
    }
}
