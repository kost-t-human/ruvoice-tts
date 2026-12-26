package ru.kost.ruvoice.reader

import android.content.Context
import android.content.DialogInterface
import android.graphics.Typeface
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.text.SpannableStringBuilder
import android.text.style.StyleSpan
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.VisibleForTesting
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import ru.kost.ruvoice.Dicts
import ru.kost.ruvoice.EnglishProxy
import ru.kost.ruvoice.Lists
import ru.kost.ruvoice.Prefs
import ru.kost.ruvoice.R
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.dictLabel
import ru.kost.ruvoice.player.BookFiles
import ru.kost.ruvoice.player.ParaEdit
import ru.kost.ruvoice.player.PlayerPrefs
import ru.kost.ruvoice.player.PlayerService
import ru.kost.ruvoice.player.SkipRule
import ru.kost.ruvoice.text.Signs
import java.util.concurrent.Executors

/** Что изменит правка строки, пока она не записана: места текущей главы открытой книги, а без нее - последней открытой, "было" и "станет", то и
 * другое можно послушать. Правка - [change]: из текста списка [list] вида [kind] новый (зовется не на главном потоке); ни список, ни чтение
 * книги она до [save] не трогает. [at] - место открытой книги, чья глава проверяется, без него - где чтение; [edits] - ее правки после записи.
 * Кнопка [button] записывает ([save]), ждать счета не обязательно. Считает на потоке низкого приоритета, закрыли окно - бросает. */
