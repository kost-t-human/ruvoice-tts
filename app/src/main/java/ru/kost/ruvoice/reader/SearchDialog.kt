package ru.kost.ruvoice.reader

import android.content.Context
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.SpannableString
import android.text.style.StyleSpan
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import ru.kost.ruvoice.R
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.clickLabel
import ru.kost.ruvoice.text.WordForms
import java.util.concurrent.Executors

/** Поиск по книге. Сначала уже прочитанное, ближнее к месту чтения [from] первым; дальше по книге - только кнопкой, чтобы
 * не раскрыть сюжет. По [LIMIT] совпадений за раз. [word] - слово книги с места [from]: где оно, в любом падеже, было раньше, и первой
 * строкой - самое первое место. В поле оно без окончания; поправили поле - ищется написанное.
 * [place] - где найденное, для человека. */
class SearchDialog(private val ctx: Context, private val doc: BookDoc, private val from: Int, private val word: String? = null, private val place: (Int) -> String, private val go: (Int) -> Unit) {
    private class Row(val hit: BookSearch.Hit?, val button: Int = 0, val run: () -> Unit = {})

    private val view = LayoutInflater.from(ctx).inflate(R.layout.dialog_search, null)
    private val field: TextView = view.findViewById(R.id.query)
    private val found: TextView = view.findViewById(R.id.found)
    private val list: RecyclerView = view.findViewById(R.id.hits)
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
        val type = Runnable { search() }
        field.text = stem
        // найденное по прежним словам уже не ответ: ни нажать его, ни продолжить нельзя
        field.doAfterTextChanged { clear(); main.removeCallbacks(type); main.postDelayed(type, 400) }
        field.setOnEditorActionListener { _, a, _ -> if (a == EditorInfo.IME_ACTION_SEARCH) { main.removeCallbacks(type); search() }; false }
        dialog = MaterialAlertDialogBuilder(ctx).setTitle(if (word == null) R.string.reader_search else R.string.reader_was).setView(view).setNegativeButton(R.string.close, null)
            .setOnDismissListener { id++; main.removeCallbacks(type); io.shutdown() }.create()
        dialog.window?.setSoftInputMode((if (word == null) WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE else WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN)
            or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        dialog.show(); if (word == null) field.requestFocus() else search()
    }

    /** Слово, с которого открыли, дальше по книге не ищется: на него и нажали. */
    private fun clear() { id++; rows = emptyList(); behind.clear(); front.clear(); backAt = null; aheadAt = if (word == null) from else from + 1; first = null; list.adapter!!.notifyDataSetChanged(); found.text = "" }

    private fun search() { clear(); if (field.text.isNotBlank()) more(ahead = false, at = from) }

    /** Следующая порция: назад от [at] или, если [ahead], вперед с него. */
    private fun more(ahead: Boolean, at: Int) {
        val me = ++id; val q = field.text.toString(); val known = first
        found.setText(R.string.reader_searching)
        io.execute {
            val s = BookSearch(doc, q, if (q == stem) WordForms.all(word!!.lowercase()) else null) { id != me }
            val top = known ?: if (word != null && !ahead) s.after(0, 1).firstOrNull { it.offset < from } else null
            // на одно больше: есть ли что показывать дальше
            val hits = (if (ahead) s.after(at, LIMIT + 1) else s.before(at, LIMIT + 1)).filter { it.offset != top?.offset }
            main.post { if (id == me) add(hits.take(LIMIT), hits.size > LIMIT, ahead, me, top) }
        }
    }

    private fun add(hits: List<BookSearch.Hit>, rest: Boolean, ahead: Boolean, me: Int, top: BookSearch.Hit?) {
        val again = rows.any { it.hit != null } || ahead; val new = hits.map { Row(it) }
        if (first == null && top != null) behind += Row(top)
        first = top
        if (ahead) { front += new; aheadAt = if (rest) hits.last().offset + 1 else null } else { behind += new; backAt = if (rest) hits.last().offset else null }
        rows = behind + listOfNotNull(backAt?.let { at -> Row(null, R.string.reader_search_more) { more(false, at) } }) + front +
            listOfNotNull(aheadAt?.let { at -> Row(null, if (front.isEmpty()) R.string.reader_search_ahead else R.string.reader_search_more) { more(true, at) } })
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
        inner class VH(v: View) : RecyclerView.ViewHolder(v) { val line: TextView = v.findViewById(R.id.hitText); val where: TextView = v.findViewById(R.id.hitPlace) }
        override fun getItemCount() = rows.size
        override fun onCreateViewHolder(parent: ViewGroup, type: Int) = VH(LayoutInflater.from(ctx).inflate(R.layout.item_hit, parent, false))
        override fun onBindViewHolder(h: VH, i: Int) = h.itemView.run {
            val r = rows[i]; val hit = r.hit
            h.where.isVisible = hit != null; h.where.text = hit?.let { place(it.offset) }
            h.line.setTypeface(null, if (hit == null) Typeface.BOLD else Typeface.NORMAL)
            val lead = if (hit != null && hit === first) ctx.getString(R.string.reader_was_first) + " " else ""
            h.line.text = if (hit == null) ctx.getString(r.button) else SpannableString(lead + hit.snippet).apply { setSpan(StyleSpan(Typeface.BOLD), lead.length + hit.mark.first, lead.length + hit.mark.last + 1, 0) }
            clickLabel(if (hit == null) null else ctx.getString(R.string.reader_go_place))
            setOnClickListener { if (hit == null) r.run() else { go(hit.offset); dialog.dismiss() } }
        }
    }

    private companion object { const val LIMIT = 20 }
}
