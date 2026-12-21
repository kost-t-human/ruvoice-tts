package ru.kost.ruvoice.book

import android.graphics.Bitmap
import android.graphics.BitmapFactory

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

    /** JPEG декодируется в RGB_565 (2 байта на пиксель), остальное в ARGB_8888 (4). */
    fun isJpeg(bytes: ByteArray) = bytes.size > 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()
}
