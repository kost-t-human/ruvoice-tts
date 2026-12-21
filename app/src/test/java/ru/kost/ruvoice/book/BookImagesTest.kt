package ru.kost.ruvoice.book

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class BookImagesTest {
    private val png = byteArrayOf(-119, 80, 78, 71, 1, 2, 3, 4)
    private val b64 = java.util.Base64.getMimeEncoder().encodeToString(png)
    private val fb2 = """<?xml version="1.0" encoding="utf-8"?><FictionBook xmlns:l="http://www.w3.org/1999/xlink"><description><title-info/></description>
        <body><section><p>А.</p><image l:href="#i2"/></section></body>
        <binary id="i1" content-type="image/png">AAAA</binary><binary id="i2" content-type="image/png">$b64</binary></FictionBook>""".toByteArray()

    private fun zip(vararg files: Pair<String, ByteArray>): ByteArray {
        val bo = ByteArrayOutputStream()
        ZipOutputStream(bo).use { z -> for ((n, c) in files) { z.putNextEntry(ZipEntry(n)); z.write(c); z.closeEntry() } }
        return bo.toByteArray()
    }

    @Test fun bytesFromFb2() {
        assertArrayEquals(png, BookImages.bytes(fb2, ImageRef("#i2", "")))
        assertNull(BookImages.bytes(fb2, ImageRef("#нет", "")))
        assertArrayEquals(png, BookImages.bytes(zip("a.fb2" to fb2), ImageRef("#i2", "")))
    }

    @Test fun bytesFromEpub() {
        val opf = """<package><manifest><item id="c" href="c.xhtml"/></manifest><spine><itemref idref="c"/></spine></package>"""
        val e = zip("OEBPS/c.xhtml" to "<html><body><p>Т.</p></body></html>".toByteArray(), "OEBPS/img/a.png" to png, "content.opf" to opf.toByteArray())
        assertArrayEquals(png, BookImages.bytes(e, ImageRef("OEBPS/img/a.png", "")))
        assertNull(BookImages.bytes(e, ImageRef("OEBPS/img/нет.png", "")))
    }
}
