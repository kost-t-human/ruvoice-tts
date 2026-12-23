package ru.kost.ruvoice.reader

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import ru.kost.ruvoice.R

/** Другие падежи слова [forms]: какие записать вместе с ним. [play] произносит, [save] записывает слово и отмеченные разом. */
class FormsDialog(private val ctx: Context, private val forms: List<OtherForm>, private val play: (String) -> Unit, save: (List<OtherForm>) -> Unit) {
    private val on = forms.filterTo(HashSet()) { it.doubt == null }
    val dialog: AlertDialog

    init {
        val view = LayoutInflater.from(ctx).inflate(R.layout.dialog_search, null)
        view.findViewById<View>(R.id.queryBox).visibility = View.GONE
        view.findViewById<TextView>(R.id.found).setText(R.string.pron_forms_hint)
        view.findViewById<RecyclerView>(R.id.hits).run { layoutManager = LinearLayoutManager(ctx); adapter = Adapter() }
        dialog = MaterialAlertDialogBuilder(ctx).setTitle(R.string.pron_forms_title).setView(view)
            .setPositiveButton(R.string.save) { _, _ -> save(forms.filter { it in on }) }.setNegativeButton(R.string.cancel, null).show()
    }

    private inner class Adapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount() = forms.size
        override fun onCreateViewHolder(parent: ViewGroup, type: Int) = object : RecyclerView.ViewHolder(LayoutInflater.from(ctx).inflate(R.layout.item_form, parent, false)) {}
        override fun onBindViewHolder(h: RecyclerView.ViewHolder, i: Int) = h.itemView.run {
            val f = forms[i]; val said = accents(f.said)
            val read = if (f.said.replace("+", "").equals(f.word, true)) said else ctx.getString(R.string.replace_row_desc, f.word, said)
            val n = if (f.n == 0) ctx.getString(R.string.pron_forms_absent) else ctx.resources.getQuantityString(R.plurals.pron_forms_times, f.n, f.n)
            findViewById<CheckBox>(R.id.form).run {
                setOnCheckedChangeListener(null)
                text = listOfNotNull(read, n, f.doubt?.let { ctx.getString(when (it) { OtherForm.Doubt.STRESS -> R.string.pron_forms_stress; OtherForm.Doubt.OTHER -> R.string.pron_forms_other; OtherForm.Doubt.OWN -> R.string.pron_forms_own }) }).joinToString("\n")
                isChecked = f in on
                setOnCheckedChangeListener { _, c -> if (c) on += f else on -= f }
            }
            findViewById<View>(R.id.formListen).run { contentDescription = ctx.getString(R.string.pron_forms_listen, said); setOnClickListener { play(f.said) } }
        }
    }
}
