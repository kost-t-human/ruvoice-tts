package ru.kost.ruvoice.reader

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.LightingColorFilter
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Process
import android.provider.DocumentsContract.Document
import android.system.ErrnoException
import android.system.Os
import android.util.LruCache
import android.view.View
import android.widget.TextView
import android.util.TypedValue
import androidx.core.graphics.drawable.RoundedBitmapDrawableFactory
import ru.kost.ruvoice.book.BookBytes
import ru.kost.ruvoice.book.BookCover
import ru.kost.ruvoice.book.BookImages
import ru.kost.ruvoice.book.CoverCache
import ru.kost.ruvoice.library.LibBook
import ru.kost.ruvoice.library.LibRules
import ru.kost.ruvoice.library.Library
import ru.kost.ruvoice.player.PlayerPrefs
import kotlin.math.roundToInt
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.Future

/** Обложки в строках списка книг, одни на обе вкладки. Главный поток; файлы читает свой фоновый, по одной книге и только для
 * строк, которые на экране. Обложка рисуется поверх буквы: строка не меняется, и чтец о ней не узнает. */
class Covers(private val a: Activity) {
    /** Книга строки. [stamp] - размер и время файла, null - узнать у самого файла. */
    class Book(val id: String, val stamp: String?, val uri: () -> Uri)
    /** Что узнали о книге: [pic] null - обложки нет; [stamp] null - файл не прочелся; [turn] - в какой показ экрана. */
    private class Got(val stamp: String?, val pic: Bitmap?, val turn: Int)

    private val cache = CoverCache(File(a.cacheDir, "covers"))
    // один экран строк с запасом: вернулся на строку назад - обложка сразу
    private val seen = object : LruCache<String, Got>(2 shl 20) { override fun sizeOf(id: String, g: Got) = 200 + (g.pic?.allocationByteCount ?: 0) }
    private val main = Handler(Looper.getMainLooper())
    private val slots = LinkedHashSet<Slot>()
    private var on = false
    private var dim = false
    private var turn = 0
    private var size = 100; private var whole = false

    /** Экран показали: настройки могли сменить, а файлы заменить. */
    fun start() {
        val p = PlayerPrefs(a); turn++; on = p.covers; whole = p.fullTitles
        if (size != p.coverSize) { size = p.coverSize; seen.evictAll() }
        dim = ReadingPrefs(a).dimImagesAtNight && a.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        slots.forEach { it.show() }
    }
    fun stop() { on = false; slots.forEach { it.stop() } }

    /** Место обложки [v] в строке и название [title]: сколько в нем строк, когда целиком не просили - [lines]. */
    inner class Slot(private val v: TextView, private val title: TextView, private val lines: Int) : View.OnAttachStateChangeListener {
        private var book: Book? = null
        private var job: Future<*>? = null
        private var drawn: Pair<Bitmap, Boolean>? = null
        init { v.addOnAttachStateChangeListener(this) }

        /** null - книги нет или до файла не дотянуться: остается буква. */
        fun put(b: Book?) { if (b?.id != book?.id) stop(); book = b; show() }

        override fun onViewAttachedToWindow(v: View) { slots += this; show() }
        /** Строка ушла с экрана, ее книга больше не читается. */
        override fun onViewDetachedFromWindow(v: View) { slots -= this; stop() }
        fun stop() { job?.cancel(true); job = null }

        private fun fit() {
            val dm = a.resources.displayMetrics.density; val w = (46 * size / 100 * dm).roundToInt()
            if (v.layoutParams.width != w) { stop(); v.setTextSize(TypedValue.COMPLEX_UNIT_PX, 22 * size / 100 * dm); v.layoutParams = v.layoutParams.apply { width = w; height = (64 * size / 100 * dm).roundToInt() }; drawn = null; v.overlay.clear() }
            val n = if (whole) Int.MAX_VALUE else lines; if (title.maxLines != n) title.maxLines = n   // та же строка заново не верстается: чтец заметил бы
        }

        fun show() {
            fit()
            val b = book.takeIf { on }; val got = b?.let { seen[it.id] }
            draw(got?.pic)
            if (b == null || job != null || this !in slots) return
            if (got != null && (if (b.stamp != null && got.stamp != null) got.stamp == b.stamp else got.turn == turn)) return
            val n = turn; val w = v.layoutParams.width; val h = v.layoutParams.height
            job = io.submit { look(b, n, w, h)?.let { g -> main.post { seen.put(b.id, g); if (book?.id == b.id) { job = null; show() } } } }
        }

        private fun draw(pic: Bitmap?) {
            val want = pic?.let { it to dim }; if (want == drawn) return
            drawn = want; v.overlay.clear()
            if (pic != null) v.overlay.add(RoundedBitmapDrawableFactory.create(a.resources, pic).apply {
                cornerRadius = 4 * a.resources.displayMetrics.density   // как у bg_cover
                setBounds(0, 0, v.layoutParams.width, v.layoutParams.height)
                if (dim) colorFilter = LightingColorFilter(0xFFD9D9D9.toInt(), 0)   // как картинки на странице
            })
        }
    }

