package ru.kost.ruvoice.book

import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest

/** Файл, из которого берут куски с любого места: свой на диске или чужой, отданный системой без пути. */
internal interface BookBytes : Closeable {
    val length: Long
    /** До [len] байтов с места [pos]; сколько вышло, меньше бывает только в конце файла. */
    fun read(pos: Long, b: ByteArray, off: Int, len: Int): Int
}

internal class FileBytes(private val f: RandomAccessFile) : BookBytes {
    constructor(file: File) : this(RandomAccessFile(file, "r"))
    override val length: Long get() = f.length()
    override fun read(pos: Long, b: ByteArray, off: Int, len: Int): Int = synchronized(f) {
        f.seek(pos); var k = 0; while (k < len) { val r = f.read(b, off + k, len - k); if (r < 0) break; k += r }; k
    }
    override fun close() = f.close()
}

/** [n] байтов с места [pos], в конце файла меньше. */
internal fun BookBytes.part(pos: Long, n: Int): ByteArray = ByteArray(minOf(n.toLong(), length - pos).coerceAtLeast(0).toInt()).let { b -> val k = read(pos, b, 0, b.size); if (k == b.size) b else b.copyOf(k) }
internal fun BookBytes.full(pos: Long, b: ByteArray) { if (read(pos, b, 0, b.size) < b.size) throw EOFException() }
internal fun BookBytes.stream(): InputStream = object : InputStream() {
    private var p = 0L
    override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 1) -1 else it[0].toInt() and 255 }
    override fun read(b: ByteArray, off: Int, len: Int): Int { checkStop(); if (len == 0) return 0; val n = this@stream.read(p, b, off, len); if (n <= 0) return -1; p += n; return n }
}

/** Обложка книги для списка: читаются описание книги и сама картинка, книга не разбирается. Правила те же, что у [BookOpen]: где
 * обложка, говорят его разборщики. Книга обложки не назвала - годится первая крупная картинка текста ([Found.named] false). */
internal object BookCover {
    /** [named] - обложку назвала сама книга, иначе это первая ее картинка. */
    class Found(val bytes: ByteArray, val named: Boolean)
    /** Обложка, а нет ее - первая картинка; null - нет и картинок. Остальное как у [read]. */
    fun look(src: BookBytes, tmp: File? = null): Found? = read(src, tmp)?.let { Found(it, true) } ?: read(src, tmp, first = true)?.let { Found(it, false) }

    /** Байты картинки; null - книга обложки не назвала, или это не книга. [first] - нужна первая картинка текста. [src] закрывает тот, кто просил. Прерывается через
     * Thread.interrupt ([InterruptedException]). [IOException] или [BookError] - файл не прочелся, это не ответ об обложке. */
    fun read(src: BookBytes, tmp: File? = null, first: Boolean = false): ByteArray? {
        var shut: IOException? = null
        val s = object : BookBytes by src {
            override fun read(pos: Long, b: ByteArray, off: Int, len: Int): Int = try { src.read(pos, b, off, len) } catch (e: IOException) { shut = e; throw e }
            override fun close() {}
        }
        val r = try { find(s, tmp, 3, first) } catch (e: BookError) { if (e.reason == BookError.Reason.NO_SPACE) throw e; null }
            catch (e: BookChoice) { null } catch (e: IOException) { null } catch (e: RuntimeException) { null } catch (e: StackOverflowError) { null }
        shut?.let { throw it }
        checkStop()
        return r
    }

