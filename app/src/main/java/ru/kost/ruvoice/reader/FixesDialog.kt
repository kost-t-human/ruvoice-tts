package ru.kost.ruvoice.reader

import android.content.Context
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.text.SpannableString
import android.text.style.StyleSpan
import android.util.Log
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.VisibleForTesting
import androidx.appcompat.app.AlertDialog
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import ru.kost.ruvoice.Dicts
import ru.kost.ruvoice.R
import ru.kost.ruvoice.SettingsActivity
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.clickLabel
import ru.kost.ruvoice.dictLabel
import ru.kost.ruvoice.player.ParaEdit
import ru.kost.ruvoice.player.PlayerService
import ru.kost.ruvoice.player.SkipRule
import java.io.IOException
import java.util.concurrent.Executors

/** Правка всей книги, из которой выйдет строка словаря. */
internal val ParaEdit.movable get() = whole && word.isNotEmpty() && word != ParaEdit.UNKNOWN

/** Какие строки своих списков и правки книги сработали в ней и сколько раз, частые сверху: так видна маска, которая задела лишнее.
 * Касание - места в книге, оттуда же строку можно открыть и выключить. Считает книгу целиком на потоке низкого приоритета, закрыли
 * окно - бросает. [go] - перейти к месту, [move] - перенести правки всей книги в словарь, [closed] - окно закрыл человек. */
