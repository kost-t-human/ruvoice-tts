package ru.kost.ruvoice.reader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.VisibleForTesting
import ru.kost.ruvoice.R
import ru.kost.ruvoice.UserError
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import java.util.concurrent.Executors
import kotlin.math.sqrt

/** Своя картинка вместо ровного фона страницы, у светлых тем одна, у темных другая ([ReadingPrefs.paperDay], [ReadingPrefs.paperNight]).
 *  Копии лежат в filesDir/papers размером с экран. В имени файла цвета картинки ([Tones]): по ним цвет текста известен сразу, саму ее для
 *  этого не читают. */
object Paper {
    /** Цвет в среднем и цвета самых темных и светлых мест. */
    class Tones(val mid: Int, val low: Int, val high: Int)
    /** Картинка [name] у темы: [tile] - плиткой, [veil] - полупрозрачный фон темы поверх нее. */
    data class Look(val name: String, val tile: Boolean, val veil: Int)

    @VisibleForTesting internal var testDir: File? = null
    fun dir(ctx: Context) = testDir ?: File(ctx.filesDir, "papers")
    private val NAME = Regex("([0-9a-f]{6})-([0-9a-f]{6})-([0-9a-f]{6})-\\d{1,20}\\.jpg")
    /** null - это не имя картинки: настройку приносит и чужой файл. */
    fun tones(name: String): Tones? = if (name.isEmpty()) null else NAME.matchEntire(name)?.run { groupValues.drop(1).map { it.toInt(16) or (0xFF shl 24) } }?.let { (m, l, h) -> Tones(m, l, h) }
    fun file(dir: File, name: String): File? = if (tones(name) == null) null else File(dir, name).takeIf { it.isFile }

    /** Скопировать картинку [uri] в [dir]; имя копии. Остаются еще картинки [keep]: нынешние и та, что вернет "Отменить". Не на главном потоке. */
    fun add(ctx: Context, dir: File, uri: Uri, keep: Set<String>): String {
        val m = ctx.resources.displayMetrics; val short = minOf(m.widthPixels, m.heightPixels); val long = maxOf(m.widthPixels, m.heightPixels)
        val pic = try { read(ctx, uri, short, long) } catch (e: Exception) { throw bad() } catch (e: OutOfMemoryError) { throw bad() }
        val name = toned(pic).run { listOf(mid, low, high).joinToString("-") { "%06x".format(it and 0xFFFFFF) } } + "-${System.currentTimeMillis()}.jpg"
        dir.mkdirs(); val tmp = File(dir, "tmp")
        // false - кончилось место: обрезок картинкой не станет
        try { if (!tmp.outputStream().use { pic.compress(Bitmap.CompressFormat.JPEG, 92, it) } || !tmp.renameTo(File(dir, name))) throw IOException() }
        catch (e: IOException) { throw UserError("картинка не записана", R.string.rec_no_space, cause = e) } finally { tmp.delete(); pic.recycle() }
        dir.list()?.forEach { if (it != name && it !in keep) File(dir, it).delete() }
        return name
    }
    private fun bad() = UserError("не картинка", R.string.ps_paper_bad)

    /** Во сколько раз уменьшить снимок [w] на [h]: больше экрана он не нужен, а меньший остается какой есть, им мостят. */
    @VisibleForTesting internal fun scale(w: Int, h: Int, short: Int, long: Int): Float =
        minOf(1f, maxOf(short / minOf(w, h).toFloat(), long / maxOf(w, h).toFloat()), sqrt(2.5f * short * long / w / h))

