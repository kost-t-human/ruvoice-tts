package ru.kost.ruvoice.book

import ru.kost.ruvoice.Book
import java.io.BufferedInputStream
import java.io.EOFException
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.io.SequenceInputStream
import java.util.zip.GZIPInputStream

/**
 * Название, автор и серия (fb2, epub) по началу файла, для списка библиотеки. Правила те же, что у [BookOpen]: поля достают его разборщики,
 * здесь только решается, сколько читать. Поток читается вперед, лишнее пропускается через skip: у файла на диске это не чтение.
 */
object BookHead {
    /** [series] "" - серии нет, [number] null - книга в ней без номера. [about] - описание абзацами, "" - его нет. */
    data class Head(val title: String, val author: String, val series: String = "", val number: Double? = null, val about: String = "")
    /** Описание длиннее обрезается. */
    const val ABOUT = 4000

    /** Сначала читается столько, потом вчетверо больше. */
    private const val STEP = 16 shl 10
    private const val FB2 = 256 shl 10
    private const val ZIP = 2 shl 20
    /** Дальше этого места вторую книгу в архиве не ищем. */
    private const val WALK = 64L shl 20
    /** Предел распаковки у [BookZip], вчетверо больше можно вымерять записи без размера. */
    private const val UNPACK = 16L shl 20

    /** null - названия нет, книг в архиве несколько или файл не прочесть: показывать имя файла. Исключений нет. Прерванный поток
     *  тоже дает null, флаг прерывания остается поднятым: такой ответ запоминать нельзя. */
    fun read(open: () -> InputStream, name: String): Head? = try { open().use { head(Src(Full(it)), name, 3) } }
        catch (e: InterruptedException) { Thread.currentThread().interrupt(); null }
        catch (e: Exception) { null } catch (e: OutOfMemoryError) { null } catch (e: StackOverflowError) { null }

