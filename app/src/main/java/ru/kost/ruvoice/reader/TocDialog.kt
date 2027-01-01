package ru.kost.ruvoice.reader

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.format.DateFormat
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.text.style.TextAppearanceSpan
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import androidx.annotation.VisibleForTesting
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.PopupMenu
import androidx.core.view.children
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.tabs.TabLayout
import ru.kost.ruvoice.R
import ru.kost.ruvoice.UiLook
import ru.kost.ruvoice.action
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.clearActions
import ru.kost.ruvoice.clickLabel
import ru.kost.ruvoice.player.BookEntry
import ru.kost.ruvoice.player.Place
import ru.kost.ruvoice.player.PlayerRules
import ru.kost.ruvoice.player.Skipped
import ru.kost.ruvoice.say
import ru.kost.ruvoice.tip
import ru.kost.ruvoice.uiLocale
import java.util.Date

/** Строка о событии: что случилось - цветом, [words] - слова книги, [place] - страница, мельче. Без цвета не видно, где кончается одно и
 * начинается другое. */
internal fun eventText(ctx: Context, event: String?, words: String?, place: String): CharSequence = SpannableStringBuilder().apply {
    fun add(s: String, look: Int, color: Int?, bold: Boolean = false) {
        if (isNotEmpty()) append("\n")
        val at = length; append(s)
        setSpan(TextAppearanceSpan(ctx, look), at, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        if (color != null) setSpan(ForegroundColorSpan(MaterialColors.getColor(ctx, color, Color.GRAY)), at, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        if (bold) setSpan(StyleSpan(Typeface.BOLD), at, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
    if (event != null) add(event, com.google.android.material.R.style.TextAppearance_Material3_LabelLarge, androidx.appcompat.R.attr.colorPrimary, bold = true)
    if (!words.isNullOrEmpty()) append(if (isEmpty()) words else "\n$words")
    add(place, com.google.android.material.R.style.TextAppearance_Material3_BodyMedium, com.google.android.material.R.attr.colorOnSurfaceVariant)
}

/** Оглавление книги: "Где я", соседние главы, переход к странице и три списка: главы (открыт на текущей), закладки в выбранном
 * порядке, недавние места, новые сверху. [toPage] - окно "Перейти", [name] - глава и страница места, [skipped] -
 * непрочитанное из-за ошибок. [go] - перейти к месту, [step] - к соседней главе (окно остается открытым, строка "Где я"
 * обновляется), [note] - открыть заметку закладки (null - заметок в списке нет), [remove] - удалить закладку, [send] - отправить
 * закладки текстом, [own] - вернуть главы, как в файле, [splits] - книгу без глав можно разбить, [page] - номер страницы места. */
class TocDialog(private val ctx: Context, private val doc: BookDoc, private val toPage: () -> Unit,
                private val skipped: Skipped?, private val name: (Int) -> String, private val go: (Int) -> Unit, step: (Int) -> Unit,
                private val note: ((Place) -> Unit)?, private val remove: (Place) -> Unit, send: (List<Place>) -> Unit, private val own: () -> Unit, private val splits: Boolean, onClose: () -> Unit,
                private val page: (Int) -> String? = { null }) {
    /** [offset] null - просто надпись; [mark] - закладка, ее можно удалить; [chapter] - номер главы. */
    private class Line(val text: CharSequence, val offset: Int?, val mark: Place? = null, val chapter: Int = -1)

    private val chapters = ReaderRules.toc(doc)
    private val view = LayoutInflater.from(ctx).inflate(R.layout.dialog_toc, null)
    private val where: TextView = view.findViewById(R.id.where)
    private val list: RecyclerView = view.findViewById(R.id.lines)
    private val tabs: TabLayout = view.findViewById(R.id.tabs)
    private val order: MaterialButton = view.findViewById(R.id.marksOrder)
    private val foldAll: MaterialButton = view.findViewById(R.id.foldAll)
    private val prefs = ReadingPrefs(ctx)
    /** Главы, внутри которых есть вложенные, и свернутые из них. */
    private val holders = chapters.indices.filterTo(HashSet()) { ReaderRules.tocHolds(chapters, it) }
    private val shut = HashSet(if (prefs.tocFolded) holders else emptySet())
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
        foldAll.setOnClickListener {
            prefs.tocFolded = !prefs.tocFolded
            shut.clear(); if (prefs.tocFolded) shut += holders - ReaderRules.tocPath(chapters, current)
            fill(); (list.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(top(), 0)
        }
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

    /** Строка текущей главы, а если ветку с ней свернули - строка этой ветки. */
    private fun here() = lines.indexOfLast { it.chapter in 0..current }
    private fun top() = (here() - if (low) 0 else 2).coerceAtLeast(0)

    private fun fill() { build(); list.adapter!!.notifyDataSetChanged() }

    private fun build() {
        stay()   // номер строки был из прежнего списка
        val e = entry
        lines = when (tabs.selectedTabPosition) {
            1 -> prefs.markOrder.sort(e?.bookmarks.orEmpty()).map { p -> line(p, p).let { if (note == null || p.note.isEmpty()) it else Line(TextUtils.concat(it.text, "\n", ctx.getString(R.string.reader_mark_line, p.note)), p.offset, p) } }.ifEmpty { listOf(Line(ctx.getString(R.string.reader_no_marks), null)) }
            2 -> { val timerAt = e?.timerAt?.takeUnless { t -> e.sessionStart?.let { ReaderRules.sameSentence(doc, it.offset, t.offset) } == true }; (listOfNotNull(skipped?.let { Line(eventText(ctx, ctx.resources.getQuantityString(R.plurals.reader_skipped, it.count, it.count), null, name(it.first)), it.first) },
                e?.sessionStart?.let { Line(eventText(ctx, ctx.getString(R.string.reader_session_start, time(it.at)), words(it), name(it.offset)), it.offset) },
                timerAt?.let { Line(eventText(ctx, ctx.getString(R.string.reader_timer_start, time(it.at)), words(it), name(it.offset)), it.offset) },
                e?.slept?.let { Line(eventText(ctx, ctx.getString(R.string.reader_asleep_stop), ReaderRules.firstWords(doc, it.last), name(it.last)), it.last) }) +
                e?.places.orEmpty().asReversed().distinctBy { it.offset }
                    .filter { p -> listOfNotNull(e?.sessionStart?.offset, timerAt?.offset, e?.slept?.last).none { ReaderRules.sameSentence(doc, it, p.offset) } }.map { line(it) }).ifEmpty { listOf(Line(ctx.getString(R.string.reader_no_places), null)) } }
            else -> ReaderRules.tocRows(chapters, shut).map { i -> Line(ReaderRules.chapterName(chapters, i) { ctx.getString(R.string.reader_chapter_n, it) }, chapters[i].start, chapter = i) } + if (chapters.size > 1 || !splits) emptyList() else listOf(Line(ctx.getString(R.string.reader_heads_hint), null))
        }
        order.visibility = if (tabs.selectedTabPosition == 1 && e?.bookmarks.orEmpty().size > 1) View.VISIBLE else View.GONE
        order.text = ctx.getString(R.string.marks_order, ctx.getString(prefs.markOrder.label).replaceFirstChar { it.lowercase(ctx.uiLocale) })
        foldAll.visibility = if (tabs.selectedTabPosition == 0 && holders.isNotEmpty()) View.VISIBLE else View.GONE
        foldAll.setText(if (prefs.tocFolded) R.string.reader_unfold_all else R.string.reader_fold_all)
    }

    /** Свернуть или развернуть главу в строке [i]. Меняются только строки под ней: фокус чтеца остается на месте. */
    private fun fold(i: Int) {
        val c = lines.getOrNull(i)?.chapter ?: return; val was = lines.size
        if (!shut.remove(c)) shut += c
        build()
        list.adapter!!.run { (lines.size - was).let { if (it > 0) notifyItemRangeInserted(i + 1, it) else notifyItemRangeRemoved(i + 1, -it) }; notifyItemChanged(i) }
    }

    /** Номера страниц уточнились. Меняются на месте: перерисованная строка увела бы фокус чтеца. */
    fun pages() {
        if (tabs.selectedTabPosition != 0) return
        for (v in list.children) (list.getChildViewHolder(v) as Adapter.VH).let { h -> h.bindingAdapterPosition.let { i -> lines.getOrNull(i)?.let { (list.adapter as Adapter).number(h, it, i == here()) } } }
    }

    private fun askOrder() = PopupMenu(UiLook.menu(ctx), order).run {
        for (o in MarkOrder.entries) menu.add(1, 0, 0, ctx.getString(o.label)).setChecked(o == prefs.markOrder).setOnMenuItemClickListener { prefs.markOrder = o; fill(); list.scrollToPosition(0); true }
        menu.setGroupCheckable(1, true, true)
        show(); dimPopup(prefs)
    }

    /** Слов нет в записи о своем тексте (OwnText): они берутся из него самого. */
    private fun words(p: Place) = p.words.ifEmpty { ReaderRules.para(doc, p.offset).let { PlayerRules.words(it.text, p.offset - it.start) } }
        .ifEmpty { ctx.getString(R.string.book_illustration) }
    private fun line(p: Place, mark: Place? = null) = Line(eventText(ctx, null, words(p), name(p.offset) + " · " + BooksActivity.day(ctx, p.at) + ", " + time(p.at)), p.offset, mark)
    private fun time(at: Long) = DateFormat.getTimeFormat(ctx).format(Date(at))

    /** Чтение перешло в другую главу ([chapter] - номер), [text] - "Где я" на этот момент. Внутри главы строка не меняется:
     * иначе чтец объявлял бы каждую страницу и минуту. */
    fun update(text: () -> String?, chapter: Int) {
        if (chapter == current) return
        where.text = text()
        val first = current < 0; val old = here()
        current = chapter
        val opened = shut.removeAll(ReaderRules.tocPath(chapters, chapter))   // текущая глава видна и в свернутом списке
        if (tabs.selectedTabPosition != 0) return
        if (opened) fill() else { list.adapter!!.notifyItemChanged(here()); if (old >= 0) list.adapter!!.notifyItemChanged(old) }
        if (!first) return
        // открыли: текущая глава видна (вместе с парой прежних, если есть место), фокус чтеца на ней
        (list.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(top(), 0)
        focus(here())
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
        inner class VH(v: View) : RecyclerView.ViewHolder(v) { val line: TextView = v.findViewById(R.id.line); val page: TextView = v.findViewById(R.id.linePage); val dim = page.textColors; val ink = line.textColors; val note: View = v.findViewById(R.id.note); val remove: View = v.findViewById(R.id.remove); val fold: View = v.findViewById(R.id.fold) }
        override fun getItemCount() = lines.size
        override fun onCreateViewHolder(parent: ViewGroup, type: Int) = VH(LayoutInflater.from(ctx).inflate(R.layout.item_place, parent, false))
        /** Страница главы справа и место под нее в строке. */
        fun number(h: VH, l: Line, here: Boolean) = h.page.run {
            val n = if (l.chapter < 0) null else page(chapters[l.chapter].start); val dp = resources.displayMetrics.density
            val end = ((if (l.chapter in holders) 8 else 24) * dp).toInt()
            text = n; visibility = if (n == null) View.GONE else View.VISIBLE
            setPaddingRelative(0, 0, end, 0); setTextColor(if (here) h.line.textColors else h.dim)
            h.line.setPaddingRelative(h.line.paddingStart, h.line.paddingTop, end + if (n == null) 0 else (paint.measureText(n) + 12 * dp).toInt(), h.line.paddingBottom)
            h.line.contentDescription = n?.let { "${l.text}, " + ctx.getString(R.string.reader_toc_page, it.removePrefix("≈")) }
        }
        override fun onBindViewHolder(h: VH, i: Int) {
            val l = lines[i]
            val here = tabs.selectedTabPosition == 0 && i == here()
            h.line.run {
                text = l.text
                setTypeface(null, if (here) Typeface.BOLD else Typeface.NORMAL)
                setBackgroundResource(if (here) R.drawable.bg_here else R.drawable.bg_line)
                if (here) setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSecondaryContainer)) else setTextColor(h.ink)   // пара к bg_here: при высоком контрасте он темный
                val holds = l.chapter in holders; val closed = l.chapter in shut
                say(listOfNotNull(if (here) ctx.getString(R.string.reader_now_here) else null, if (holds) ctx.getString(if (closed) R.string.state_collapsed else R.string.state_expanded) else null).joinToString(", ").ifEmpty { null })
                val level = if (l.chapter < 0) 0 else chapters[l.chapter].level.coerceIn(0, 4)   // глубже отступ съел бы название
                val dp = resources.displayMetrics.density; setPaddingRelative(((24 + 16 * level) * dp).toInt(), paddingTop, paddingEnd, paddingBottom)
                clearActions()
                h.fold.visibility = if (holds) View.VISIBLE else View.GONE
                if (holds) ctx.getString(if (closed) R.string.reader_unfold else R.string.reader_fold).let { name ->
                    val turn = { h.bindingAdapterPosition.let { if (it >= 0) fold(it) } }
                    action(name, turn); h.fold.contentDescription = name; h.fold.tip(); h.fold.rotation = if (closed) 0f else 180f
                    h.fold.setOnClickListener { turn() }
                }
                clickLabel(if (l.offset == null) null else ctx.getString(if (tabs.selectedTabPosition == 0) R.string.reader_go_chapter else R.string.reader_go_place))
                setOnClickListener { l.offset?.let { go(it); dialog.dismiss() } }
                isClickable = l.offset != null
            }
            number(h, l, here)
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
