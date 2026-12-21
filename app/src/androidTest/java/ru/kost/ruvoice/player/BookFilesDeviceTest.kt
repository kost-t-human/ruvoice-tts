package ru.kost.ruvoice.player

import android.net.Uri
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class BookFilesDeviceTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val src = File(ctx.cacheDir, "test-books/t.fb2")
    private var copy: Uri? = null

    @After fun cleanup() {
        src.delete()
        copy?.path?.let { File(it).delete() }
    }

    @Test fun copiesWithoutPermission() {
        src.parentFile!!.mkdirs(); src.writeBytes(ByteArray(1000) { (it * 7).toByte() })
        val uri = FileProvider.getUriForFile(ctx, "ru.kost.ruvoice.debugfiles", src)
        val r = BookFiles.persist(ctx, uri); copy = r
        assertEquals("file", r.scheme)
        assertEquals(File(ctx.filesDir, "books").canonicalPath, File(r.path!!).parentFile!!.canonicalPath)
        assertArrayEquals(src.readBytes(), File(r.path!!).readBytes())
    }

    @Test fun persistIdempotent() {
        val f = File(ctx.filesDir, "books/idem.txt"); f.parentFile!!.mkdirs(); f.writeText("x")
        try {
            val u = Uri.fromFile(f)
            assertEquals(u, BookFiles.persist(ctx, u))
            assertEquals(1, f.parentFile!!.listFiles { x -> x.name.startsWith("idem") }!!.size)
        } finally { f.delete() }
    }
}
