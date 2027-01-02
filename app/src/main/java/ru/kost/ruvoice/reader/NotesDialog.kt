package ru.kost.ruvoice.reader

import android.content.Context
import android.view.LayoutInflater
import android.view.View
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
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.clickLabel
import ru.kost.ruvoice.player.PlayerService

/** Все сноски книги с поиском, открыты у места чтения [from]; касание ведет к метке ([go]). [place] - где она, для человека. */
class NotesDialog(private val ctx: Context, doc: BookDoc, from: Int, tidy: Boolean, private val place: (Int) -> String, private val go: (Int) -> Unit, closed: () -> Unit) {
    private val all = ReaderRules.notes(doc, tidy)
    private var shown = all
    val dialog: AlertDialog

    init {
        val view = LayoutInflater.from(ctx).inflate(R.layout.dialog_search, null)
        view.findViewById<TextInputLayout>(R.id.queryBox).setHint(R.string.notes_find)
        val field = view.findViewById<TextView>(R.id.query); val found = view.findViewById<TextView>(R.id.found)
        val list = view.findViewById<RecyclerView>(R.id.hits)
        list.layoutManager = LinearLayoutManager(ctx); list.adapter = Adapter()
        fun search() {
            PlayerService.awake()
            val q = BookSearch.fold(field.text.toString()).trim()
            shown = if (q.isEmpty()) all else all.filter { q in BookSearch.fold(it.text) }
            list.adapter!!.notifyDataSetChanged(); list.scrollToPosition(if (q.isEmpty()) all.indexOfLast { it.offset <= from }.coerceAtLeast(0) else 0)
            found.text = if (shown.isEmpty()) ctx.getString(R.string.notes_none) else ctx.resources.getQuantityString(R.plurals.notes_count, shown.size, shown.size)
        }
        search()
        val type = Runnable(::search)
        field.doAfterTextChanged { field.removeCallbacks(type); field.postDelayed(type, 300) }
        dialog = MaterialAlertDialogBuilder(ctx).setTitle(R.string.notes_title).setView(view).setNegativeButton(R.string.close, null)
            .setOnDismissListener { field.removeCallbacks(type); closed() }.create()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        dialog.show()
    }

    private inner class Adapter : RecyclerView.Adapter<Adapter.VH>() {
        inner class VH(v: View) : RecyclerView.ViewHolder(v)
        override fun getItemCount() = shown.size
        override fun onCreateViewHolder(parent: ViewGroup, type: Int) = VH(LayoutInflater.from(ctx).inflate(R.layout.item_hit, parent, false))
        override fun onBindViewHolder(h: VH, i: Int) = h.itemView.run {
            val n = shown[i]
            findViewById<TextView>(R.id.hitText).text = n.text; findViewById<TextView>(R.id.hitPlace).text = place(n.offset)
            clickLabel(ctx.getString(R.string.reader_go_place))
            setOnClickListener { go(n.offset); dialog.dismiss() }
        }
    }
}