    private fun read(ctx: Context, uri: Uri, short: Int, long: Int): Bitmap {
        val pic = if (Build.VERSION.SDK_INT >= 28) ImageDecoder.decodeBitmap(ImageDecoder.createSource(ctx.contentResolver, uri)) { d, info, _ ->
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            info.size.run { val k = scale(width, height, short, long); if (k < 1f) d.setTargetSize((width * k).toInt().coerceAtLeast(1), (height * k).toInt().coerceAtLeast(1)) }
        } else {   // ponytail: до Android 9 снимок, повернутый одной меткой EXIF, ляжет боком
            fun open(o: BitmapFactory.Options) = (ctx.contentResolver.openInputStream(uri) ?: throw FileNotFoundException()).use { BitmapFactory.decodeStream(it, null, o) }
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }; open(o)
            if (o.outWidth <= 0) throw bad()
            val k = scale(o.outWidth, o.outHeight, short, long); var s = 1; while (2 * s * k <= 1f) s *= 2
            open(BitmapFactory.Options().apply { inSampleSize = s }) ?: throw bad()
        }
        if (!pic.hasAlpha()) return pic
        return Bitmap.createBitmap(pic.width, pic.height, Bitmap.Config.ARGB_8888).also { Canvas(it).run { drawColor(-1); drawBitmap(pic, 0f, 0f, null) }; pic.recycle() }   // сквозь прозрачное видна белая бумага
    }

    /** Средний цвет и края: из 64 клеток четвертые с каждого конца, чтобы одна точка ничего не решала. */
    private fun toned(pic: Bitmap): Tones {
        val small = Bitmap.createScaledBitmap(pic, 64, 64, true); val px = IntArray(64 * 64).also { small.getPixels(it, 0, 64, 0, 0, 64, 64) }
        fun mean(at: List<Int>) = listOf(16, 8, 0).fold(0xFF) { c, sh -> (c shl 8) or at.sumOf { px[it] shr sh and 255 } / at.size }
        val cells = (0 until 64).map { c -> mean((0 until 64).map { (c / 8 * 8 + it / 8) * 64 + c % 8 * 8 + it % 8 }) }.sortedBy(::luminance)
        return Tones(mean(px.indices.toList()), cells[3], cells[60])
    }

    private val worker by lazy { Executors.newSingleThreadExecutor() }   // по одному: ползунок шлет подряд, последним остается последний
    private val adder by lazy { Executors.newSingleThreadExecutor() }
    /** Очередь, в которой картинки добавляют: две подряд не сотрут друг друга, и остается выбранная последней. У листов своя: из облака картинка
     * едет долго, а то и не приедет.
     * ponytail: не приедет - следующие ждут за ней, пока приложение не закроют; чтение вынести из очереди, если пожалуются. */
    fun queue(job: () -> Unit) = adder.execute(job)
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private var last: Pair<Any, WeakReference<Bitmap>>? = null

    /** Последняя просьба каждого экрана. */
    private val asked = WeakHashMap<Context, Any>()

    /** Лист [look] размером с окно [w] на [h] отдать в [done], оба на главном потоке. Только что показанный отдается сразу, а ответ на прежнюю
     * просьбу того же экрана [ctx], который мог бы прийти после него, не приходит вовсе. null - картинки нет. */
    fun sheet(ctx: Context, look: Look?, w: Int, h: Int, dir: File = dir(ctx), done: (Bitmap?) -> Unit) {
        val turn = Any(); asked[ctx] = turn; val f = look?.let { file(dir, it.name) }
        if (f == null || w <= 0 || h <= 0) return done(null)
        val key = Triple(look, w, h)
        last?.takeIf { it.first == key }?.second?.get()?.let { return done(it) }
        worker.execute { val b = bake(f, look, w, h); main.post { if (b != null) last = key to WeakReference(b); if (asked[ctx] === turn) done(b) } }
    }

    /** Картинка [f] и пелена уже слитыми: странице остается одно копирование. null - не хватило памяти. */
    private fun bake(f: File, look: Look, w: Int, h: Int): Bitmap? = try {
        BitmapFactory.decodeFile(f.path)?.let { pic ->
            val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888); val c = Canvas(out); val p = Paint(Paint.FILTER_BITMAP_FLAG)
            if (look.tile) c.drawPaint(p.apply { shader = BitmapShader(pic, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT) })
            else maxOf(w / pic.width.toFloat(), h / pic.height.toFloat()).let { k -> val x = (w - pic.width * k) / 2; val y = (h - pic.height * k) / 2; c.drawBitmap(pic, null, RectF(x, y, w - x, h - y), p) }
            c.drawColor(look.veil); pic.recycle()
            // память видеокарты вместо кучи; в записанный Picture такую картинку система берет с Android 9
            (if (Build.VERSION.SDK_INT >= 28) out.copy(Bitmap.Config.HARDWARE, false)?.also { out.recycle() } else null) ?: out.also { it.prepareToDraw() }
        }
    } catch (e: OutOfMemoryError) { null }
}
