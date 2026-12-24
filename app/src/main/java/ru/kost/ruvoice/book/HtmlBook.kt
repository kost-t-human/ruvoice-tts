package ru.kost.ruvoice.book

/** Книга чужого формата в виде простого html: дальше ее разбирает тот же код, что и epub.
 * Разметка: h1-h6, p, br, hr, em, strong, sup, sub, ol/ul/li, blockquote, table/tr/td/th, a id.
 * У офисных форматов список всегда ul без вложенности, номер пункта уже стоит в тексте li ("1.2. ", "б) "), у пункта с точкой его нет.
 * Картинка: `<img src="ключ" alt="описание"/>` на своем месте; alt="" значит украшение (голосом молчим), нет alt - описания нет.
 * Сноска: метка `<a epub:type="noteref" href="#n1">1</a>`, текст `<aside epub:type="footnote" id="n1"><p>...</p></aside>` в конце. */
internal class HtmlBook(
    val html: String, val title: String = "", val author: String = "", val lang: String = "",
    /** Ключ обложки для [HtmlConverter.image], null - нет. */
    val coverKey: String? = null,
    /** Файл обрезан или испорчен, здесь то, что удалось прочитать. */
    val damaged: Boolean = false,
    /** Оглавление в виде nav.xhtml: `<nav epub:type="toc">` со вложенными ol и ссылками на id из [html]; "" - нет, главы по заголовкам. */
    val toc: String = "",
)

/** Разборщик одного файла, только для одного потока: вызовы [image] вызывающий ставит в очередь. [convert] зовется один раз.
 * [image] читает картинку по ключу из файла, не держа остальные в памяти, и работает без convert; null - нет или тип не поддержан.
 * limit - хватит стольких первых байтов: ради размера картинки ее целиком не читаем. */
internal interface HtmlConverter : java.io.Closeable {
    fun convert(): HtmlBook
    fun image(key: String, limit: Int = Int.MAX_VALUE): ByteArray?
}

/** Открытие книги отменяют через Thread.interrupt: проверяется в каждом длинном цикле разбора. */
internal fun checkStop() { if (Thread.interrupted()) throw InterruptedException() }

/** Почему книгу не открыть; текст для человека выбирает экран. */
class BookError(val reason: Reason, val detail: String = "", cause: Throwable? = null) : Exception("$reason $detail".trim(), cause) {
    /** NO_SPACE - на телефоне нет места распаковать книгу. PICTURES и FONTS - про PDF: одни картинки, буквы без кодировки. */
    enum class Reason { DRM, PASSWORD, UNSUPPORTED, DAMAGED, EMPTY, NO_CHAPTERS, NO_BOOK_IN_ARCHIVE, TOO_BIG, NO_SPACE, PICTURES, FONTS }
}
