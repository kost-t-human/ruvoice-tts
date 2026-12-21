package ru.kost.ruvoice

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files

/** Копия штатного бэкбона после обновления приложения ([SileroModels.refreshCopy]). */
class BackboneCopyTest {
    private val dir = Files.createTempDirectory("backbone").toFile()
    private val f = File(dir, "backbone.pte").apply { writeText("старый") }
    private val fresh = "новый бэкбон".toByteArray()
    private val stamp = 1_700_000_000_000L

    /** Лежал ли прежний файл, пока писалась новая копия. */
    private fun copy(free: Long): Boolean {
        var kept = false
        SileroModels.refreshCopy(f, fresh.size.toLong(), stamp, free) { kept = f.exists(); ByteArrayInputStream(fresh) }
        assertArrayEquals(fresh, f.readBytes()); assertEquals(stamp, f.lastModified())
        assertEquals(listOf("backbone.pte"), dir.list()!!.toList())
        return kept
    }

    @Test fun oldFileGoesFirstWhenSpaceIsShort() = assertFalse("старый файл и новая копия лежат вместе", copy(free = fresh.size.toLong()))

    @Test fun oldFileStaysUntilRenameWhenSpaceIsEnough() = assertTrue(copy(free = Long.MAX_VALUE))

    @Test fun freshFileIsNotCopied() {
        copy(free = Long.MAX_VALUE)
        SileroModels.refreshCopy(f, fresh.size.toLong(), stamp, 0) { throw IOException("копия не нужна") }
        assertArrayEquals(fresh, f.readBytes())
    }

    @Test fun failedCopyLeavesNoTemp() {
        assertThrows(IOException::class.java) { SileroModels.refreshCopy(f, fresh.size.toLong(), stamp, Long.MAX_VALUE) { throw IOException("ENOSPC") } }
        assertEquals(listOf("backbone.pte"), dir.list()!!.toList()); assertEquals("старый", f.readText())
    }
}
