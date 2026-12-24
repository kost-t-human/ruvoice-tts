package ru.kost.ruvoice.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import ru.kost.ruvoice.audio.AacFile
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.book.Chapter
import ru.kost.ruvoice.book.Para
import ru.kost.ruvoice.book.ParaKind
import java.io.File

class BookRecordingTest {
    @get:Rule val dir = TemporaryFolder()
    /** Главы: название и абзацы; название с "+" впереди - продолжение длинной главы. */
    private fun doc(vararg ch: Pair<String, List<String>>, title: String = "Туман", author: String = "Петров"): BookDoc {
        var at = 0
        return BookDoc(title, author, "ru", ch.map { (t, ps) ->
            Chapter(t.removePrefix("+"), ps.map { Para(ParaKind.TEXT, it, emptyList(), emptyList(), at).also { p -> at += p.text.length + 1 } }, part = t.startsWith("+"))
        }, emptyMap(), null)
    }
    private fun name(title: String) = BookRecording.fileName(doc(title to listOf("Текст.")), 0)

    @Test fun badSignsBecomeSpaces() {
        assertEquals("01 Да или нет.m4a", name("Да/или: \"нет\"?*"))
        assertEquals("01 а б.m4a", name("а\n\u00A0<|>\\\tб"))
        assertEquals("01 Глава 1.m4a", name("Глава 1."))
        assertEquals("01.m4a", name("")); assertEquals("01.m4a", name(" ... ")); assertEquals("01.m4a", name("???"))
    }

    /** Процесс умер, и запись поднимают с диска: место из JOB, а оттуда же или нет - решает, цело ли начатое. Строки JOB - право писать,
     * право читать, файл, папка, выбранное место; последней до 1.2.1 нет. */
    @Test fun placeAfterDeath() {
        val f = File(dir.root, "job"); val none: String? = null
        fun job(vararg s: String?): List<String?> { f.writeText(s.joinToString("\n") { it.orEmpty() }); return BookRecorder.lines(f) }
        /** Куда писали по дневнику [log] и [job], и цело ли начатое, когда туда же и продолжают. */
        fun back(log: String, job: List<String?>) = BookRecorder.place(log, job).let { it to BookRecorder.same(it, log, job) }
        assertEquals("обычная", "a" to true, back("a", job("a", "a", "a", none, "a")))
        assertEquals("переезд раньше дневника", "b" to true, back("a", job("b", "b", "b", none, "b")))
        assertEquals("права чужие, файл не пуст", "b" to true, back("a", job(none, none, none, none, "b")))
        assertEquals("в папку", "b" to true, back("a", job("b", "b", none, "b/Туман", "b")))
        f.delete(); assertEquals("прежнее место убрали, новое не записали", "a" to true, back("a", BookRecorder.lines(f)))
        // от прежней версии
        assertEquals("a" to true, back("a", job("a", "a", "a", none))); assertEquals("права чужие", "a" to true, back("a", job(none, none, "a/1", "a"))); assertEquals("переезд", "a" to false, back("a", job("b", "b", "b", none)))
        assertFalse("переезд", BookRecorder.same("b", "a", job("a", "a", "a", none, "a"))); assertFalse("и снова", BookRecorder.same("c", "a", job("b", "b", "b", none, "b"))); assertFalse("переезд прежней", BookRecorder.same("b", "a", job("a", "a", "a", none)))
        assertFalse("новая поверх старой", BookRecorder.same("a", null, job("a", "a", "a", none, "a")))
    }

    @Test fun longNamesFit() {
        val words = name("слово ".repeat(40))
        assertTrue(words, words.length <= 3 + 80 + 4 && words.endsWith("слово.m4a"))
        // эмодзи на границе не режется пополам, имя вместе с " (1)" влезает в 255 байт
        for (t in listOf("a" + "\uD83D\uDE00".repeat(60), "漢".repeat(200), "ж".repeat(200))) {
            val n = name(t)
            assertTrue(n, n.removeSuffix(".m4a").last().let { !it.isHighSurrogate() }); assertTrue(n.toByteArray().size <= 250)
        }
    }

