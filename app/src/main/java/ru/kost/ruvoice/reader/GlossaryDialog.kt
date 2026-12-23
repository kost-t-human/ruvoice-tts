package ru.kost.ruvoice.reader

import android.content.Context
import android.graphics.Typeface
import android.text.SpannableString
import android.text.style.StyleSpan
import android.view.LayoutInflater
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.widget.doAfterTextChanged
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputLayout
import ru.kost.ruvoice.R
import ru.kost.ruvoice.book.Term
import ru.kost.ruvoice.player.PlayerService

/** Словарик книги с поиском; [word] - сразу искать это слово. Клавиатура сама не открывается: сначала сам список. */
class GlossaryDialog(private val ctx: Context, private val all: List<Term>, word: String = "", closed: () -> Unit) {
    private var shown = emptyList<Term>()
    val dialog: AlertDialog

    init {
        val view = LayoutInflater.from(ctx).inflate(R.layout.dialog_search, null)
        view.findViewById<TextInputLayout>(R.id.queryBox).setHint(R.string.reader_term)
        val field = view.findViewById<TextView>(R.id.query); val found = view.findViewById<TextView>(R.id.found)
        val list = view.findViewById<RecyclerView>(R.id.hits)
        list.layoutManager = LinearLayoutManager(ctx); list.adapter = Adapter()
        fun search() {
            PlayerService.awake()
            shown = ReaderRules.terms(all, field.text.toString())
            list.adapter!!.notifyDataSetChanged(); list.scrollToPosition(0)
            found.text = if (shown.isEmpty()) ctx.getString(R.string.reader_terms_none) else ctx.resources.getQuantityString(R.plurals.reader_terms, shown.size, shown.size)
        }
        field.text = word; search()
        val type = Runnable(::search)
        field.doAfterTextChanged { field.removeCallbacks(type); field.postDelayed(type, 300) }
        dialog = MaterialAlertDialogBuilder(ctx).setTitle(R.string.reader_glossary).setView(view).setNegativeButton(R.string.close, null)
            .setOnDismissListener { field.removeCallbacks(type); closed() }.create()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        dialog.show()
    }

    private inner class Adapter : RecyclerView.Adapter<Adapter.VH>() {
        inner class VH(val line: TextView) : RecyclerView.ViewHolder(line)
        override fun getItemCount() = shown.size
        override fun onCreateViewHolder(parent: ViewGroup, type: Int) = VH(LayoutInflater.from(ctx).inflate(R.layout.item_line, parent, false) as TextView)
        override fun onBindViewHolder(h: VH, i: Int) = shown[i].let { t ->
            h.line.text = SpannableString("${t.word}\n${t.text}").apply { setSpan(StyleSpan(Typeface.BOLD), 0, t.word.length, 0) }
        }
    }
}
