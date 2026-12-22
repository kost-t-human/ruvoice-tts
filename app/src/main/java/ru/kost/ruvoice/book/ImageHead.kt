package ru.kost.ruvoice.book

import java.io.InputStream

/** Размер картинки по заголовку файла: разбору книги пиксели не нужны, а BitmapFactory нет в тестах на JVM. Тип - по
 *  первым байтам, расширение и content-type в книгах врут. */
internal object ImageHead {
    /** Столько байтов хватает почти всегда: у JPEG впереди бывают EXIF и профиль. */
    const val LIMIT = 64 * 1024

    /** (ширина, высота) или null: SVG, WMF, TIFF, битое, заголовок длиннее [b]. */
    fun size(b: ByteArray): Pair<Int, Int>? {
        fun u(i: Int) = b[i].toInt() and 0xFF
        fun le(i: Int) = u(i) or (u(i + 1) shl 8)
        fun be(i: Int) = (u(i) shl 8) or u(i + 1)
        fun has(s: String, at: Int = 0) = b.size >= at + s.length && s.indices.all { u(at + it) == s[it].code }
        val r = when {
            has("\u0089PNG") && b.size >= 24 -> (be(16) shl 16 or be(18)) to (be(20) shl 16 or be(22))
            has("GIF8") && b.size >= 10 -> le(6) to le(8)
            has("BM") && b.size >= 26 -> (le(18) or (le(20) shl 16)) to Math.abs(le(22) or (le(24) shl 16))   // высота бывает отрицательной
            has("RIFF") && has("WEBP", 8) && b.size >= 30 -> when {
                has("VP8X", 12) -> (le(24) or (u(26) shl 16)) + 1 to (le(27) or (u(29) shl 16)) + 1
                has("VP8L", 12) -> (le(21) and 0x3FFF) + 1 to ((le(22) or (u(24) shl 16) shr 6) and 0x3FFF) + 1
                else -> (le(26) and 0x3FFF) to (le(28) and 0x3FFF)
            }
            BookImages.isJpeg(b) -> {
                var i = 2; var found: Pair<Int, Int>? = null
                while (i + 9 <= b.size && u(i) == 0xFF) {
                    val m = u(i + 1)
                    if (m == 0xFF) { i++; continue }                       // заполнение
                    if (m == 1 || m in 0xD0..0xD8) { i += 2; continue }    // маркеры без длины
                    if (m in 0xC0..0xCF && m != 0xC4 && m != 0xC8 && m != 0xCC) { found = be(i + 7) to be(i + 5); break }
                    i += 2 + be(i + 2)
                }
                found
            }
            else -> null
        }
        return r?.takeIf { it.first > 0 && it.second > 0 }
    }
}

/** Не больше [limit] первых байтов потока. */
internal fun InputStream.head(limit: Int): ByteArray {
    val b = ByteArray(limit); var n = 0
    while (n < limit) { val k = read(b, n, limit - n); if (k < 0) break; n += k }
    return b.copyOf(n)
}
