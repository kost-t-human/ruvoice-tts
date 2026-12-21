package ru.kost.ruvoice.book

import android.graphics.Bitmap
import ru.kost.ruvoice.Book
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/**
 * Картинки открытой книги (fb2, fb2.zip, epub). Файл не читается целиком на каждую картинку: fb2 индексируется одним
 * проходом (id -> диапазон base64), epub читается по записи через ZipFile. Все методы synchronized (верстка и плеер).
 * tmpDir - куда разжать большой fb2 из fb2.zip (по умолчанию системный temp).
 */
class BookImageSource(private val file: File, private val tmpDir: File? = null) : Closeable {
    companion object {
        private const val PREFIX = 64 * 1024   // для size(): заголовка хватает почти всегда, иначе читаем целиком

        /** Удаляет book*.fb2, оставшиеся в tmpDir после смерти процесса. Звать при старте плеера, пока ни один источник не открыт. */
        fun cleanupStale(tmpDir: File? = null) {
            (tmpDir ?: File(System.getProperty("java.io.tmpdir") ?: return)).listFiles { f -> f.name.startsWith("book") && f.name.endsWith(".fb2") }?.forEach { it.delete() }
        }
    }
    // Счетчики для тестов: проходов по fb2 и разжатий fb2.zip.
    internal var indexPasses = 0; internal var unzips = 0; internal var sizeComputes = 0
    private var closed = false

    private val head = file.inputStream().use { i -> ByteArray(2).also { i.read(it) } }
    private val zipped = head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte()
    private var zip: ZipFile? = null
    private var zipNames: Map<String, ZipEntry>? = null
    // fb2: байты в памяти (малый fb2 из архива) либо файл; index строится при первом обращении
    private var mem: ByteArray? = null
    private var raf: RandomAccessFile? = null
    private var tmp: File? = null
    private var index: Map<String, IntRange>? = null
    private val sizes = HashMap<ImageRef, Pair<Int, Int>?>()

    @Synchronized fun bytes(ref: ImageRef): ByteArray? = load(ref, Int.MAX_VALUE)

    /** Как bytes, но нехватку памяти пробрасывает: вызывающий отличит временный сбой от отсутствующей картинки. */
    @Synchronized fun bytesOrOom(ref: ImageRef): ByteArray? = load(ref, Int.MAX_VALUE, rethrowOom = true)

    private fun load(ref: ImageRef, limit: Int, rethrowOom: Boolean = false): ByteArray? = try {
        when {
            closed || ref.key.isEmpty() -> null
            ref.key.startsWith("#") -> fb2Bytes(ref.key.substring(1), limit)
            zipped -> epubBytes(ref.key, limit)
            else -> null
        }
    } catch (e: Exception) { null } catch (e: OutOfMemoryError) { if (rethrowOom) throw e; null }   // огромный fb2: картинок нет, книга живет

    /** OutOfMemoryError из BookImages.size (BitmapFactory) не уходит в поток верстки: null без записи в кэш размеров.
     *  Нехватка памяти при чтении байтов, как и раньше, кэшируется как "картинки нет" (огромный fb2 не читается заново). */
    @Synchronized fun size(ref: ImageRef): Pair<Int, Int>? = if (sizes.containsKey(ref)) sizes[ref] else try {
        sizeComputes++
        (load(ref, PREFIX)?.let(BookImages::size) ?: bytes(ref)?.let(BookImages::size)).also { sizes[ref] = it }
    } catch (e: OutOfMemoryError) { null }

    /** Без замка: под ним только чтение байтов (bytes), BitmapFactory не держит верстку и size() других потоков. */
    fun decode(ref: ImageRef, maxW: Int, maxH: Int): Bitmap? = bytes(ref)?.let { BookImages.decode(it, maxW, maxH) }

    @Synchronized override fun close() {
        closed = true
        zip?.close(); raf?.close(); tmp?.delete(); zip = null; raf = null; tmp = null; mem = null; index = null
    }

    /** Имена старых архивов в CP866 без флага UTF-8: ZipFile либо бросает, либо дает U+FFFD в именах. */
    private fun openZip(): ZipFile = zip ?: run {
        val z = try { ZipFile(file).takeIf { f -> f.entries().asSequence().none { '\uFFFD' in it.name } } } catch (e: java.util.zip.ZipException) { null } catch (e: IllegalArgumentException) { null }
        z ?: ZipFile(file, charset("CP866"))
    }.also { zip = it }

    /** Записи архива по нормализованному имени (NUL в конце имени отброшен), построено один раз. */
    private fun names(): Map<String, ZipEntry> = zipNames ?: openZip().entries().asSequence().associateBy { Book.normalize(it.name.trimEnd('\u0000')) }.also { zipNames = it }

    private fun epubBytes(path: String, limit: Int): ByteArray? = names()[path]?.let { e ->
        openZip().getInputStream(e).use { i -> if (limit == Int.MAX_VALUE) i.readBytes() else ByteArray(limit).let { b -> var n = 0; while (n < limit) { val k = i.read(b, n, limit - n); if (k < 0) break; n += k }; b.copyOf(n) } }
    }

    private fun fb2Bytes(id: String, limit: Int): ByteArray? {
        val r = (index ?: buildIndex())[id] ?: return null
        val n = minOf(r.last + 1 - r.first, limit)
        val buf = mem?.copyOfRange(r.first, r.first + n) ?: raf!!.let { f -> ByteArray(n).also { f.seek(r.first.toLong()); f.readFully(it) } }
        return BookParser.base64(buf, 0, n)
    }

    private fun buildIndex(): Map<String, IntRange> {
        indexPasses++
        if (!zipped) raf = RandomAccessFile(file, "r")
        else {
            val e = names().entries.firstOrNull { it.key.lowercase().endsWith(".fb2") }?.value ?: return emptyMap<String, IntRange>().also { index = it }
            unzips++
            if (e.size in 0 until (8L shl 20)) mem = openZip().getInputStream(e).use { it.readBytes() }
            else {
                val t = File.createTempFile("book", ".fb2", tmpDir).also { tmp = it }
                openZip().getInputStream(e).use { i -> t.outputStream().use { o -> i.copyTo(o) } }
                raf = RandomAccessFile(t, "r")
            }
        }
        // ponytail: индекс строится по файлу целиком в памяти на время прохода (до размера fb2); потоковый поиск, если упремся в память
        val all = mem ?: raf!!.let { f -> ByteArray(f.length().toInt()).also { f.seek(0); f.readFully(it) } }
        return BookParser.fb2Binaries(all, null).also { index = it }
    }
}
