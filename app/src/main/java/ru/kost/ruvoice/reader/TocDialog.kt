package ru.kost.ruvoice.reader

import android.content.Context
import android.graphics.Typeface
import android.text.format.DateFormat
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import androidx.annotation.VisibleForTesting
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.PopupMenu
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.tabs.TabLayout
import ru.kost.ruvoice.R
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.clickLabel
import ru.kost.ruvoice.player.BookEntry
import ru.kost.ruvoice.player.Place
import ru.kost.ruvoice.player.PlayerRules
import ru.kost.ruvoice.player.Skipped
import ru.kost.ruvoice.say
import ru.kost.ruvoice.uiLocale
import java.util.Date

/** Оглавление книги: "Где я", соседние главы, переход к странице и три списка: главы (открыт на текущей), закладки в выбранном
 * порядке, недавние места, новые сверху. [toPage] - окно "Перейти", [name] - глава и страница места, [skipped] -
 * непрочитанное из-за ошибок. [go] - перейти к месту, [step] - к соседней главе (окно остается открытым, строка "Где я"
 * обновляется), [note] - открыть заметку закладки (null - заметок в списке нет), [remove] - удалить закладку, [send] - отправить
 * закладки текстом, [own] - вернуть главы, как в файле, [splits] - книгу без глав можно разбить. */
