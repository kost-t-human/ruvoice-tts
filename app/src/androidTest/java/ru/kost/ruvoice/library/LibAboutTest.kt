package ru.kost.ruvoice.library

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Описания книг на диске: слово находится как есть, полная библиотека ищется быстро. */
@RunWith(AndroidJUnit4::class)
class LibAboutTest {
    private val file = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "about-test.db")
    private val about = LibAbout(file)
    @After fun drop() { about.close(); android.database.sqlite.SQLiteDatabase.deleteDatabase(file) }

    @Test fun findsPlainWords() {
        about.put(mapOf("a" to "Ёлка у ИВАНОВЫХ.\nСкидка 50%", "b" to "О'Нил и \"Кот\"", "c" to "Елка", "d" to " "))
        fun with(q: String) = about.with(LibRules.plain(q))
        assertEquals(setOf("a", "c"), with("ЁЛКА")); assertEquals(setOf("a"), with("50%")); assertEquals("не любые знаки", emptySet<String>(), with("е%а")); assertEquals(setOf("b"), with("о'нил")); assertEquals(setOf("b"), with("\"кот\""))
        about.drop(setOf("c")); assertEquals(setOf("a"), with("елка")); about.put(mapOf("a" to "Другое", "b" to "")); assertEquals(emptySet<String>(), with("елка") + with("кот")); assertEquals(setOf("a"), with("другое"))
        about.close(); assertEquals("записано", setOf("a"), with("другое"))
        assertTrue("файл новый", about.lost()); about.again(); about.close(); assertFalse(about.lost())
        about.close(); file.writeText("не база ".repeat(1000)); assertEquals(emptySet<String>(), with("другое")); about.put(mapOf("a" to "Снова")); assertEquals("испорченный файл заменен", setOf("a"), with("снова"))
        assertTrue("описания пропали", about.lost())
    }

    /** Кусок вокруг слова как в книге; описания прежней версии собираются заново. */
    @Test fun partsAsWritten() {
        about.put(mapOf("a" to "Начало.\n\nПотом " + "слово ".repeat(20) + "ЁЛКА в доме", "b" to "Без нее"))
        fun parts(q: String, all: Boolean) = about.parts(LibRules.words(q), 60, all)
        parts("елка", false).run { assertEquals(setOf("a"), keys); val (s, mid) = getValue("a"); assertTrue(s, mid && s.endsWith("слово ЁЛКА в доме")) }
        assertEquals(mapOf("b" to ("Без нее" to false)), parts("без", false)); assertEquals("Начало. Потом", parts("", true).getValue("a").first.take(13)); assertEquals(setOf("a", "b"), parts("елка", true).keys)
        about.close(); android.database.sqlite.SQLiteDatabase.deleteDatabase(file)
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(file, null).run { execSQL("CREATE TABLE about(file TEXT PRIMARY KEY, text TEXT NOT NULL)"); execSQL("INSERT INTO about VALUES('a', 'елка')"); version = 1; close() }
        assertTrue(about.lost()); about.put(mapOf("a" to "Ёлка")); about.again(); about.close(); assertFalse(about.lost()); assertEquals("Ёлка", parts("", true).getValue("a").first)
    }

    /** Начало файла цело, а страницы дальше испорчены: видно это только посреди записи. */
    @Test fun survivesBrokenPages() {
        val all = (0 until 3000).associate { "k$it" to "Старый дом стоит у самой реки $it. ".repeat(10) }
        about.put(all); about.close()
        java.io.RandomAccessFile(file, "rw").use { f -> val junk = ByteArray(4096) { 0x5A }; for (p in 10 until f.length() / 4096) { f.seek(p * 4096); f.write(junk) } }
        about.drop(all.keys); about.put(mapOf("a" to "Снова")); about.put(mapOf("a" to "Снова"))
        assertEquals(setOf("a"), about.with("снова"))
    }

    @Test fun fullLibraryIsFast() {
        val word = "Старый дом стоит у самой реки, и никто не помнит, кто его построил. "; val text = word.repeat(15).take(1000)
        for (part in (0 until LibRules.MAX).chunked(2000)) about.put(part.associate { "content://x\nprimary:Books/$it.fb2" to if (it == 777) "$text жемчужина" else text })
        val t = List(5) { val s = SystemClock.elapsedRealtime(); assertEquals(1, about.with("жемчужина").size); SystemClock.elapsedRealtime() - s }.sorted()[2]
        val all = List(3) { val s = SystemClock.elapsedRealtime(); assertEquals(LibRules.MAX, about.parts(emptyList(), 240, all = true).size); SystemClock.elapsedRealtime() - s }.sorted()[1]
        android.util.Log.i("RuVoiceTest", "начала описаний: $all мс"); assertTrue("начала $all мс", all < 3000)
        android.util.Log.i("RuVoiceTest", "описания: $t мс, файл ${file.length() shr 20} МБ"); assertTrue("$t мс", t < 500)
    }
}
