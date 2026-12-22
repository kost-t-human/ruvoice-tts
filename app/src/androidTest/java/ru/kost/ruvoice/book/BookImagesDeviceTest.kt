package ru.kost.ruvoice.book

import android.graphics.Bitmap
import android.util.Log
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64

class BookImagesDeviceTest {
    private fun jpeg(w: Int, h: Int, q: Int = 50): ByteArray {
        val big = Bitmap.createBitmap(w, h, Bitmap.Config.RGB_565)
        val bo = ByteArrayOutputStream(); big.compress(Bitmap.CompressFormat.JPEG, q, bo); big.recycle()
        return bo.toByteArray()
    }

    @Test fun decodeDownsamples() {
        val bmp = BookImages.decode(jpeg(4000, 3000), 1080, 1920)
        assertNotNull(bmp)
        assertTrue("ширина ${bmp!!.width}", bmp.width <= 1080 && bmp.height <= 1920)
        assertEquals(Bitmap.Config.RGB_565, bmp.config)
        assertTrue("память ${bmp.allocationByteCount}", bmp.allocationByteCount < 10 * 1024 * 1024)
        val odd = BookImages.decode(jpeg(2161, 1001), 1080, 1920)!!
        assertTrue("нечетная ширина ${odd.width}", odd.width <= 1080)
        assertNull(BookImages.decode("<svg/>".toByteArray(), 1080, 1920))
        assertNull(BookImages.decode(ByteArray(0), 1080, 1920))
    }

    /** Типы из настоящих книг: GIF, WebP, BMP и JPEG в CMYK (epub из InDesign). Все 16x8, красные. SVG - null. */
    @Test fun typesDecode() {
        for ((n, s) in listOf(
            "gif" to "R0lGODdhEAAIAIEAAP8AAAAAAAAAAAAAACwAAAAAEAAIAAAIFQABCBxIsKDBgwgTKlzIsKHDhwgDAgA7",
            "webp" to "UklGRhwAAABXRUJQVlA4TA8AAAAvD8ABAAcQ/Y/+ByKi/wEA",
            "bmp" to "Qk22AQAAAAAAADYAAAAoAAAAEAAAAAgAAAABABgAAAAAAIABAADEDgAAxA4AAAAAAAAAAAAAAAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/AAD/",
            "cmyk" to "/9j/7gAOQWRvYmUAZAAAAAAA/9sAQwANCQoLCggNCwoLDg4NDxMgFRMSEhMnHB4XIC4pMTAuKS0sMzpKPjM2RjcsLUBXQUZMTlJTUjI+WmFaUGBKUVJP/8AAFAgACAAQBEMRAE0RAFkRAEsRAP/EABUAAQEAAAAAAAAAAAAAAAAAAAAH/8QAFBABAAAAAAAAAAAAAAAAAAAAAP/aAA4EQwBNAFkASwAAPwCnJgmCnAD/2Q==",
)) {
            val b = Base64.getDecoder().decode(s)
            assertEquals(n, 16 to 8, BookImages.size(b)); assertEquals(n, 16 to 8, ImageHead.size(b))
            val c = BookImages.decode(b, 100, 100)!!.getPixel(8, 4)
            assertTrue("$n: ${Integer.toHexString(c)}", android.graphics.Color.red(c) > 200 && android.graphics.Color.green(c) < 60 && android.graphics.Color.blue(c) < 60)
        }
    }

    @Test fun sizeWithoutDecode() {
        val f = File.createTempFile("img", ".fb2")
        try {
            val j = Base64.getEncoder().encodeToString(jpeg(1600, 1200))
            f.writeText("<FictionBook><body><section><image href=\"#a\"/></section></body><binary id=\"a\">$j</binary></FictionBook>")
            BookImageSource(f).use { s ->
                assertEquals(1600 to 1200, s.size(ImageRef("#a", "")))
                assertNull(s.size(ImageRef("#нет", "")))
            }
        } finally { f.delete() }
    }

    @Test fun chapterOf50Images() {
        val f = File.createTempFile("img50", ".fb2")
        try {
            val noise = Bitmap.createBitmap(800, 600, Bitmap.Config.RGB_565)
            val rnd = java.util.Random(1); noise.setPixels(IntArray(800 * 600) { rnd.nextInt() or (0xFF shl 24) }, 0, 800, 0, 0, 800, 600)
            val one = ByteArrayOutputStream().also { noise.compress(Bitmap.CompressFormat.JPEG, 70, it) }.toByteArray()
            val sb = StringBuilder("<FictionBook><body><section>")
            for (i in 1..50) sb.append("<p>т</p><image href=\"#i$i\"/>")
            sb.append("</section></body>")
            val enc = Base64.getMimeEncoder().encodeToString(one)
            for (i in 1..50) sb.append("<binary id=\"i$i\">$enc</binary>")
            f.writeText(sb.append("</FictionBook>").toString())
            val s = BookImageSource(f)
            val t00 = System.nanoTime(); s.bytes(ImageRef("#i1", "")); val indexMs = (System.nanoTime() - t00) / 1_000_000
            val t0 = System.nanoTime()
            for (i in 1..50) assertNotNull(s.size(ImageRef("#i$i", "")))
            val sizeMs = (System.nanoTime() - t0) / 1_000_000
            val t1 = System.nanoTime(); val bmp = s.decode(ImageRef("#i7", ""), 1080, 1920); val decMs = (System.nanoTime() - t1) / 1_000_000
            Log.i("BookImagesDeviceTest", "file=${f.length()} firstBytesWithIndexMs=$indexMs size50Ms=$sizeMs bytesDecodeOneMs=$decMs passes=${s.indexPasses}")
            assertNotNull(bmp); s.close()
        } finally { f.delete() }
    }

    @Test fun sizeFromPrefixMatchesFull() {
        val f = File.createTempFile("imgp", ".fb2")
        try {
            val noise = Bitmap.createBitmap(1200, 900, Bitmap.Config.RGB_565)
            val rnd = java.util.Random(2); noise.setPixels(IntArray(1200 * 900) { rnd.nextInt() or (0xFF shl 24) }, 0, 1200, 0, 0, 1200, 900)
            val big = ByteArrayOutputStream().also { noise.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
            val png = ByteArrayOutputStream().also { noise.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
            assertTrue(big.size > 100_000 && png.size > 100_000)
            val e = Base64.getMimeEncoder()
            f.writeText("<FictionBook><body/><binary id=\"j\">${e.encodeToString(big)}</binary><binary id=\"p\">${e.encodeToString(png)}</binary><binary id=\"s\">${e.encodeToString(jpeg(30, 20))}</binary></FictionBook>")
            BookImageSource(f).use { s ->
                for (id in listOf("j", "p", "s")) { val r = ImageRef("#$id", ""); assertEquals(id, BookImages.size(s.bytes(r)!!), s.size(r)) }
                assertEquals(1200 to 900, s.size(ImageRef("#j", "")))
            }
        } finally { f.delete() }
    }
}