class FixesDialog(private val ctx: Context, private val doc: BookDoc, private val edits: List<ParaEdit>, private val skips: List<SkipRule>,
                  private val go: (Int) -> Unit, private val move: () -> Unit, closed: () -> Unit) {
    private class Row(val text: CharSequence, val label: Int, val bold: Boolean = false, val run: () -> Unit)

    private val view = LayoutInflater.from(ctx).inflate(R.layout.dialog_search, null)
    private val found: TextView = view.findViewById(R.id.found)
    private val list: RecyclerView = view.findViewById(R.id.hits)
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { r -> Thread({ Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND); r.run() }, "book-fixes") }
    /** Номер счета: прежний бросает работу. */
    @Volatile private var id = 0
    private var rows = emptyList<Row>()
    private var all = emptyList<FixCount>()
    private var off = emptyList<DictRow>()
    /** Строку выключили после счета: другие без нее могли сработать чаще или перестать. */
    private var stale = false
    /** Чьи места показаны, null - сам список. */
    private var open: FixCount? = null
    private var moving = false
    private val mover = if (edits.any { it.movable }) listOf(Row(ctx.getString(R.string.fixes_move), 0, true) { moving = true; dialog.dismiss(); move() }) else emptyList()
    val dialog: AlertDialog

    init {
        view.findViewById<View>(R.id.queryBox).visibility = View.GONE
        list.layoutManager = LinearLayoutManager(ctx); list.adapter = Adapter()
        dialog = MaterialAlertDialogBuilder(ctx).setTitle(R.string.fixes_title).setView(view).setNegativeButton(R.string.close, null)
            .setOnKeyListener { _, k, e -> (k == KeyEvent.KEYCODE_BACK && open != null).also { if (it && e.action == KeyEvent.ACTION_UP) back() } }
            .setOnDismissListener { id++; io.shutdown(); changes?.dialog?.dismiss(); if (!moving) closed() }.show()
        count()
    }

    private fun count() {
        val me = ++id
        found.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_NONE   // проценты чтецу не диктовать, только итог
        found.text = ctx.getString(R.string.fixes_counting, 0); show(mover)
        io.execute {
            // в сообщении исключения бывает текст книги
            val r = runCatching { BookWhy(ctx, doc, edits, skips).run { count({ p -> main.post { if (id == me) found.text = ctx.getString(R.string.fixes_counting, p) } }) { id != me }?.let { it to off() } } }
                .onFailure { Log.w("RuVoice", "исправления книги: ${it.javaClass.simpleName}") }
            main.post {
                if (id != me) return@post
                found.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                r.getOrNull()?.let { all = it.first; off = it.second; stale = false; fixes() } ?: run { found.setText(R.string.fixes_failed) }
            }
        }
    }

    private fun show(new: List<Row>) { rows = new; list.adapter!!.notifyDataSetChanged(); list.scrollToPosition(0) }

    private fun name(f: FixCount) = f.row?.let { ctx.rowText(it.kind, it.line) } ?: ctx.rowText(Dicts.Kind.REPLACE, f.edit)

    /** Сам список; выключенные строки последними, касание включает. */
    private fun fixes() {
        open = null
        found.text = if (stale) ctx.getString(R.string.fixes_done) else if (all.isEmpty()) ctx.getString(R.string.fixes_none) else ctx.resources.getQuantityString(R.plurals.fixes_lines, all.size, all.size)
        // счет толстой книги идет минуты: заново - по просьбе
        show((if (stale) listOf(Row(ctx.getString(R.string.fixes_again), 0, true, ::count)) else emptyList()) + mover + all.map { f ->
            val n = ctx.resources.getQuantityString(R.plurals.fixes_times, f.n, f.n)
            Row(if (f.row == null) ctx.getString(R.string.fixes_edit, name(f), n) else ctx.getString(R.string.fixes_row, name(f), ctx.dictLabel(f.row.list), n), R.string.fixes_places) { places(f) }
        } + off.map { r -> Row(ctx.getString(R.string.fixes_off, ctx.rowText(r.kind, r.line), ctx.dictLabel(r.list)), R.string.why_on) { switch(r, true) } })
    }

    private fun places(f: FixCount) {
        PlayerService.awake()
        open = f
        found.text = name(f) + "\n" + if (f.n > f.at.size) ctx.getString(R.string.fixes_first, f.at.size) else ctx.getString(R.string.fixes_all)
        show(listOf(Row(ctx.getString(R.string.fixes_back), 0, true, ::back)) + f.row?.let { r -> listOf(
            Row(ctx.getString(R.string.why_open), 0, true) { dialog.dismiss(); ctx.startActivity(SettingsActivity.line(ctx, r.kind, r.list, r.line)) },
            Row(ctx.getString(R.string.changes_without), 0, true) { without(r) },
            Row(ctx.getString(R.string.why_off), 0, true) { switch(r, false) }) }.orEmpty() + f.at.map { at ->
            val p = ReaderRules.para(doc, at); val k = at - p.start
            val hit = BookSearch.hit(p, k, Pronounce.wordAt(p.text, k)?.let { it.last + 1 - k } ?: 0)
            Row(SpannableString(hit.snippet).apply { setSpan(StyleSpan(Typeface.BOLD), hit.mark.first, hit.mark.last + 1, 0) }, R.string.reader_go_place) { go(at); dialog.dismiss() }
        })
        focus(0)
    }

    /** Что изменится без строки [r], пока она еще действует. */
    private fun without(r: DictRow) {
        PlayerService.awake()
        changes = ChangesDialog(ctx, r.kind, r.list, R.string.why_off, { t -> t.split('\n').joinToString("\n") { if (it.removeSuffix("\r") == r.line) Dicts.OFF + it else it } }) { switch(r, false) }
    }
    @VisibleForTesting internal var changes: ChangesDialog? = null; private set

    private fun back() { val i = all.indexOf(open); fixes(); if (i >= 0) { val at = (if (stale) i + 1 else i) + mover.size; list.scrollToPosition(at); focus(at) } }

    /** Нажатой строки больше нет: фокус чтеца на ту, что ее заменила. */
    private fun focus(i: Int) { val me = id; list.postDelayed({ if (id == me) list.findViewHolderForAdapterPosition(i)?.itemView?.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null) }, 200) }

    /** Выключить строку или включить снова: книга сразу читает по-новому. Включенная могла и не сработать ни разу - счет заново. */
    private fun switch(row: DictRow, on: Boolean) {
        PlayerService.awake()
        val root = ctx.filesDir
        io.execute {
            val done = try { Dicts.switchLine(root, row.kind, row.list, row.line, on) } catch (e: IOException) { Log.w("RuVoice", "строка списка", e); false }
            main.post {
                if (done) PlayerService.refresh()
                if (!dialog.isShowing) return@post
                if (!done) { Toast.makeText(ctx, R.string.why_failed, Toast.LENGTH_LONG).show(); count(); return@post }
                if (on) { count(); return@post }
                val at = all.indexOfFirst { it.row == row }
                all = all.filter { it.row != row }; off = off + row; stale = true
                fixes(); focus((at + 1 + mover.size).coerceIn(0, rows.lastIndex))
            }
        }
    }

    private inner class Adapter : RecyclerView.Adapter<Adapter.VH>() {
        inner class VH(val line: TextView) : RecyclerView.ViewHolder(line)
        override fun getItemCount() = rows.size
        override fun onCreateViewHolder(parent: ViewGroup, type: Int) = VH(LayoutInflater.from(ctx).inflate(R.layout.item_line, parent, false) as TextView)
        override fun onBindViewHolder(h: VH, i: Int) = h.line.run {
            val r = rows[i]
            setTypeface(null, if (r.bold) Typeface.BOLD else Typeface.NORMAL)
            text = r.text; clickLabel(if (r.label == 0) null else ctx.getString(r.label))
            setOnClickListener { r.run() }
        }
    }
}
