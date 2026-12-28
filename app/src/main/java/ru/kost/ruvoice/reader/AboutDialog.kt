package ru.kost.ruvoice.reader

import android.app.Activity
import android.app.Dialog
import android.net.Uri
import android.widget.TextView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import ru.kost.ruvoice.R
import ru.kost.ruvoice.book.BookHead
import ru.kost.ruvoice.library.LibRules
import ru.kost.ruvoice.player.BookFiles
import ru.kost.ruvoice.uiLocale
import java.io.FileNotFoundException

/** "О книге": название, автор, серия и описание из самого файла. */
object AboutDialog {
    /** Файл читается при каждом открытии окна: описание нужно редко. Не на главном потоке; null - названия в нем нет. */
    fun read(a: Activity, uri: Uri): BookHead.Head? = BookHead.read({ a.contentResolver.openInputStream(uri) ?: throw FileNotFoundException() }, BookFiles.name(a, uri))

    /** [h] - что прочлось, [title] и [author] - что известно и без файла; [open] null - книга и так на экране. */
    fun show(a: Activity, h: BookHead.Head?, title: String, author: String, open: (() -> Unit)? = null): Dialog {
        val series = h?.series?.ifBlank { null }?.let { s -> h.number?.let { a.getString(R.string.library_in_series, s, LibRules.number(it, a.uiLocale)) } ?: s }
        val head = listOfNotNull((h?.author ?: author).ifBlank { null }, series).joinToString("\n")
        return MaterialAlertDialogBuilder(a).setTitle(h?.title ?: title)
            .setMessage(listOf(head, h?.about.orEmpty().replace("\n", "\n\n").ifEmpty { a.getString(R.string.book_about_none) }).filter { it.isNotEmpty() }.joinToString("\n\n"))
            .apply { if (open != null) setPositiveButton(R.string.book_about_open) { _, _ -> open() } }
            .setNegativeButton(R.string.close, null).show().also { it.findViewById<TextView>(android.R.id.message)?.setTextIsSelectable(true) }
    }
}
