package ru.kost.ruvoice

import android.content.Context
import android.content.res.Resources
import ru.kost.ruvoice.book.BookChoice
import ru.kost.ruvoice.book.BookError

/** Ошибка для пользователя из классов без Context (Pack, SettingsJson): [message] — по-русски для журнала
 * и тестов, на экран идёт строка [res] на языке интерфейса (см. [errorText]). */
class UserError(message: String, val res: Int, vararg val args: Any, cause: Throwable? = null) : IllegalArgumentException(message, cause)

/** Текст ошибки для Snackbar: переведённый у [UserError] и у книги, у прочих — их сообщение. */
fun Context.errorText(e: Throwable): String = resources.errorText(e)
fun Resources.errorText(e: Throwable): String = when (e) {
    is UserError -> getString(e.res, *e.args)
    is BookError -> getString(e.text, e.format)
    is OutOfMemoryError -> getString(R.string.book_err_too_big)
    is BookChoice -> getString(R.string.book_err_many)
    else -> e.message ?: e.toString()
}

/** Название формата для «Формат %s не поддерживается»: detail у прочих причин технический. */
internal val BookError.format: String get() = detail.takeIf { reason == BookError.Reason.UNSUPPORTED && it.length < 20 && it.all { c -> c in ' '..'~' } }.orEmpty()

/** Почему книга не открылась, строкой на языке интерфейса. */
internal val BookError.text: Int get() = when (reason) {
    BookError.Reason.DRM -> R.string.book_err_drm
    BookError.Reason.PASSWORD -> R.string.book_err_password
    BookError.Reason.UNSUPPORTED -> when (format) { "" -> R.string.book_err_unknown; "PDF" -> R.string.book_err_pdf; "DjVu" -> R.string.book_err_djvu; else -> R.string.book_err_format }
    BookError.Reason.PICTURES -> R.string.book_err_pictures
    BookError.Reason.FONTS -> R.string.book_err_fonts
    BookError.Reason.DAMAGED -> R.string.book_err_damaged
    BookError.Reason.EMPTY -> R.string.book_err_empty
    BookError.Reason.NO_CHAPTERS -> R.string.book_err_no_chapters
    BookError.Reason.NO_BOOK_IN_ARCHIVE -> R.string.book_err_no_books
    BookError.Reason.TOO_BIG -> R.string.book_err_too_big
    BookError.Reason.NO_SPACE -> R.string.book_err_no_space
}
