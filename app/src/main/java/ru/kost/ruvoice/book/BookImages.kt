package ru.kost.ruvoice.book

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import java.io.ByteArrayOutputStream

/** Декодирование картинок. Доступ к байтам книги - BookImageSource. */
object BookImages {
    /** Размеры (ширина, высота) без декодирования пикселей; null для SVG и битых данных. */
    fun size(bytes: ByteArray): Pair<Int, Int>? = try {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
        if (o.outWidth > 0 && o.outHeight > 0) o.outWidth to o.outHeight else null
    } catch (e: Exception) { null }

    /** Декодирует с уменьшением (степень двойки), результат не шире maxW и не выше maxH; JPEG в RGB_565. SVG и битые данные дают null,
     *  OutOfMemoryError уходит вызывающему. */
    fun decode(bytes: ByteArray, maxW: Int, maxH: Int): Bitmap? = try {
        val (w, h) = size(bytes) ?: return null
        var s = 1
        while ((w + s - 1) / s > maxW || (h + s - 1) / s > maxH) s *= 2
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply {
            inSampleSize = s; inPreferredConfig = if (isJpeg(bytes)) Bitmap.Config.RGB_565 else Bitmap.Config.ARGB_8888
        })
    } catch (e: Exception) { null }

    /** На белом: у чертежей и гравюр в png бывает прозрачный фон, в JPEG он стал бы черным. */
    fun jpeg(pic: Bitmap): ByteArray {
        val b = if (!pic.hasAlpha()) pic else Bitmap.createBitmap(pic.width, pic.height, Bitmap.Config.RGB_565).also { c -> Canvas(c).apply { drawColor(Color.WHITE); drawBitmap(pic, 0f, 0f, null) } }
        return ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()
    }

    /** Миниатюра [w] на [h] в JPEG, лишнее по краям срезано; null - не картинка. */
    fun thumb(bytes: ByteArray, w: Int, h: Int): ByteArray? {
        val pic = decode(bytes, w * 2, h * 2) ?: return null; val k = maxOf(w.toFloat() / pic.width, h.toFloat() / pic.height)
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.RGB_565)
        Canvas(out).apply { drawColor(Color.WHITE); translate((w - pic.width * k) / 2, (h - pic.height * k) / 2); scale(k, k); drawBitmap(pic, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG)) }
        pic.recycle()
        return jpeg(out)
    }

    /** JPEG декодируется в RGB_565 (2 байта на пиксель), остальное в ARGB_8888 (4). */
    fun isJpeg(bytes: ByteArray) = bytes.size > 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()
}