    /** Чужой поток может без конца отдавать ноль байтов: тогда читаем по одному. */
    private class Full(s: InputStream) : FilterInputStream(s) {
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            checkStop(); val n = super.read(b, off, len); if (n != 0 || len == 0) return n
            val c = read(); if (c < 0) return -1; b[off] = c.toByte(); return 1
        }
    }

    /** Начало потока [input]: первые [n] байтов [b], [end] - больше нет. [cut] - это недочитанная запись архива, целой она не бывает. */
    private class Src(val input: InputStream, val cut: Boolean = false) {
        var b = ByteArray(0); var n = 0; var end = false; val whole get() = end && !cut
        fun fill(k: Int): ByteArray {
            if (b.size < k) b = b.copyOf(k)
            while (!end && n < k) { val r = input.read(b, n, k - n); if (r < 0) end = true else n += r }
            return b.copyOf(n)
        }
    }

    /** [depth] - сколько оберток еще можно снять, gz бывает только внешней. */
    private fun head(s: Src, name: String, depth: Int): Head? {
        checkStop(); var k = STEP; var b = s.fill(k)
        if (!BookFormats.isZip(b)) return when (BookFormats.detect(b, name).format) {
            BookFormat.FB2 -> { while (!s.end && k < FB2 && "</description>" !in String(b, Charsets.ISO_8859_1)) { k *= 4; b = s.fill(k) }; of(BookParser.fb2Names(Book.decode(b))) }
            BookFormat.GZ -> if (depth < 3) null else GZIPInputStream(SequenceInputStream(b.inputStream(), s.input)).use { head(Src(it), name.removeSuffix(".gz"), depth - 1) }
            // нужна только нулевая запись, вся, до начала первой
            BookFormat.MOBI -> { val first = b.u32(86); b = s.fill(first.coerceIn(STEP.toLong(), ZIP.toLong()).toInt()); if (!s.whole && s.n < first) null else temp(b) { f -> Pdb(f).use { MobiPart(it, 0).names() } } }
            else -> null
        }
        while (true) {
            checkStop(); val last = s.end || k >= ZIP
            BookZip(b, UNPACK).use { z -> when (BookFormats.detect(z).format) {
                BookFormat.EPUB -> z.entries.firstOrNull { it.name.lowercase().endsWith(".opf") }?.let { z.head(it, ZIP) }?.let(Book::decode)
                    ?.let { if (s.whole || metaRe.containsMatchIn(it)) return of(BookParser.epubNames(it)) }
                BookFormat.ZIP -> {
                    val books = z.entries.filter { book(it.name, it.size) }; if (books.size > 1 || depth == 0) return null
                    val e = books.singleOrNull(); val x = e?.let { z.start(it, if (BookFormats.ext(it.name.lowercase()) == "fb2") FB2 else ZIP) }
                    // не вышло с обрезанной записью - возьмем кусок побольше
                    val h = if (x == null) null else try { head(Src(x.first.inputStream(), !x.second), e.name, depth - 1) } catch (e: InterruptedException) { throw e } catch (e: Exception) { null }
                    if (h != null) return if (s.whole || alone(s)) h else null
                }
                BookFormat.FB3 -> if (last) return temp(b) { f -> Fb3(f).use { it.names() } }
                BookFormat.DOCX -> if (last) return temp(b) { f -> Docx(f).use { it.names() } }
                BookFormat.ODT -> if (last) return temp(b) { f -> Odt(f).use { it.names() } }
                else -> {}   // в начале архива бывают одни картинки
            } }
            if (last) return null
            k = minOf(k * 4, ZIP); b = s.fill(k)
        }
    }

    private fun of(h: Head): Head? = if (h.title.isBlank()) null else h.copy(title = h.title.trim().take(1000), author = h.author.trim().take(1000), series = h.series.take(1000), about = h.about.take(ABOUT))
    /** Эти разборщики читают файл: начало книги на время кладется в него. Обрезанный архив они читают подряд. */
    private fun temp(b: ByteArray, names: (File) -> Pair<String, String>): Head? { val f = BookZip.toTemp(null) { it.write(b) }; return try { names(f).let { of(Head(it.first, it.second)) } } finally { f.delete() } }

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
        fun skip(n: Long) { val to = p + n; if (p < s.n) p = minOf(to, s.n.toLong()); while (p < to) { checkStop(); val k = rest.skip(minOf(to - p, 1L shl 20)); if (k > 0) p += k else byte() } }
        var found = 0; var sign = num(4)
        while (sign == LOCAL) {
            checkStop(); skip(2); val late = num(2) and 8 != 0L; skip(10); val packed = num(4); val size = num(4); val n = num(2).toInt(); val x = num(2)
            val name = String(ByteArray(n) { byte().toByte() }, Charsets.ISO_8859_1)
            if (book(name, if (late && packed == 0L) -1 else size) && ++found > 1 || packed == 0xFFFFFFFFL) return false
            if (p + x + packed > WALK) return false
            skip(x); val from = p; skip(packed)
            // Размеры записаны после данных: подпись, сумма, длина. У записей вложенного архива такие же, но длина не от нашего места.
            // ponytail: без подписи (она не обязательна) конец не найдем и вернем null
            if (late) {
                var a = num(4); var b = num(4); var c = num(4)
                while (a != TAIL || c != p - 12 - from) {
                    if (p > WALK) return false; if (p and 0xFFFFF == 0L) checkStop()
                    a = a shr 8 or (b and 255 shl 24); b = b shr 8 or (c and 255 shl 24); c = c shr 8 or (byte().toLong() shl 24)
                }
                skip(4)
            }
            sign = num(4)
            if (late && sign != LOCAL && sign != DIR) { skip(4); sign = num(4) }   // zip64: длины по восемь байтов
        }
        return sign == DIR
    }
    private const val LOCAL = 0x04034b50L
    private const val DIR = 0x02014b50L
    private const val TAIL = 0x08074b50L
}
