package ru.kost.ruvoice.player

import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.book.BookParser
import ru.kost.ruvoice.book.TxtBook

/** Присланный или вставленный текст, решения без Android. Признак такой книги - имя ее файла ([mine]). Список книг уходит
 * в облачную копию, а файлы текстов нет, поэтому слов из текста в записи о книге не бывает. */
object OwnText {
    private val LINK = Regex("(?:https?://|www\\.)\\S+", RegexOption.IGNORE_CASE)
    private val FILE = Regex("file:.*/books/text-[0-9a-f]{40}\\.txt")

    /** Что читать: без ссылки на страницу, которую браузер дописывает последней строкой, и без его кавычек. null - пришла
     * одна ссылка, "" - читать нечего. */
    fun prepare(raw: String): String? {
        val s = raw.trim()
        if (silent(s)) return ""
        if (LINK.matches(unquote(s))) return null
        val cut = s.lastIndexOf('\n')
        if (cut < 0 || !LINK.matches(s.substring(cut).trim())) return s
        return unquote(s.substring(0, cut).trim()).takeIf { !LINK.matches(it) && !silent(it) }
    }

    /** Ни слов, ни эмодзи. */
    private fun silent(s: String) = s.none { it.isLetterOrDigit() || it.isSurrogate() || it.category == CharCategory.OTHER_SYMBOL }

    /** Без кавычек вокруг всего текста. Если первая же кавычка внутри закрывающая, это кавычки самого текста: "Да" и "нет". */
    private fun unquote(s: String): String {
        val close = when (s[0]) { '"' -> '"'; '“' -> '”'; '«' -> '»'; else -> return s }
        if (s.length < 3 || s.last() != close) return s
        val t = s.substring(1, s.length - 1)
        val c = t.indexOf(close)
        val own = c >= 0 && if (close == '"') c > 0 && !t[c - 1].isWhitespace() && t[c - 1] !in "([" else t.indexOf(s[0]).let { it < 0 || it > c }
        return if (own) s else t.trim()
    }

    fun name(sha1: String) = "text-$sha1.txt"
    fun mine(uri: String) = FILE.matches(uri)

    /** Всегда простой текст: выделенный кусок html или fb2 остался бы без тегов и назвался бы сам. */
    fun doc(bytes: ByteArray, title: String): BookDoc = BookParser.txt(TxtBook.parse(String(bytes)), title)
}
