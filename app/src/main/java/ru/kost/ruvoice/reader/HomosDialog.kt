package ru.kost.ruvoice.reader

import android.content.Context
import android.content.DialogInterface
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.text.SpannableStringBuilder
import android.text.style.StyleSpan
import android.util.Log
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import ru.kost.ruvoice.R
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.clickLabel
import ru.kost.ruvoice.player.PlayerPrefs
import ru.kost.ruvoice.player.ParaEdit
import ru.kost.ruvoice.player.PlayerService
import ru.kost.ruvoice.player.SkipRule
import java.util.concurrent.Executors

/** Омографы главы [name] с местами [at]: слова, внутри - предложения и чтение, которое выбрал движок. Сам ничего не исправляет. Ищет на
 * потоке низкого приоритета, закрыли окно - бросает. [trial] - звук поверх книги, [go] - перейти к месту, [fix] - окно "Как читать"
 * поверх этого, потом правки книги заново; [closed] - окно закрылось. */
class HomosDialog(private val ctx: Context, private val doc: BookDoc, private val name: String, private val at: IntRange, private var edits: List<ParaEdit>,
                  private val skips: List<SkipRule>, trial: (stopped: () -> Unit) -> SoundTrial, private val go: (Int) -> Unit,
                  private val fix: (Pronounce, List<ParaEdit>, then: (List<ParaEdit>) -> Unit) -> Unit, closed: () -> Unit) {
    /** Строка списка или, с [homo], предложение с кнопками. */
    private class Row(val text: CharSequence, val label: Int = 0, val homo: Homo? = null, val run: () -> Unit = {})

    private val view = LayoutInflater.from(ctx).inflate(R.layout.dialog_search, null)
    private val found: TextView = view.findViewById(R.id.found)
    private val list: RecyclerView = view.findViewById(R.id.hits)
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { r -> Thread({ Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND); r.run() }, "book-homos") }
    /** Номер поиска: прежний бросает работу. */
    @Volatile private var id = 0
    private var rows = emptyList<Row>()
    private var all = emptyList<HomoWord>()
    /** Чьи предложения показаны, null - список слов. */
    private var open: String? = null
    private val trial = trial(::quiet)
    /** Чье предложение звучит. */
    private var sounds: Homo? = null
    val dialog: AlertDialog

    init {
        view.findViewById<View>(R.id.queryBox).visibility = View.GONE
        list.layoutManager = LinearLayoutManager(ctx); list.adapter = Adapter()
        dialog = MaterialAlertDialogBuilder(ctx).setTitle(R.string.homos_title).setView(view).setNegativeButton(R.string.cancel, null)
            .setOnKeyListener { _, k, e -> (k == KeyEvent.KEYCODE_BACK && open != null).also { if (it && e.action == KeyEvent.ACTION_UP) back() } }
            .setOnDismissListener { id++; io.shutdown(); this.trial.close(); this.trial.goOn(); closed() }.show()
        found.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_NONE   // проценты чтецу не диктовать, только итог
        found.text = ctx.getString(R.string.homos_counting, 0)
        search(null) { r ->
            if (r == null) found.setText(R.string.homos_voice) else { all = HomoWord.of(r); words() }
        }
    }

    /** Найти в главе все омографы или одно слово [only]. В [then] null - голос не русский. */
    private fun search(only: String?, then: (List<Homo>?) -> Unit) {
        val me = ++id; val edits = edits
        io.execute {
            val r = runCatching { BookWhy(ctx, doc, edits, skips).run {
                if (hasHomos) homos(at, only, { p -> if (only == null) main.post { if (id == me) found.text = ctx.getString(R.string.homos_counting, p) } }) { id != me } else null
            } }.onFailure { Log.w("RuVoice", "омографы главы: ${it.javaClass.simpleName}") }   // в сообщении исключения бывает текст книги
            main.post {
                if (id != me) return@post
                found.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                dialog.getButton(DialogInterface.BUTTON_NEGATIVE).setText(R.string.close)
                if (r.isSuccess) then(r.getOrNull()) else found.setText(R.string.homos_failed)
            }
        }
    }

    private fun show(new: List<Row>) { rows = new; list.adapter!!.notifyDataSetChanged(); list.scrollToPosition(0) }

    private fun said(s: String?) = s?.let(::accents) ?: ctx.getString(R.string.why_unknown)

    private fun words() {
        open = null
        found.text = ctx.getString(if (all.isEmpty()) R.string.homos_none else R.string.homos_intro, name)
        show(all.map { w -> Row(ctx.getString(R.string.homos_word, w.word, w.readings.joinToString("; ") { (s, n) ->
            ctx.getString(R.string.homos_reading, said(s), ctx.resources.getQuantityString(R.plurals.fixes_times, n, n)) }), R.string.homos_open) { places(w); focus(0) } })
    }

    private fun places(w: HomoWord) {
        PlayerService.awake()
        open = w.word
        found.text = if (w.readings.size > 1) ctx.getString(R.string.homos_places, w.word) else w.word
        show(listOf(Row(ctx.getString(R.string.homos_back), run = ::back)) + w.places.map { h ->
            val s = h.sentence.first; val text = SpannableStringBuilder(ReaderRules.para(doc, h.at).let { it.text.substring(s - it.start, h.sentence.last + 1 - it.start) }.trimEnd())
            text.setSpan(StyleSpan(Typeface.BOLD), h.at - s, h.end - s, 0)
            Row(text.append("\n").append(ctx.getString(R.string.homos_said, said(h.said))), homo = h)
        })
    }

    private fun back() {
        val i = all.indexOfFirst { it.word == open }
        trial.stop(); words()
        if (i >= 0) { list.scrollToPosition(i); focus(i) }
    }

    /** Нажатой строки больше нет: фокус чтеца на ту, что ее заменила. */
    private fun focus(i: Int) { val me = id; list.postDelayed({ if (id == me) list.findViewHolderForAdapterPosition(i)?.itemView?.run { (findViewById<View>(R.id.homoText) ?: this).performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null) } }, 200) }

    /** Кнопка предложения [h] меняется на месте: фокус чтеца с нее не уходит. */
    private fun button(h: Homo) { val i = rows.indexOfFirst { it.homo === h }; if (i >= 0) list.adapter!!.notifyItemChanged(i, Unit) }
    private fun quiet() { sounds?.let { sounds = null; button(it) } }

    private fun listen(h: Homo) {
        PlayerService.awake()
        if (sounds === h) { trial.stop(); return }
        trial.silence(); quiet()
        fun trouble(text: Int) = Toast.makeText(ctx, text, Toast.LENGTH_LONG).show()
        if (!trial.take()) { trouble(R.string.reader_trouble_focus); return }
        val l = trial.reader(doc, edits, skips = skips + PlayerPrefs(ctx).brackets) { trouble(R.string.reader_trouble_failed) }
        l.stopAt = h.sentence.last + 1
        trial.play(l, h.sentence.first)
        sounds = h; button(h)
    }

    /** Звук отдать: окно правки слушает само, а книгу продолжит это окно. */
    private fun edit(h: Homo) {
        PlayerService.awake()
        trial.stop(); trial.close()
        val p = ReaderRules.para(doc, h.at); val word = open
        fix(Pronounce(p, h.at - p.start until h.end - p.start), edits) { new ->
            if (!dialog.isShowing) return@fix
            edits = new
            search(word) { r ->
                val w = HomoWord.of(r.orEmpty()).firstOrNull()
                all = all.mapNotNull { if (it.word == word) w else it }
                if (open != word) { if (open == null) words() }   // пока искали, вернулись к списку или открыли другое слово
                else if (w == null) words() else { places(w); val i = rows.indexOfFirst { it.homo?.at == h.at }.coerceAtLeast(0); list.scrollToPosition(i); focus(i) }
            }
        }
    }

    private inner class Adapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount() = rows.size
        override fun getItemViewType(i: Int) = if (rows[i].homo == null) R.layout.item_line else R.layout.item_homo
        override fun onCreateViewHolder(parent: ViewGroup, type: Int) = object : RecyclerView.ViewHolder(LayoutInflater.from(ctx).inflate(type, parent, false)) {}
        override fun onBindViewHolder(h: RecyclerView.ViewHolder, i: Int) {
            val r = rows[i]
            if (r.homo == null) (h.itemView as TextView).run {
                setTypeface(null, if (r.label == 0) Typeface.BOLD else Typeface.NORMAL)
                text = r.text; clickLabel(if (r.label == 0) null else ctx.getString(r.label)); setOnClickListener { r.run() }
            } else h.itemView.run {
                findViewById<TextView>(R.id.homoText).text = r.text
                findViewById<Button>(R.id.homoListen).run { setText(if (sounds === r.homo) R.string.stop else R.string.homos_listen); setOnClickListener { listen(r.homo) } }
                findViewById<View>(R.id.homoGo).setOnClickListener { go(r.homo.at); dialog.dismiss() }
                findViewById<View>(R.id.homoFix).setOnClickListener { edit(r.homo) }
            }
        }
    }
}
