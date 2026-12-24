package ru.kost.ruvoice.reader

import android.content.Context
import android.content.DialogInterface
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import ru.kost.ruvoice.DictClean
import ru.kost.ruvoice.Dicts
import ru.kost.ruvoice.Prefs
import ru.kost.ruvoice.R
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.clickLabel
import java.util.concurrent.Executors

/** Повторы своего списка [list]: точные, соперники и строки, без которых читается так же ([DictClean]). Убрать разом можно только точные, это
 * делает [clean] (список, его текст при проверке, номера строк); само окно ничего не пишет. Нажатая строка уходит в [open] ключом. Первые две
 * группы видны сразу, третью считает на потоке низкого приоритета; закрыли окно - бросает. */
class RepeatsDialog(private val ctx: Context, private val kind: Dicts.Kind, private val list: String, private val open: (String) -> Unit,
                    private val clean: (String, String, Set<Int>) -> Unit) {
    /** [key] null - заголовок группы ([head]) или пояснение. Текст - когда покажут: строк бывают десятки тысяч. */
    private class Row(val key: String?, val head: Boolean = false, val text: () -> CharSequence)

    private val view = LayoutInflater.from(ctx).inflate(R.layout.dialog_search, null)
    private val found: TextView = view.findViewById(R.id.found)
    private val hits: RecyclerView = view.findViewById(R.id.hits)
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { r -> Thread({ Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND); r.run() }, "dict-repeats") }
    @Volatile private var closed = false
    private var rows = emptyList<Row>()
    private val leaving = object : DefaultLifecycleObserver { override fun onDestroy(owner: LifecycleOwner) = dialog.dismiss() }
    val dialog: AlertDialog

    init {
        view.findViewById<View>(R.id.queryBox).visibility = View.GONE
        hits.layoutManager = LinearLayoutManager(ctx); hits.adapter = Adapter()
        (ctx as? LifecycleOwner)?.lifecycle?.addObserver(leaving)
        dialog = MaterialAlertDialogBuilder(ctx).setTitle(R.string.repeats_title).setView(view).setPositiveButton(R.string.repeats_remove, null).setNegativeButton(R.string.close, null)
            .setOnDismissListener { closed = true; io.shutdown(); (ctx as? LifecycleOwner)?.lifecycle?.removeObserver(leaving) }.show()
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).visibility = View.GONE
        found.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_NONE   // проценты чтецу не диктовать, только итог
        found.setText(R.string.repeats_wait)
        io.execute { try { count() } catch (e: Throwable) { Log.w("RuVoice", "повторы списка: ${e.javaClass.simpleName}"); post { done(R.string.homos_failed) } } }
    }

    private fun post(f: () -> Unit) { main.post { if (dialog.isShowing) f() } }
    private fun done(text: Int) { found.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE; found.setText(text) }

    private fun count() {
        val text = synchronized(Dicts.writing) { Dicts.file(ctx.filesDir, kind, list).readText() }; val lines = text.split('\n').map { it.removeSuffix("\r") }
        val f = DictClean.find(kind, lines) { closed } ?: return
        post { show(text, lines, f) }
        val r = runCatching { idle(text, lines, f) }.onFailure { Log.w("RuVoice", "лишние строки: ${it.javaClass.simpleName}") }
        val same = r.getOrNull()
        post {
            if (same != null) { rows = rows + group(R.string.repeats_idle, same.size, listOf(Row(null) { ctx.getString(R.string.repeats_idle_hint) }) + same.map { i -> Row(Dicts.key(kind, lines[i])) { ctx.rowText(kind, lines[i]) } }); hits.adapter!!.notifyDataSetChanged() }
            done(if (r.isFailure) R.string.repeats_failed else if (same == null) R.string.repeats_off else if (rows.isEmpty()) R.string.repeats_none else R.string.repeats_done)
        }
    }

    /** Строки, без которых читается так же; null - список выключен или окно закрыли. */
    private fun idle(text: String, lines: List<String>, f: DictClean.Found): List<Int>? {
        val doc = BookDoc("", "", "ru", emptyList(), emptyMap(), null); val now = BookWhy(ctx, doc, emptyList(), emptyList())
        var from = 0; var last = -1
        return DictClean.idle(f.acting.filterTo(LinkedHashSet()) { DictClean.sample(kind, lines[it]) != null }) { s ->
            // точные повторы - вместе с ними: иначе вместо строки сработала бы ее копия
            val lists = Prefs(ctx).tried(kind, list, now.lang) { DictClean.without(text, s + f.extra) } ?: return@idle null
            val bare = BookWhy(ctx, doc, emptyList(), emptyList(), lists = lists); var n = 0
            val ok = s.filterTo(LinkedHashSet()) { i ->
                if (closed) return@idle null
                val p = from + (100 - from) * n++ / 2 / s.size   // сколько будет кругов, заранее неизвестно: каждому половина остатка
                if (p != last) { last = p; post { found.text = ctx.getString(R.string.repeats_counting, p) } }
                now.same(bare, DictClean.sample(kind, lines[i])!!) { closed }
            }
            from += (100 - from) / 2
            ok.takeIf { !closed }
        }?.sorted()
    }

    private fun group(title: Int, n: Int, all: List<Row>) = if (n == 0) emptyList() else listOf(Row(null, true) { ctx.getString(title, n) }) + all

    private fun show(text: String, lines: List<String>, f: DictClean.Found) {
        fun said(i: Int) = ctx.rowText(kind, lines[i])
        rows = group(R.string.repeats_exact, f.extra.size, f.repeats.map { r -> Row(Dicts.key(kind, lines[r.keep])) { ctx.getString(R.string.repeats_exact_row, said(r.keep), r.extra.size) } }) +
            group(R.string.repeats_rivals, f.rivals.size, f.rivals.map { r -> Row(Dicts.key(kind, lines[r.wins])) { ctx.getString(R.string.repeats_rival_row, said(r.wins), r.idle.joinToString("; ", transform = ::said)) } })
        hits.adapter!!.notifyDataSetChanged()
        found.text = ctx.getString(R.string.repeats_counting, 0)
        if (f.extra.isNotEmpty()) dialog.getButton(DialogInterface.BUTTON_POSITIVE).run {
            setText(ctx.getString(R.string.repeats_remove, f.extra.size)); visibility = View.VISIBLE
            setOnClickListener { dialog.dismiss(); clean(list, text, f.extra) }
        }
    }

    private inner class Adapter : RecyclerView.Adapter<Adapter.VH>() {
        inner class VH(val line: TextView) : RecyclerView.ViewHolder(line)
        override fun getItemCount() = rows.size
        override fun onCreateViewHolder(parent: ViewGroup, type: Int) = VH(LayoutInflater.from(ctx).inflate(R.layout.item_line, parent, false) as TextView)
        override fun onBindViewHolder(h: VH, i: Int) = h.line.run {
            val r = rows[i]
            text = r.text(); setTypeface(null, if (r.head) Typeface.BOLD else Typeface.NORMAL); ViewCompat.setAccessibilityHeading(this, r.head)
            clickLabel(if (r.key == null) null else ctx.getString(R.string.repeats_open))
            setOnClickListener(r.key?.let { k -> View.OnClickListener { dialog.dismiss(); open(k) } }); isClickable = r.key != null
        }
    }
}
