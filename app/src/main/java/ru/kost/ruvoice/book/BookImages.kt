package ru.kost.ruvoice.book

import android.graphics.Bitmap
import android.graphics.BitmapFactory

/** Ленивая загрузка картинок книги: в BookDoc хранятся только ссылки. */
object BookImages {
    /** Байты картинки из файла книги (весь файл целиком); null, если картинки нет. */
    fun bytes(book: ByteArray, ref: ImageRef): ByteArray? = try { BookParser.imageBytes(book, ref) } catch (e: Exception) { null }

    /** Декодирует с уменьшением (степень двойки), чтобы вписать в maxW x maxH; SVG и битые данные дают null. */
    fun decode(bytes: ByteArray, maxW: Int, maxH: Int): Bitmap? = try {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
        if (o.outWidth <= 0 || o.outHeight <= 0) null else {
            var s = 1
            while (o.outWidth / s > maxW || o.outHeight / s > maxH) s *= 2
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = s })
        }
    } catch (e: Exception) { null } catch (e: OutOfMemoryError) { null }
}