    @Test fun sameTitlesKeepOrder() {
        val d = doc(*Array(120) { "Глава" to listOf("Текст.") })
        val names = d.toc.indices.map { BookRecording.fileName(d, it) }
        assertEquals("001 Глава.m4a", names[0]); assertEquals("120 Глава.m4a", names[119])
        assertEquals(120, names.distinct().size); assertEquals(names, names.sorted())
    }

    /** Номера, как в оглавлении: заголовок части без текста и продолжение длинной главы - не главы. */
    @Test fun numbersAsInToc() {
        val d = doc("Часть 1" to emptyList(), "Утро" to listOf("Раз."), "+Утро" to listOf("Два."), "Вечер" to listOf("Три."))
        assertEquals("01 Утро.m4a", BookRecording.fileName(d, 1)); assertEquals("02 Вечер.m4a", BookRecording.fileName(d, 2))
        assertEquals(listOf(Triple(1, 0, 10), Triple(2, 10, 15)), BookRecording.spans(d, 0..2).map { Triple(it.chapter, it.from, it.until) })
        assertEquals("за концом оглавления глав нет", 1, BookRecording.spans(d, 2..9).size)
        assertEquals(0, BookRecording.spans(d, 0..0).size)
    }

    @Test fun wholeBook() {
        assertEquals("Туман.m4a", BookRecording.fileName(doc(), null))
        assertEquals("Петров.m4a", BookRecording.fileName(doc(title = "?"), null))
        assertEquals("book.m4a", BookRecording.fileName(doc(title = "", author = ""), null))
    }

    /** Папка файла: на карте и в памяти телефона - из имени, у чужих хранилищ имя ничего не значит. */
    @Test fun folderOfFile() {
        fun f(id: String) = BookRecording.folderId("com.android.externalstorage.documents", id)
        assertEquals("primary:Аудио/Книги", f("primary:Аудио/Книги/Мост: том 1.m4a")); assertEquals("1A2B-3C4D:", f("1A2B-3C4D:Мост.m4a")); assertEquals("primary:", f("primary:"))
        for (id in listOf("msf:12", "acc=1;doc=a/b", "raw:/storage/emulated/0/Download/Мост.m4a")) assertEquals(id, BookRecording.folderId("com.android.providers.downloads.documents", id))
    }

    @Test fun estimates() {
        val d = doc("а" to listOf("x".repeat(799)), "б" to listOf("x".repeat(1599)))
        val (ms, bytes) = BookRecording.estimate(d, 0..1, 1f)
        assertEquals(180_000L, ms); assertEquals(180L * 8200, bytes)
        assertEquals(60_000L, BookRecording.estimate(d, 1..1, 2f).first)
        assertEquals(180L * 16200, BookRecording.estimate(d, 0..1, 1f, 128).second); assertEquals(180L * 6200, BookRecording.estimate(d, 0..1, 1f, 48).second)
    }

    /** Кадр AAC не резиновый: на низкой частоте битрейт меньше просимого; 64 кбит/с - как всегда писали. */
    @Test fun bitRates() {
        assertEquals(listOf(48_000, 64_000, 96_000, 128_000), AacFile.KBPS.map { AacFile.bitRate(it, 24000) }); assertEquals(listOf(48_000, 64_000, 96_000, 128_000), AacFile.KBPS.map { AacFile.bitRate(it, 48000) })
        assertEquals(32_000, AacFile.bitRate(64, 8000))
        for (r in listOf(8000, 16000, 24000, 48000)) for (k in AacFile.KBPS) assertTrue("$k на $r", AacFile.bitRate(k, r) <= 6 * r)
        val take = BooksFile.PLAYER["recordKbps"]!!; assertEquals(96, take(96)); assertNull(take(100)); assertNull(take("64"))
    }

    /** Обработка звука своим типом - с Android 15, раньше его нет: 1 и 8192 из документации Android. */
    @Test fun serviceType() = assertEquals(listOf(1, 1, 8192, 8192), listOf(29, 34, 35, 36).map(RecordService::type))
}
