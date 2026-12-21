package ru.kost.ruvoice.book

import android.graphics.Bitmap
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class BookImagesDeviceTest {
    @Test fun decodeDownsamples() {
        val big = Bitmap.createBitmap(4000, 3000, Bitmap.Config.RGB_565)
        val bo = ByteArrayOutputStream(); big.compress(Bitmap.CompressFormat.JPEG, 50, bo); big.recycle()
        val bmp = BookImages.decode(bo.toByteArray(), 1080, 1920)
        assertNotNull(bmp)
        assertTrue("ширина ${bmp!!.width}", bmp.width <= 1080 && bmp.height <= 1920)
        assertTrue("память ${bmp.allocationByteCount}", bmp.allocationByteCount < 10 * 1024 * 1024)
        assertNull(BookImages.decode("<svg/>".toByteArray(), 1080, 1920))
        assertNull(BookImages.decode(ByteArray(0), 1080, 1920))
    }
}
