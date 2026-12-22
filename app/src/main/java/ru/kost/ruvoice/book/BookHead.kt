package ru.kost.ruvoice.book

import ru.kost.ruvoice.Book
import java.io.BufferedInputStream
import java.io.EOFException
import java.io.File
import java.io.InputStream
import java.io.SequenceInputStream
import java.util.zip.GZIPInputStream

/**
 * Название и автор по началу файла, для списка библиотеки. Правила те же, что у [BookOpen]: поля достают его разборщики,
 * здесь только решается, сколько читать. Поток читается вперед, лишнее пропускается через skip: у файла на диске это не чтение.
 */
object BookHead {
    class Head(val title: String, val author: String)

    /** Сначала читается столько, потом вчетверо больше. */
    private const val STEP = 16 shl 10
    private const val FB2 = 256 shl 10
    private const val ZIP = 2 shl 20
    /** Дальше этого места вторую книгу в архиве не ищем. */
    private const val WALK = 64L shl 20

    /** null - названия нет, книг в архиве несколько или файл не прочесть: показывать имя файла. Исключений нет. Прерванный поток
     *  тоже дает null, флаг прерывания остается поднятым: такой ответ запоминать нельзя. */
    fun read(open: () -> InputStream, name: String): Head? = try { open().use { head(Src(it), name, 3) } }
        catch (e: InterruptedException) { Thread.currentThread().interrupt(); null }
        catch (e: Exception) { null } catch (e: OutOfMemoryError) { null } catch (e: StackOverflowError) { null }

    /** Начало потока [input]: первые [n] байтов [b], [whole] - поток кончился. */
    private class Src(val input: InputStream) {
        var b = ByteArray(0); var n = 0; var whole = false
        fun fill(k: Int): ByteArray {
            if (b.size < k) b = b.copyOf(k)
            while (!whole && n < k) { val r = input.read(b, n, k - n); if (r < 0) whole = true else n += r }
            return b.copyOf(n)
        }
    }

    /** [depth] - сколько оберток еще можно снять, gz бывает только внешней. */
    private fun head(s: Src, name: String, depth: Int): Head? {
        checkStop(); var k = STEP; var b = s.fill(k)
        if (!BookFormats.isZip(b)) return when (BookFormats.detect(b, name).format) {
            BookFormat.FB2 -> { while (!s.whole && k < FB2 && "</description>" !in String(b, Charsets.ISO_8859_1)) { k *= 4; b = s.fill(k) }; of(BookParser.fb2Names(Book.decode(b))) }
            BookFormat.GZ -> if (depth < 3) null else GZIPInputStream(SequenceInputStream(b.inputStream(), s.input)).use { head(Src(it), name.removeSuffix(".gz"), depth - 1) }
            // нужна только нулевая запись, до начала первой
            BookFormat.MOBI -> temp(s.fill(b.u32(86).coerceIn(STEP.toLong(), ZIP.toLong()).toInt())) { f -> Pdb(f).use { MobiPart(it, 0).names() } }
            else -> null
        }
        while (true) {
            checkStop()
            BookZip(b).use { z -> when (BookFormats.detect(z).format) {
                BookFormat.EPUB -> z.entries.firstOrNull { it.name.lowercase().endsWith(".opf") }?.let { z.head(it, ZIP) }?.let(Book::decode)
                    ?.let { if (s.whole || metaRe.containsMatchIn(it)) return of(BookParser.epubNames(it)) }
                BookFormat.ZIP -> {
                    val books = z.entries.filter { book(it.name, it.size) }; if (books.size > 1 || depth == 0) return null
                    val e = books.singleOrNull(); val x = e?.let { z.head(it, if (BookFormats.ext(it.name.lowercase()) == "fb2") FB2 else ZIP) }
                    if (x != null) head(Src(x.inputStream()), e.name, depth - 1)?.let { return if (s.whole || alone(s)) it else null }
                }
                BookFormat.FB3 -> if (s.whole || k >= ZIP) return temp(b) { f -> Fb3(f).use { it.names() } }
                BookFormat.DOCX -> if (s.whole || k >= ZIP) return temp(b) { f -> Docx(f).use { it.names() } }
                BookFormat.ODT -> if (s.whole || k >= ZIP) return temp(b) { f -> Odt(f).use { it.names() } }
                else -> {}   // в начале архива бывают одни картинки
            } }
            if (s.whole || k >= ZIP) return null
            k = minOf(k * 4, ZIP); b = s.fill(k)
        }
    }

    private fun of(names: Pair<String, String>): Head? = if (names.first.isBlank()) null else Head(names.first.trim().take(1000), names.second.trim().take(1000))
    /** Эти разборщики читают файл: начало книги на время кладется в него. Обрезанный архив они читают подряд. */
    private fun temp(b: ByteArray, names: (File) -> Pair<String, String>): Head? { val f = BookZip.toTemp(null) { it.write(b) }; return try { of(names(f)) } finally { f.delete() } }

    private val metaRe = Regex("</(\\w+:)?metadata\\s*>")
    private val books = setOf("fb2", "fbz", "epub", "fb3", "mobi", "azw", "azw3", "prc", "pdb", "docx", "doc", "odt", "rtf", "zip")
    private val plain = setOf("txt", "html", "htm", "xhtml", "md")
    /** Книга ли запись архива, как в [BookFormats.list], только по имени: мелкий текст рядом с книгой не в счет. */
    private fun book(name: String, size: Long): Boolean { val low = name.lowercase(); val x = BookFormats.ext(low); return BookFormats.visible(low) && (x in books || x in plain && size !in 0..8192) }

    /** В архиве одна книга. Каталог в конце, поэтому идем по заголовкам записей, их содержимое пропускаем. */
    private fun alone(s: Src): Boolean {
        val rest = BufferedInputStream(s.input); var p = 0L
        fun byte(): Int { val c = if (p < s.n) s.b[p.toInt()].toInt() and 255 else rest.read(); if (c < 0) throw EOFException(); p++; return c }
        fun num(n: Int): Long { var v = 0L; for (i in 0 until n) v = v or (byte().toLong() shl 8 * i); return v }
        fun skip(n: Long) { val to = p + n; if (p < s.n) p = minOf(to, s.n.toLong()); while (p < to) { val k = rest.skip(to - p); if (k > 0) p += k else byte() } }
        var found = 0; var sign = num(4)
        while (sign == LOCAL) {
            checkStop(); skip(2); val late = num(2) and 8 != 0L; skip(10); val packed = num(4); val size = num(4); val n = num(2).toInt(); val x = num(2)
            val name = String(ByteArray(n) { byte().toByte() }, Charsets.ISO_8859_1)
            if (book(name, if (late && packed == 0L) -1 else size) && ++found > 1 || packed == 0xFFFFFFFFL) return false
            skip(x + packed); if (p > WALK) return false
            sign = num(4)
            // размеры записаны после данных: до следующей подписи доходим чтением
            if (late) while (sign != LOCAL && sign != DIR) { if (p > WALK) return false; if (p and 0xFFFFF == 0L) checkStop(); sign = sign shr 8 or (byte().toLong() shl 24) }
        }
        return sign == DIR
    }
    private const val LOCAL = 0x04034b50L
    private const val DIR = 0x02014b50L
}