class TocDialog(private val ctx: Context, private val doc: BookDoc, private val toPage: () -> Unit,
                private val skipped: Skipped?, private val name: (Int) -> String, private val go: (Int) -> Unit, step: (Int) -> Unit,
                private val note: ((Place) -> Unit)?, private val remove: (Place) -> Unit, send: (List<Place>) -> Unit, private val own: () -> Unit, private val splits: Boolean, onClose: () -> Unit) {
    /** [offset] null - просто надпись; [mark] - закладка, ее можно удалить. */
    private class Line(val text: String, val offset: Int?, val mark: Place? = null)

    private val chapters = ReaderRules.toc(doc)
    private val view = LayoutInflater.from(ctx).inflate(R.layout.dialog_toc, null)
    private val where: TextView = view.findViewById(R.id.where)
    private val list: RecyclerView = view.findViewById(R.id.lines)
    private val tabs: TabLayout = view.findViewById(R.id.tabs)
    private val order: MaterialButton = view.findViewById(R.id.marksOrder)
    private val prefs = ReadingPrefs(ctx)
    private var lines = emptyList<Line>()
    private var current = -1
    /** Телефон лежит или шрифт крупный: заголовок и "Где я" уступают место списку, иначе ему не хватит и строки. */
    private val low = ctx.resources.configuration.run { screenHeightDp < 360 + 120 * fontScale }
    /** Строка, с которой удаляют закладку: фокус чтеца перейдет на соседнюю. */
    private var removed = -1
    /** "Удалить вместе с заметкой?" */
    private var ask: AlertDialog? = null
    val dialog: AlertDialog
    /** Запись книги: закладки и недавние места, с диска приходит позже окна и после каждого удаления. */
    var entry: BookEntry? = null
        set(v) {
            // удаление могло не записаться: тогда говорить не о чем, и следующей правке этот номер строки не нужен
            val at = removed; val fewer = v?.bookmarks.orEmpty().size < field?.bookmarks.orEmpty().size
            removed = -1; field = v
            offerSend()
            if (tabs.selectedTabPosition != 0) fill()
            if (at < 0 || !fewer) return
            view.announceForAccessibility(ctx.getString(R.string.reader_mark_removed))
            if (tabs.selectedTabPosition == 1) focus(at.coerceAtMost(lines.size - 1))   // иначе ушли в другой список
        }

    init {
        list.layoutManager = LinearLayoutManager(ctx); list.adapter = Adapter(); list.itemAnimator = null   // подмена строки уносила бы фокус чтеца
        view.findViewById<View>(R.id.prevChapter).setOnClickListener { step(-1) }
        view.findViewById<View>(R.id.nextChapter).setOnClickListener { step(1) }
        view.findViewById<View>(R.id.toPage).setOnClickListener { toPage() }
        order.setOnClickListener { askOrder() }
        if (low) where.visibility = View.GONE   // то же говорит номер страницы в шапке
        tabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(t: TabLayout.Tab) { fill(); offerSend(); list.scrollToPosition(if (t.position == 0) top() else 0) }
            override fun onTabUnselected(t: TabLayout.Tab) {}
            override fun onTabReselected(t: TabLayout.Tab) {}
        })
        fill()
        val gap = (16 * ctx.resources.displayMetrics.density).toInt()
        dialog = MaterialAlertDialogBuilder(ctx).setTitle(if (low) null else ctx.getString(R.string.reader_contents)).setView(view).setNegativeButton(R.string.close, null)
            .setNeutralButton(R.string.reader_marks_send) { _, _ -> if (tabs.selectedTabPosition == 0) own() else send(entry?.bookmarks.orEmpty()) }
            .setOnDismissListener { stay(); ask?.dismiss(); onClose() }
            .setBackgroundInsetTop(gap).setBackgroundInsetBottom(gap).show()
        offerSend()
        dialog.window?.setGravity(Gravity.TOP)   // списки разной длины: верх и вкладки на месте, меняется только низ
        dialog.window?.setTitle(ctx.getString(R.string.reader_contents))   // имя окна для чтеца
    }

    /** Нижняя кнопка у каждого списка своя: главам - вернуть их из файла, закладкам - отправить. */
    private fun offerSend() {
        val heads = tabs.selectedTabPosition == 0
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).run {
            setText(if (heads) R.string.reader_heads_file else R.string.reader_marks_send)
            visibility = if (if (heads) !entry?.heads.isNullOrEmpty() else tabs.selectedTabPosition == 1 && !entry?.bookmarks.isNullOrEmpty()) View.VISIBLE else View.GONE
        }
        dialog.keepButtons()
    }

    private fun top() = (current - if (low) 0 else 2).coerceAtLeast(0)

    private fun fill() {
        stay()   // номер строки был из прежнего списка
        val e = entry
        lines = when (tabs.selectedTabPosition) {
            1 -> prefs.markOrder.sort(e?.bookmarks.orEmpty()).map { p -> line(p, p).let { if (note == null || p.note.isEmpty()) it else Line(it.text + "\n" + ctx.getString(R.string.reader_mark_line, p.note), p.offset, p) } }.ifEmpty { listOf(Line(ctx.getString(R.string.reader_no_marks), null)) }
            2 -> { val timerAt = e?.timerAt?.takeUnless { t -> e.sessionStart?.let { ReaderRules.sameSentence(doc, it.offset, t.offset) } == true }; (listOfNotNull(skipped?.let { Line(ctx.resources.getQuantityString(R.plurals.reader_skipped, it.count, it.count) + "\n" + name(it.first), it.first) },
                e?.sessionStart?.let { Line(ctx.getString(R.string.reader_session_start, time(it.at)) + "\n" + words(it), it.offset) },
                timerAt?.let { Line(ctx.getString(R.string.reader_timer_start, time(it.at)) + "\n" + words(it), it.offset) },
                e?.slept?.let { Line(ctx.getString(R.string.reader_asleep_stop, ReaderRules.firstWords(doc, it.last)) + "\n" + name(it.last), it.last) }) +
                e?.places.orEmpty().asReversed().distinctBy { it.offset }
                    .filter { p -> listOfNotNull(e?.sessionStart?.offset, timerAt?.offset, e?.slept?.last).none { ReaderRules.sameSentence(doc, it, p.offset) } }.map { line(it) }).ifEmpty { listOf(Line(ctx.getString(R.string.reader_no_places), null)) } }
            else -> chapters.mapIndexed { i, c -> Line(ReaderRules.chapterName(chapters, i) { ctx.getString(R.string.reader_chapter_n, it) }, c.start) } + if (chapters.size > 1 || !splits) emptyList() else listOf(Line(ctx.getString(R.string.reader_heads_hint), null))
        }
        order.visibility = if (tabs.selectedTabPosition == 1 && e?.bookmarks.orEmpty().size > 1) View.VISIBLE else View.GONE
        order.text = ctx.getString(R.string.marks_order, ctx.getString(prefs.markOrder.label).replaceFirstChar { it.lowercase(ctx.uiLocale) })
        list.adapter!!.notifyDataSetChanged()
    }

    private fun askOrder() = PopupMenu(ctx, order).run {
        for (o in MarkOrder.entries) menu.add(1, 0, 0, ctx.getString(o.label)).setChecked(o == prefs.markOrder).setOnMenuItemClickListener { prefs.markOrder = o; fill(); list.scrollToPosition(0); true }
        menu.setGroupCheckable(1, true, true)
        show(); dimPopup(prefs)
    }

    /** Слов нет в записи о своем тексте (OwnText): они берутся из него самого. */
    private fun words(p: Place) = p.words.ifEmpty { ReaderRules.para(doc, p.offset).let { PlayerRules.words(it.text, p.offset - it.start) } }
        .ifEmpty { ctx.getString(R.string.book_illustration) }
    private fun line(p: Place, mark: Place? = null) = Line(words(p) + "\n" + name(p.offset) + " · " + BooksActivity.day(ctx, p.at) + ", " + time(p.at), p.offset, mark)
    private fun time(at: Long) = DateFormat.getTimeFormat(ctx).format(Date(at))

    /** Чтение перешло в другую главу ([chapter] - номер), [text] - "Где я" на этот момент. Внутри главы строка не меняется:
     * иначе чтец объявлял бы каждую страницу и минуту. */
    fun update(text: () -> String?, chapter: Int) {
        if (chapter == current) return
        where.text = text()
        val old = current
        current = chapter
        if (tabs.selectedTabPosition != 0) return
        list.adapter!!.notifyItemChanged(chapter)
        if (old >= 0) { list.adapter!!.notifyItemChanged(old); return }
        // открыли: текущая глава видна (вместе с парой прежних, если есть место), фокус чтеца на ней
        (list.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(top(), 0)
        focus(chapter)
    }

    /** Заметку закладки [p] поправили: фокус чтеца на ее строку. */
    fun back(p: Place) = lines.indexOfFirst { it.mark?.offset == p.offset }.let { if (it >= 0) focus(it) }

    /** Фокус чтеца на строку [i], когда список встанет. */
    private fun focus(i: Int) {
        stay()
        focusing = Runnable {
            focusing = null
            list.findViewHolderForAdapterPosition(i)?.itemView?.findViewById<View>(R.id.line)?.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null)
        }.also { list.postDelayed(it, 500) }
    }
    @VisibleForTesting internal var focusing: Runnable? = null; private set
    private fun stay() { focusing?.let(list::removeCallbacks); focusing = null }

    private inner class Adapter : RecyclerView.Adapter<Adapter.VH>() {
        inner class VH(v: View) : RecyclerView.ViewHolder(v) { val line: TextView = v.findViewById(R.id.line); val ink = line.textColors; val note: View = v.findViewById(R.id.note); val remove: View = v.findViewById(R.id.remove) }
        override fun getItemCount() = lines.size
        override fun onCreateViewHolder(parent: ViewGroup, type: Int) = VH(LayoutInflater.from(ctx).inflate(R.layout.item_place, parent, false))
        override fun onBindViewHolder(h: VH, i: Int) {
            val l = lines[i]
            val here = tabs.selectedTabPosition == 0 && i == current
            h.line.run {
                text = l.text
                setTypeface(null, if (here) Typeface.BOLD else Typeface.NORMAL)
                setBackgroundResource(if (here) R.drawable.bg_here else R.drawable.bg_line)
                if (here) setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSecondaryContainer)) else setTextColor(h.ink)   // пара к bg_here: при высоком контрасте он темный
                say(if (here) ctx.getString(R.string.reader_now_here) else null)
                clickLabel(if (l.offset == null) null else ctx.getString(if (tabs.selectedTabPosition == 0) R.string.reader_go_chapter else R.string.reader_go_place))
                setOnClickListener { l.offset?.let { go(it); dialog.dismiss() } }
                isClickable = l.offset != null
            }
            h.remove.visibility = if (l.mark == null) View.GONE else View.VISIBLE
            h.remove.contentDescription = ctx.getString(R.string.reader_mark_remove, l.mark?.let(::words))
            h.remove.setOnClickListener { l.mark?.let { m ->
                val i = h.bindingAdapterPosition; val go = { removed = i; remove(m) }
                // слов человека назад не вернуть; когда заметок не видно, все как раньше
                if (note == null || m.note.isEmpty()) go()
                else MaterialAlertDialogBuilder(ctx).setMessage(R.string.reader_mark_ask).setPositiveButton(R.string.delete) { _, _ -> go() }.setNegativeButton(R.string.cancel, null).show().also { ask = it; it.window?.decorView?.dim(ReadingPrefs(ctx)) }
            } }
            h.note.visibility = if (l.mark == null || note == null) View.GONE else View.VISIBLE
            h.line.requestLayout()   // ширина от кнопок сменилась, см. remeasure в BooksActivity
            h.note.contentDescription = ctx.getString(R.string.reader_mark_note_of, l.mark?.let(::words))
            h.note.setOnClickListener { l.mark?.let { note?.invoke(it) } }
        }
    }
}
