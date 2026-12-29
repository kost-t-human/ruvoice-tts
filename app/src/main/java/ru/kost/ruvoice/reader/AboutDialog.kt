package ru.kost.ruvoice.reader

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.text.InputFilter
import android.text.format.Formatter
import android.view.WindowManager
import android.widget.TextView
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputLayout
import ru.kost.ruvoice.R
import ru.kost.ruvoice.book.BookHead
import ru.kost.ruvoice.library.LibRules
import ru.kost.ruvoice.player.BookEntry
import ru.kost.ruvoice.player.BookFiles
import ru.kost.ruvoice.player.OwnText
import ru.kost.ruvoice.player.Place
import ru.kost.ruvoice.player.PlacesFolder
import ru.kost.ruvoice.player.PlayerService
import ru.kost.ruvoice.uiLocale
import java.io.FileNotFoundException

/** "О книге": название, автор, серия и описание из самого файла, заметка человека, сведения о файле и чтении. */
object AboutDialog {
    /** [head] null - названия в файле нет; [file] - путь или имя, "" - книги из файла нет; [size] в байтах, 0 - неизвестно. */
    class Info(val book: String, val head: BookHead.Head?, val file: String, val size: Long, val entry: BookEntry?)

    /** Файл читается при каждом открытии окна: описание нужно редко. Не на главном потоке. */
    fun read(a: Activity, book: String): Info {
        val uri = Uri.parse(book); val e = PlayerService.store(a).get(book)
        if (OwnText.mine(book)) return Info(book, null, "", 0, e)
        val name = BookFiles.name(a, uri)
        return Info(book, BookHead.read({ a.contentResolver.openInputStream(uri) ?: throw FileNotFoundException() }, name), path(a, uri) ?: name, BookFiles.size(a, uri), e)
    }

    /** "Books/Лем/a.fb2" у файла из памяти телефона; у чужих программ в номере документа пути нет. */
    private fun path(ctx: Context, uri: Uri): String? = try {
        if (uri.authority == "com.android.externalstorage.documents" && DocumentsContract.isDocumentUri(ctx, uri)) DocumentsContract.getDocumentId(uri).substringAfter(':').ifEmpty { null } else null
    } catch (e: IllegalArgumentException) { null }

    /** Недописанные заметки, по uri: экран повернули или память кончилась - текст цел до следующего открытия. */
    private val drafts = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** Записать заметку [text] о книге [uri]; в библиотеке ее могли и не открывать. Не на главном потоке. */
    fun keep(app: Context, uri: String, title: String, author: String, text: String) {
        val store = PlayerService.store(app); val now = System.currentTimeMillis()
        if (store.get(uri) == null) store.put(BookEntry(uri, title, author, 0, 0, emptyList(), null, false, emptyList(), content = BookFiles.content(app, Uri.parse(uri))))
        store.update(uri) { it.copy(note = text.trim().take(Place.MAX_ABOUT), noteAt = maxOf(now, it.noteAt + 1)) }
        drafts -= uri; PlacesFolder.push(app)
    }

    /** [title] и [author] - что известно и без файла; [note] - человек написал заметку; [open] null - книга и так на экране. */
    fun show(a: Activity, i: Info, title: String, author: String, note: (String) -> Unit, open: (() -> Unit)? = null): Dialog {
        val h = i.head; val e = i.entry; val mine = e?.note.orEmpty()
        val series = h?.series?.ifBlank { null }?.let { s -> h.number?.let { a.getString(R.string.library_in_series, s, LibRules.number(it, a.uiLocale)) } ?: s }
        val head = listOfNotNull((h?.author ?: author).ifBlank { null }, series).joinToString("\n")
        val facts = listOfNotNull(
            if (i.file.isEmpty()) null else BookRules.format(i.file).uppercase().ifEmpty { null }?.let { a.getString(R.string.about_format, it) },
            if (i.size > 0) a.getString(R.string.about_size, Formatter.formatShortFileSize(a, i.size)) else null,
            if (i.file.isEmpty()) null else a.getString(R.string.about_file, i.file),
            e?.startedAt?.takeIf { it > 0 }?.let { a.getString(R.string.about_started, BooksActivity.day(a, it)) },
            e?.heardMs?.takeIf { it >= 60_000 }?.let { a.getString(R.string.about_heard, a.hours((it / 60_000).toInt())) }).joinToString("\n")
        return MaterialAlertDialogBuilder(a).setTitle(h?.title ?: title)
            .setMessage(listOf(head, if (mine.isEmpty()) "" else a.getString(R.string.about_note, mine), if (i.file.isEmpty()) "" else h?.about.orEmpty().replace("\n", "\n\n").ifEmpty { a.getString(R.string.book_about_none) }, facts).filter { it.isNotEmpty() }.joinToString("\n\n"))
            .apply { if (open != null) setPositiveButton(R.string.book_about_open) { _, _ -> open() } }
            .setNeutralButton(if (mine.isEmpty()) R.string.about_note_add else R.string.about_note_edit) { _, _ -> write(a, i.book, h?.title ?: title, mine, note) }
            .setNegativeButton(R.string.close, null).show().also { it.findViewById<TextView>(android.R.id.message)?.setTextIsSelectable(true) }
    }

    private fun write(a: Activity, book: String, title: String, old: String, note: (String) -> Unit) {
        val view = a.layoutInflater.inflate(R.layout.dialog_note, null); view.findViewById<TextView>(R.id.words).text = title
        val text = drafts[book] ?: old
        val field = view.findViewById<TextView>(R.id.field); field.filters = arrayOf(InputFilter.LengthFilter(Place.MAX_ABOUT)); field.text = text
        view.findViewById<TextInputLayout>(R.id.noteBox).counterMaxLength = Place.MAX_ABOUT
        field.doAfterTextChanged { PlayerService.awake(); drafts[book] = field.text.toString() }
        val d = MaterialAlertDialogBuilder(a).setTitle(R.string.about_note_title).setView(view).setCancelable(false)   // пересказ пишут долго: касание мимо окна его не сотрет
            .setPositiveButton(R.string.save) { _, _ -> note(field.text.toString()) }.setNegativeButton(R.string.cancel) { _, _ -> drafts -= book }.create()
        d.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or if (text.isEmpty()) WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE else WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN)
        d.show(); if (text.isEmpty()) field.requestFocus()
    }
}
