package ru.kost.ruvoice.book

import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

class BookParserDeviceTest {
    @Test fun parsesLargeBookFast() {
        val dir = File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, "books-test")
        val f = dir.listFiles()?.firstOrNull { it.isFile }
        assumeTrue("Положи книгу в ${dir.path} (files/books-test/ приложения)", f != null)
        val bytes = f!!.readBytes()
        val t0 = System.nanoTime()
        val doc = BookParser.parse(bytes, f.name)
        val ms = (System.nanoTime() - t0) / 1_000_000
        Log.i("BookParserDeviceTest", "file=${f.name} bytes=${bytes.size} length=${doc.length} chapters=${doc.chapters.size} ms=$ms")
        assertTrue("разбор $ms мс", ms < 3000)
        assertTrue("глав ${doc.chapters.size}", doc.chapters.size > 1)
    }
}