class ChangesDialog(private val ctx: Context, private val kind: Dicts.Kind, private val list: String, button: Int, private val change: (String) -> String,
                    private val at: Int? = null, private val edits: (List<ParaEdit>) -> List<ParaEdit> = { it }, save: () -> Unit) {
    /** Книга, на которой проверяем. */
    private class Where(val doc: BookDoc, val at: Int, val edits: List<ParaEdit>, val skips: List<SkipRule>, val voice: String, val signs: Signs)
    /** [now] null - список выключен. */
    private class Outcome(val where: Where, val chapter: String, val now: Lists?, val all: List<Pair<Change, IntRange>>)

    private val view = LayoutInflater.from(ctx).inflate(R.layout.dialog_search, null)
    private val found: TextView = view.findViewById(R.id.found)
    private val hits: RecyclerView = view.findViewById(R.id.hits)
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { r -> Thread({ Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND); r.run() }, "dict-changes") }
    @Volatile private var closed = false
    private var result: Outcome? = null
    private var rows = emptyList<Pair<Change, IntRange>>()
    private val trial = SoundTrial(ctx, PlayerService::giveWay, PlayerService::goOn, ::quiet)
    @VisibleForTesting internal val sounding get() = trial.loop
    /** Что звучит: номер примера и новое ли чтение. */
    private var sounds: Pair<Int, Boolean>? = null
    private val leaving = object : DefaultLifecycleObserver {
        override fun onStop(owner: LifecycleOwner) = trial.leave()
        override fun onDestroy(owner: LifecycleOwner) = dialog.dismiss()   // поворот: счет дальше не нужен
    }
    val dialog: AlertDialog

    init {
        view.findViewById<View>(R.id.queryBox).visibility = View.GONE
        hits.layoutManager = LinearLayoutManager(ctx); hits.adapter = Adapter()
        (ctx as? LifecycleOwner)?.lifecycle?.addObserver(leaving)
        dialog = MaterialAlertDialogBuilder(ctx).setTitle(R.string.changes_title).setView(view).setPositiveButton(button) { _, _ -> save() }.setNegativeButton(R.string.close, null)
            .setOnDismissListener { closed = true; io.shutdown(); (ctx as? LifecycleOwner)?.lifecycle?.removeObserver(leaving); trial.close(); trial.goOn() }.show()
        found.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_NONE   // проценты чтецу не диктовать, только итог
        found.text = ctx.getString(R.string.changes_counting, 0)
        val open = PlayerService.openUri?.let { u -> PlayerService.doc(u)?.let { Triple(u, it, PlayerService.openAt) } }
        io.execute {
            val r = runCatching { where(open)?.let(::count) }.onFailure { Log.w("RuVoice", "что изменится: ${it.javaClass.simpleName}") }   // в сообщении исключения бывает текст книги
            main.post { if (dialog.isShowing) show(r) }
        }
    }

    private fun where(open: Triple<String, BookDoc, Int>?): Where? {
        val app = ctx.applicationContext; val store = PlayerService.store(app)
        if (open != null) return store.get(open.first).let { Where(open.second, at ?: open.third, it?.edits.orEmpty(), PlayerService.mute, PlayerService.ownVoice, PlayerService.signs) }
        val e = store.last() ?: return null
        return Where(BookFiles.load(app, Uri.parse(e.uri), e.title).also { it.close() }.doc.takeIf { it.length > 0 } ?: return null, e.position, e.edits, e.skips, e.voice, e.signs)
    }

    private fun count(w: Where): Outcome {
        val toc = ReaderRules.toc(w.doc); val i = ReaderRules.tocIndex(toc, w.at)
        val chapter = toc[i].start until (toc.getOrNull(i + 1)?.start ?: w.doc.length)
        val name = ReaderRules.chapterName(toc, i) { ctx.getString(R.string.reader_chapter_n, it) }
        val was = BookWhy(ctx, w.doc, w.edits, w.skips, w.voice, w.signs)
        val lists = Prefs(ctx).let { it.tried(kind, list, was.lang, split = EnglishProxy.reader(ctx, it, true) != null, change) } ?: return Outcome(w, name, null, emptyList())
        val all = was.changes(BookWhy(ctx, w.doc, edits(w.edits), w.skips, w.voice, w.signs, lists), chapter, { p -> main.post { if (result == null && dialog.isShowing) found.text = ctx.getString(R.string.changes_counting, p) } }) { closed }
        return Outcome(w, name, lists, all.orEmpty())
    }

    private fun show(r: Result<Outcome?>) {
        found.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        val got = r.getOrNull()
        if (got == null) { found.setText(if (r.isFailure) R.string.homos_failed else R.string.changes_no_book); return }
        result = got; rows = Compare.examples(got.all, SHOWN) { it.first }
        val n = got.all.size
        found.text = if (got.now == null) ctx.getString(R.string.changes_off, ctx.dictLabel(list)) else (got.where.doc.title.trim().let { if (it.isEmpty()) ctx.getString(R.string.changes_where_chapter, got.chapter) else ctx.getString(R.string.changes_where, got.chapter, it) }) + "\n" +
            (if (n == 0) ctx.getString(R.string.changes_none) else ctx.resources.getQuantityString(R.plurals.changes_places, n, n) + if (n > rows.size) " " + ctx.getString(R.string.changes_first, rows.size) else "")
        hits.adapter!!.notifyDataSetChanged()
    }

    /** "Было: Дверь на з+амок закрыли", само место жирным. */
    private fun line(label: Int, s: Said): CharSequence {
        val b = SpannableStringBuilder(ctx.getString(label)).append(" ")
        if (s.before.isNotEmpty()) b.append(accents(s.before)).append(" ")
        b.append(if (s.text.isEmpty()) ctx.getString(R.string.changes_silent) else accents(s.text), StyleSpan(Typeface.BOLD), 0)
        return if (s.after.isEmpty()) b else b.append(" ").append(accents(s.after))
    }

    private fun quiet() { sounds?.let { sounds = null; hits.adapter!!.notifyItemChanged(it.first, Unit) } }

    /** Предложение книги [i]-го примера, как сейчас или, с [new], по спискам с правкой. */
    private fun listen(i: Int, new: Boolean) {
        PlayerService.awake()
        if (sounds == i to new) { trial.stop(); return }
        trial.silence(); quiet()
        fun trouble(text: Int) = Toast.makeText(ctx, text, Toast.LENGTH_LONG).show()
        if (!trial.take()) { trouble(R.string.reader_trouble_focus); return }
        val r = result!!; val w = r.where; val s = rows[i].second
        val l = trial.reader(w.doc, if (new) edits(w.edits) else w.edits, { w.voice }, lists = if (new) r.now else null, skips = w.skips + PlayerPrefs(ctx).brackets, signs = { w.signs }) { trouble(R.string.reader_trouble_failed) }
        l.stopAt = s.last + 1
        trial.play(l, s.first)
        sounds = i to new; hits.adapter!!.notifyItemChanged(i, Unit)   // кнопка меняется на месте: фокус чтеца с нее не уходит
    }

    private inner class Adapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount() = rows.size
        override fun onCreateViewHolder(parent: ViewGroup, type: Int) = object : RecyclerView.ViewHolder(LayoutInflater.from(ctx).inflate(R.layout.item_homo, parent, false)) {}
        override fun onBindViewHolder(h: RecyclerView.ViewHolder, i: Int) = h.itemView.run {
            val c = rows[i].first
            findViewById<TextView>(R.id.homoText).text = SpannableStringBuilder(line(R.string.changes_was, c.was)).append("\n").append(line(R.string.changes_now, c.now))
            for ((id, new) in listOf(R.id.homoListen to false, R.id.homoGo to true)) findViewById<Button>(id).run {
                setText(if (sounds == i to new) R.string.stop else if (new) R.string.changes_listen_now else R.string.changes_listen_was); setOnClickListener { listen(i, new) }
            }
            findViewById<View>(R.id.homoFix).visibility = View.GONE
        }
    }

    private companion object { const val SHOWN = 5 }
}
