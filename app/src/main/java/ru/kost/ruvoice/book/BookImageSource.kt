package ru.kost.ruvoice.book

import android.graphics.Bitmap
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile

/**
 * Картинки открытой книги любого формата ([BookOpen]). Файл не читается целиком на каждую картинку: fb2 индексируется одним
 * проходом (id -> диапазон base64), из архива берется запись. Все методы synchronized (верстка и плеер).
 * tmpDir - куда разжать книгу из архива (по умолчанию системный temp).
 */
class BookImageSource(private val file: File, private val tmpDir: File? = null) : Closeable {
    companion object {
        private const val MAX = 64 shl 20      // картинка больше не показывается
        private const val PREFIX = 64 * 1024   // для size(): заголовка хватает почти всегда, иначе читаем целиком

        /** Удаляет book*.fb2, оставшиеся в tmpDir от умерших процессов. Времянки своего процесса не трогает, поэтому звать можно всегда. */
        fun cleanupStale(tmpDir: File? = null) {
            (tmpDir ?: File(System.getProperty("java.io.tmpdir") ?: return)).listFiles { f -> f.name.startsWith("book") && f.name.endsWith(".fb2") && !f.name.startsWith(BookZip.MINE) }?.forEach { it.delete() }
        }
    }
    // Счетчики для тестов: проходов по fb2 и разжатий fb2.zip.
    internal var indexPasses = 0; internal var unzips = 0; internal var sizeComputes = 0
    /** Крючок тестов, может бросить OutOfMemoryError: "bytes" - чтение байтов, "open" - книга открывается, "index" - проход по fb2, "size" - расчет размера. */
    @Volatile internal var fault: ((String) -> Unit)? = null
    private var closed = false

    // открывается при первом обращении к картинке; epub - архив, fb2 - файл и места картинок в нем, у остальных разборщик
    private var place: BookPlace? = null
    private var zip: BookZip? = null
    private var other: HtmlConverter? = null
    private var raf: RandomAccessFile? = null
    private var index: Map<String, Cut>? = null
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
            ref.key.startsWith("data:") -> BookParser.dataBytes(ref.key, limit)
            ref.key.startsWith("#") -> fb2Bytes(ref.key.substring(1), limit)
            else -> { place(); other?.image(ref.key, limit) ?: zip?.let { z -> z.find(ref.key)?.let { z.head(it, minOf(limit, MAX)) } } }
        }
    } catch (e: InterruptedException) { Thread.currentThread().interrupt(); throw OutOfMemoryError("прервано") }   // не ответ о картинке, запоминать его нельзя
    catch (e: Exception) { null }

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
        other?.close(); zip?.close(); raf?.close(); place?.close(); other = null; zip = null; raf = null; place = null; index = null
    }

    /** Файл, в котором книгу не узнать, читается как просто архив. Нет места на диске - сбой временный, как нехватка памяти:
     *  снова попробуем в следующей верстке. Поля заполняются, только когда открылось все. */
    private fun place(): BookPlace = place ?: oncePerEpoch("book") {
        val p = try { BookOpen.place(file, file.name, tmpDir) }
            catch (e: BookError) { if (e.reason == BookError.Reason.NO_SPACE) throw OutOfMemoryError("$e"); BookPlace(BookFormat.EPUB, file, file.name) }
            catch (e: BookChoice) { BookPlace(BookFormat.EPUB, file, file.name) }
        var z: BookZip? = null
        try {
            z = if (p.format == BookFormat.EPUB) BookZip(p.file) else p.zip
            fault?.invoke("open"); other = BookOpen.converter(p)
        } catch (e: Throwable) { z?.close(); p.close(); throw e }
        zip = z; place = p; if (p.temps.isNotEmpty()) unzips++
        p
    }

    private fun fb2Bytes(id: String, limit: Int): ByteArray? {
        val r = (index ?: oncePerEpoch("") { buildIndex() })[id] ?: return null
        return r.base64(raf!!, limit)
    }

    private fun buildIndex(): Map<String, Cut> {
        indexPasses++
        val f = place().file; if (raf == null) raf = RandomAccessFile(f, "r")
        fault?.invoke("index")
        return f.inputStream().use { BookParser.fb2Binaries(it, null) }.also { index = it }
    }
}