    /** Обложка для значка на главном экране, сторона [px]; null - ее нет. Лаунчер срезает с каждого края по шестой части, поэтому
     * по ширине обложка стоит между ними. [then] - на главном потоке. */
    fun icon(b: Book?, px: Int, then: (Bitmap?) -> Unit) = io.execute {
        val pic = try {
            b?.let { make(it.uri(), px * 2 / 3, px) }?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }?.let { c ->
                Bitmap.createBitmap(px, px, Bitmap.Config.RGB_565).also { Canvas(it).drawBitmap(c, (px - c.width) / 2f, 0f, null) }
            }
        } catch (e: Exception) { null } catch (e: OutOfMemoryError) { null }
        main.post { then(pic) }
    }

    // --- фоновый поток ---

    /** null - чтение отменили. */
    private fun look(b: Book, n: Int, w: Int, h: Int): Got? = try {
        val uri = b.uri(); val stamp = b.stamp ?: stamp(uri); val old = seen[b.id]
        if (old != null && old.stamp == stamp) Got(stamp, old.pic, n)
        else cache.get("${b.id} $stamp $w 2") { make(uri, w, h) }.let { j ->
            if (Thread.interrupted()) null
            else Got(stamp, j?.let { BitmapFactory.decodeByteArray(it, 0, it.size, BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 }) }, n)
        }
    } catch (e: InterruptedException) { null }
        catch (e: Exception) { Got(null, null, n) } catch (e: OutOfMemoryError) { Got(null, null, n) }   // не прочелся: в другой раз

    private fun make(uri: Uri, w: Int, h: Int): ByteArray? = find(a, uri)?.let { BookImages.thumb(it.bytes, w, h) }

    /** То же, что знает о файле библиотека ([of]). */
    private fun stamp(uri: Uri): String = if (uri.scheme == "file") File(uri.path!!).run { "${length()} ${lastModified()}" }
        else a.contentResolver.query(uri, arrayOf(Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED), null, null, null)?.use { c ->
            fun long(name: String) = c.getColumnIndex(name).let { if (it < 0 || c.isNull(it)) -1 else c.getLong(it) }
            if (c.moveToFirst()) "${long(Document.COLUMN_SIZE)} ${long(Document.COLUMN_LAST_MODIFIED)}" else null
        } ?: throw FileNotFoundException()

    /** Файл, отданный системой. Os.pread, а не канал: тот закрывается, когда поток прерывают. */
    private class Fd(private val fd: ParcelFileDescriptor) : BookBytes {
        override val length = fd.statSize
        override fun read(pos: Long, b: ByteArray, off: Int, len: Int): Int {
            var k = 0
            try { while (k < len) { val r = Os.pread(fd.fileDescriptor, b, off + k, len - k, pos + k); if (r <= 0) break; k += r } } catch (e: ErrnoException) { throw IOException(e) }
            return k
        }
        override fun close() = fd.close()
    }

    companion object {
        val SIZES = listOf(100, 150, 200)

        /** Обложка книги [uri] или первая ее картинка. Не на главном потоке; файл не прочелся - [IOException]. */
        internal fun find(ctx: Context, uri: Uri): BookCover.Found? = (ctx.contentResolver.openFileDescriptor(uri, "r") ?: throw FileNotFoundException()).use { fd ->
            // длины нет у потока: с места на место по нему не перейти
            if (fd.statSize < 0) null else BookCover.look(Fd(fd), ctx.cacheDir)
        }
        private val io = Executors.newSingleThreadExecutor { r -> Thread({ Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND); r.run() }, "covers") }

        fun of(b: LibBook) = Book(b.file, "${b.size} ${b.time}") { Library.uri(b) }
        /** Книга из последних; null - она в облаке: ради обложки ее пришлось бы скачать. */
        fun of(uri: String): Book? = if (uri.startsWith("file:") || LibRules.tree(uri) != null || uri.startsWith("content://com.android.")) Book(Library.file(uri) ?: uri, null) { Uri.parse(uri) } else null
    }
}
