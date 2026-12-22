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
    /** Крючок тестов, может бросить OutOfMemoryError: "bytes" - чтение байтов, "index" - проход по fb2, "size" - расчет размера. */
    @Volatile internal var fault: ((String) -> Unit)? = null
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
    /** Нехватка памяти в size() по ключу картинки ("" - проход по всему fb2, один счет на источник): сколько раз, в какой эпохе. */
    private val ooms = HashMap<String, Pair<Int, Int>>()
    @Volatile private var epoch = 0

    /** Новая верстка: size() снова попробует картинки, на которых не хватило памяти меньше трех раз. До этого вызова ответ
     *  size() не меняется, иначе страницы и layout главы разошлись бы. Без замка: зовется с главного потока. */
    fun forgetOoms() { epoch++ }

    /** После OutOfMemoryError бросает его сразу, не вызывая [f], до следующей эпохи, после третьего - всегда. */
    private inline fun <T> oncePerEpoch(key: String, f: () -> T): T {
        val e = epoch; val (n, last) = ooms[key] ?: (0 to -1)
        if (n >= 3 || last == e) throw OutOfMemoryError("уже не хватило памяти: $key")
        return try { f() } catch (x: OutOfMemoryError) { ooms[key] = n + 1 to e; throw x }
    }

    fun bytes(ref: ImageRef): ByteArray? = try { bytesOrOom(ref) } catch (e: OutOfMemoryError) { null }   // огромный fb2: картинок нет, книга живет

    /** Как bytes, но нехватку памяти пробрасывает: вызывающий отличит временный сбой от отсутствующей картинки. */
    @Synchronized fun bytesOrOom(ref: ImageRef): ByteArray? = load(ref, Int.MAX_VALUE)

    private fun load(ref: ImageRef, limit: Int): ByteArray? = try {
        fault?.invoke("bytes")
        when {
            closed || ref.key.isEmpty() -> null
            ref.key.startsWith("data:") -> ref.key.substringAfter(";base64,", "").toByteArray().let { BookParser.base64(it, 0, it.size) }
            ref.key.startsWith("#") -> fb2Bytes(ref.key.substring(1), limit)
            zipped -> epubBytes(ref.key, limit)
            else -> null
        }
    } catch (e: Exception) { null }

    /** Нехватка памяти (на байтах или в BitmapFactory) не уходит в поток верстки: null до forgetOoms, после третьей
     *  навсегда, огромный fb2 не перечитывается вечно. */
    @Synchronized fun size(ref: ImageRef): Pair<Int, Int>? = if (sizes.containsKey(ref)) sizes[ref] else try {
        oncePerEpoch(ref.key) {
            sizeComputes++
            fault?.invoke("size")
            (load(ref, PREFIX)?.let(BookImages::size) ?: bytesOrOom(ref)?.let(BookImages::size)).also { sizes[ref] = it; ooms.remove(ref.key) }
        }
    } catch (e: OutOfMemoryError) { null }

    /** Без замка: под ним только чтение байтов (bytes), BitmapFactory не держит верстку и size() других потоков. */
    fun decode(ref: ImageRef, maxW: Int, maxH: Int): Bitmap? = try { bytesOrOom(ref)?.let { BookImages.decode(it, maxW, maxH) } } catch (e: OutOfMemoryError) { null }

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
        openZip().getInputStream(e).use { i -> if (limit == Int.MAX_VALUE) i.readBytes() else i.head(limit) }
    }

    private fun fb2Bytes(id: String, limit: Int): ByteArray? {
        val r = (index ?: oncePerEpoch("") { buildIndex() })[id] ?: return null
        val n = minOf(r.last + 1 - r.first, limit)
        val buf = mem?.copyOfRange(r.first, r.first + n) ?: raf!!.let { f -> ByteArray(n).also { f.seek(r.first.toLong()); f.readFully(it) } }
        return BookParser.base64(buf, 0, n)
    }

    private fun buildIndex(): Map<String, IntRange> {
        indexPasses++
        if (mem != null || raf != null) Unit   // повтор после OutOfMemoryError ниже: файл уже открыт или разжат
        else if (!zipped) raf = RandomAccessFile(file, "r")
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
        fault?.invoke("index")
        val all = mem ?: raf!!.let { f -> ByteArray(f.length().toInt()).also { f.seek(0); f.readFully(it) } }
        return BookParser.fb2Binaries(all, null).also { index = it }
    }
}