    /** [depth] - сколько оберток еще можно снять. */
    private fun find(s: BookBytes, tmp: File?, depth: Int, first: Boolean): ByteArray? {
        checkStop()
        val head = s.part(0, 1 shl 16)
        fun inside(f: File): ByteArray? = try { FileBytes(f).use { find(it, tmp, depth - 1, first) } } finally { f.delete() }
        if (!BookFormats.isZip(head)) return when (BookFormats.detect(head, "").format) {
            BookFormat.FB2 -> if (first) BookParser.fb2First(s) else BookParser.fb2Cover(s)
            BookFormat.MOBI -> Pdb(s).use { p -> MobiPart(p, 0).run { if (first) first() else cover() }?.removePrefix("rec")?.toInt()?.takeIf { p.len(it) <= BookParser.MAX_COVER }?.let { p.read(it) } }
            BookFormat.GZ -> if (depth == 0) null else inside(BookZip.toTemp(tmp) { o -> BookZip.gunzip(s.stream(), o) })
            else -> null
        }
        return BookZip(s, null, BookZip.LIMIT, tmp).use { z -> when (BookFormats.detect(z).format) {
            BookFormat.EPUB -> if (first) BookParser.epubFirst(z) else BookParser.epubCover(z)
            // ponytail: разборщику fb3 нужен файл, поэтому копия целиком; станет их много - научить OfficeZip читать из BookBytes
            BookFormat.FB3 -> BookZip.toTemp(tmp) { o -> s.stream().use { it.copyTo(o) } }.let { f -> try { Fb3(f).use { if (first) it.first() else it.cover() } } finally { f.delete() } }
            // у Word картинки названы по порядку: image1, image2
            BookFormat.DOCX -> if (!first) null else z.entries.filter { it.name.startsWith("word/media/") }.sortedWith(compareBy({ it.name.length }, { it.name })).take(BookParser.FIRST)
                .firstOrNull { e -> z.head(e, ImageHead.LIMIT)?.let(BookParser::large) == true }?.let { e -> z.head(e, BookParser.MAX_COVER + 1)?.takeIf { it.size <= BookParser.MAX_COVER } }
            BookFormat.ZIP -> if (depth == 0) null else BookFormats.list(z).items.singleOrNull()?.let { b ->
                val (zips, e) = BookFormats.find(z, b.path)
                try { inside(zips.last().temp(e)) } finally { zips.drop(1).forEach { it.close() } }
            }
            else -> null
        } }
    }
}

/** Готовые миниатюры в папке [dir], вместе не больше [limit] байтов: давно не нужные уходят первыми. Не на главном потоке. */
internal class CoverCache(private val dir: File, private val limit: Long = 24L shl 20) {
    private var puts = 0

    /** Миниатюра под ключом [key]: в нем все, от чего она зависит. Нет на диске - ее делает [make]; его null (обложки нет) тоже
     * запоминается. Бросил [make] - не запоминается ничего. */
    fun get(key: String, make: () -> ByteArray?): ByteArray? {
        val f = File(dir, MessageDigest.getInstance("SHA-1").digest(key.toByteArray()).joinToString("") { "%02x".format(it) })
        val had = try { f.readBytes() } catch (e: IOException) { ByteArray(0) }
        // пустым файл остается, если телефон выключился раньше, чем он записался
        if (had.isNotEmpty()) { val now = System.currentTimeMillis(); if (now - f.lastModified() > DAY) f.setLastModified(now); return had.takeIf { it.size > 1 } }
        val made = make()
        try {
            dir.mkdirs(); if (puts++ % 100 == 0) trim()
            val tmp = File(dir, "new"); tmp.writeBytes(made ?: ByteArray(1)); if (!tmp.renameTo(f)) tmp.delete()
        } catch (e: IOException) { }   // нет места: обойдемся без памяти
        return made
    }

    private fun trim() {
        // отметка "обложки нет" тоже занимает место в папке
        val all = dir.listFiles().orEmpty().map { Triple(it, it.lastModified(), it.length() + 512) }; var sum = all.sumOf { it.third }
        if (sum > limit) for ((f, _, n) in all.sortedBy { it.second }) { if (sum <= limit / 4 * 3) break; if (f.delete()) sum -= n }
    }
    private companion object { const val DAY = 24 * 3600_000L }
}
