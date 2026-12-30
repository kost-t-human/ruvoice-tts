package ru.kost.ruvoice.reader

import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.ImageView
import android.widget.ListView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import ru.kost.ruvoice.R
import ru.kost.ruvoice.book.ArchiveTree
import ru.kost.ruvoice.book.BookFormats
import ru.kost.ruvoice.player.PlayerRules
import kotlin.math.roundToInt

/** Какую книгу архива открыть. Есть папки - по ним ходят, "Назад" ведет на уровень выше; книг больше [MANY] - есть поиск по имени.
 * [at] - где стояли до поворота, [moved] - перешли. [unpack] получает папку, которую распаковать. Закрыли - [closed]. */
class ArchiveDialog(private val a: AppCompatActivity, private val books: BookFormats.Books, at: List<String>?, private val moved: (List<String>) -> Unit,
                    private val open: (path: String) -> Unit, unpack: (List<String>) -> Unit, closed: () -> Unit) {
    /** Папка [dir] или книга [book]. */
    private class Row(val name: String, val about: String, val icon: Int, val dir: List<String>? = null, val book: Int = -1)

    private val tree = ArchiveTree(books.items.map { it.path })
    private var dir = at ?: tree.root
    private val view = LayoutInflater.from(MaterialAlertDialogBuilder(a).context).inflate(R.layout.dialog_archive, null)
    private val field: TextView = view.findViewById(R.id.query)
    private val list: ListView = view.findViewById(R.id.hits)
    private val rows = object : ArrayAdapter<Row>(view.context, R.layout.row_archive, android.R.id.text1, ArrayList()) {
        override fun getView(i: Int, old: View?, parent: ViewGroup) = super.getView(i, old, parent).also { v ->
            val r = getItem(i)!!
            v.findViewById<TextView>(android.R.id.text1).text = r.name
            v.findViewById<TextView>(android.R.id.text2).run { text = r.about; isVisible = r.about.isNotEmpty() }
            v.findViewById<ImageView>(R.id.icon).run { isVisible = r.icon != 0; if (r.icon != 0) setImageResource(r.icon) }
            v.contentDescription = listOf(r.name, r.about).filter { it.isNotEmpty() }.joinToString(", ")
        }
    }
    private val up = object : OnBackPressedCallback(false) { override fun handleOnBackPressed() { if (field.text.isNotEmpty()) field.text = "" else go(dir.dropLast(1)) } }
    val dialog: AlertDialog

    init {
        if (books.skipped.isNotEmpty()) list.addFooterView(TextView(view.context).apply {
            text = a.getString(R.string.book_skipped, books.skipped.size)
            val d = resources.displayMetrics.density; setPadding((24 * d).roundToInt(), (16 * d).roundToInt(), (24 * d).roundToInt(), (16 * d).roundToInt())
        }, null, false)
        list.adapter = rows
        list.setOnItemClickListener { _, _, i, _ -> rows.getItem(i)?.let { r -> r.dir?.let(::go) ?: open(books.items[r.book].path) } }
        view.findViewById<View>(R.id.queryBox).isVisible = books.items.size > MANY
        field.doAfterTextChanged { show() }
        dialog = MaterialAlertDialogBuilder(a).setTitle(R.string.book_err_many).setView(view).setNegativeButton(R.string.cancel) { _, _ -> closed() }
            .setNeutralButton(R.string.archive_unpack, null).setOnCancelListener { closed() }.create()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        dialog.onBackPressedDispatcher.addCallback(up)
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { unpack(dir) }   // список остается: папку могут и не выбрать
        show()
    }

    private fun go(to: List<String>) { dir = to; moved(to); if (field.text.isNotEmpty()) field.text = "" else show(); list.setSelection(0) }

    private fun show() {
        val q = plain(field.text.toString().trim()); val inside = dir.size > tree.root.size
        up.isEnabled = inside || q.isNotEmpty()
        dialog.setTitle(if (inside) dir.last() else a.getString(R.string.book_err_many))
        val found = if (q.isEmpty()) level() else tree.under(dir).filter { q in plain((tree.dir(it).drop(dir.size) + tree.names[it]).joinToString("/")) }
            .map { book(it, tree.names[it], tree.dir(it).drop(dir.size).joinToString("/")) }
        rows.setNotifyOnChange(false); rows.clear()
        if (inside && q.isEmpty()) rows.add(Row(a.getString(R.string.archive_up), "", R.drawable.ic_arrow_up, dir.dropLast(1)))
        rows.addAll(found); rows.notifyDataSetChanged()
        view.findViewById<View>(R.id.found).isVisible = found.isEmpty()
    }

    /** Без папок порядок архива, с ними - по имени: в больших архивах он случайный. */
    private fun level(): List<Row> {
        val here = tree.books(dir); val names = BookRules.names(here.map { books.items[it].path })
        val all = here.mapIndexed { i, n -> book(n, names[i]) }
        if (tree.flat) return all
        val folders = tree.folders(dir).map { (name, n) -> Row(name, a.getString(R.string.archive_folder, n), R.drawable.ic_folder, dir + name) }
        return listOf(folders, all).flatMap { part -> part.map { PlayerRules.pieces(it.name) to it }.sortedWith { x, y -> PlayerRules.compare(x.first, y.first) }.map { it.second } }
    }

    private fun book(i: Int, name: String, where: String = "") = books.items[i].let { b ->
        Row(name, listOfNotNull(b.format.name, b.size.takeIf { it >= 0 }?.let { Formatter.formatShortFileSize(a, it) }, where.ifEmpty { null }).joinToString(", "), 0, book = i)
    }
    private fun plain(s: String) = s.lowercase().replace('ё', 'е')

    companion object { const val MANY = 20 }
}
