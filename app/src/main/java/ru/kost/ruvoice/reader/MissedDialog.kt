package ru.kost.ruvoice.reader

import android.content.Context
import android.graphics.Typeface
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import ru.kost.ruvoice.R
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.book.BookParser
import ru.kost.ruvoice.clickLabel
import ru.kost.ruvoice.player.BookFiles
import ru.kost.ruvoice.player.PlayerService
import ru.kost.ruvoice.player.RecordLog
import kotlin.concurrent.thread

/** Что осталось непрочитанным в готовых записях книги ([log]): глава и начало предложения. Слов в дневнике нет, они берутся из книги сейчас, поэтому
 * закрытую книгу окно разбирает заново. Касание - место в книге ([go]), строка под местами главы - записать эту главу снова
 * ([record]: книга и место в ней). [closed] - окно закрылось; true - из него что-то выбрали. */
class MissedDialog(private val ctx: Context, private val log: RecordLog, private val go: (Int) -> Unit, private val record: (BookDoc, Int) -> Unit, closed: (Boolean) -> Unit) {
    private class Row(val text: String, val label: Int, val run: () -> Unit)

    private val view = LayoutInflater.from(ctx).inflate(R.layout.dialog_search, null)
    private val found: TextView = view.findViewById(R.id.found)
    private val list: RecyclerView = view.findViewById(R.id.hits)
    private var rows = emptyList<Row>()
    private var chose = false
    val dialog: AlertDialog

    init {
        view.findViewById<View>(R.id.queryBox).visibility = View.GONE
        list.layoutManager = LinearLayoutManager(ctx); list.adapter = Adapter()
        found.setText(R.string.rec_missed_opening)
        val opening = read()
        dialog = MaterialAlertDialogBuilder(ctx).setTitle(ctx.getString(R.string.rec_skipped, log.last.skipped)).setView(view).setNegativeButton(R.string.close, null)
            .setOnDismissListener { opening.interrupt(); closed(chose) }.show()
    }

    private fun read(): Thread {
        val app = ctx.applicationContext; val open = PlayerService.doc(log.head.uri)
        return thread(name = "record-missed") {
            // удалили, закрыли доступ или закрыли окно; в сообщении исключения бывает текст книги
            val doc = runCatching { book(app, open) }.onFailure { Log.w("RuVoice", "пропуски записи: ${it.javaClass.simpleName}") }.getOrNull()
            Handler(Looper.getMainLooper()).post { if (dialog.isShowing) show(doc) }
        }
    }

    /** Книга записи, если она с тех пор та же; [open] - она же, открытая в плеере. */
    private fun book(app: Context, open: BookDoc?): BookDoc? {
        val e = PlayerService.store(app).get(log.head.uri)
        val b = if (open == null) BookFiles.load(app, Uri.parse(log.head.uri), e?.title).also { it.close() } else null
        return (open ?: b!!.doc).takeIf { log.head.content == (b?.content ?: e?.content.orEmpty()) && log.head.parser == BookParser.VERSION }
    }

    private fun show(doc: BookDoc?) {
        if (doc == null) { found.setText(R.string.rec_missed_gone); return }
        val m = log.last; val lost = m.lost.take(SHOWN)
        found.text = listOfNotNull(if (m.skipped > lost.size) ctx.getString(R.string.rec_missed_shown, lost.size, m.skipped) else null, ctx.getString(R.string.rec_missed_hint)).joinToString("\n")
        val chapters = ReaderRules.toc(doc)
        rows = lost.map { it.first }.groupBy { ReaderRules.tocIndex(chapters, it) }.flatMap { (i, places) ->
            val name = ReaderRules.chapterName(chapters, i) { ctx.getString(R.string.reader_chapter_n, it) }
            places.map { at -> Row(name + "\n" + ReaderRules.firstWords(doc, at), R.string.reader_go_place) { pick { go(at) } } } +
                Row(ctx.getString(R.string.rec_missed_again, name), 0) { pick { record(doc, places[0]) } }
        }
        list.adapter!!.notifyDataSetChanged()
    }
    private fun pick(what: () -> Unit) { chose = true; dialog.dismiss(); what() }
    private companion object { const val SHOWN = 200 }

    private inner class Adapter : RecyclerView.Adapter<Adapter.VH>() {
        inner class VH(val line: TextView) : RecyclerView.ViewHolder(line)
        override fun getItemCount() = rows.size
        override fun onCreateViewHolder(parent: ViewGroup, type: Int) = VH(LayoutInflater.from(ctx).inflate(R.layout.item_line, parent, false) as TextView)
        override fun onBindViewHolder(h: VH, i: Int) = h.line.run {
            val r = rows[i]
            setTypeface(null, if (r.label == 0) Typeface.BOLD else Typeface.NORMAL)
            text = r.text; clickLabel(if (r.label == 0) null else ctx.getString(r.label))
            setOnClickListener { r.run() }
        }
    }
}
