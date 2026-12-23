package ru.kost.ruvoice.book

import android.os.Debug
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/** Книга каждого формата на настоящем Android: свой Expat, свои регулярки, свой zlib. Файлы в assets/books, одна книга на все. */
class BookOpenDeviceTest {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private val dir = File(ins.targetContext.cacheDir, "formats").apply { deleteRecursively(); mkdirs() }
    private val words = BookOpen.words(ins.targetContext)
    private fun asset(name: String) = ins.context.assets.open("books/$name").use { it.readBytes() }

    @Test fun everyFormatOpens() {
        val names = ins.context.assets.list("books")!!.sorted(); assertEquals(names.toString(), 15, names.size)
        val bad = ArrayList<String>()
        for (n in names) try {
            val f = File(dir, n).apply { writeBytes(asset(n)) }; val temps = File(dir, "tmp").apply { mkdirs() }
            val t0 = System.nanoTime(); val b = BookOpen.open(f, n, words, temps); val ms = (System.nanoTime() - t0) / 1_000_000
            val d = b.doc; val text = d.chapters.flatMap { it.paras }.filter { it.kind == ParaKind.TEXT }.map { it.text }
            assertEquals("главы", 2, d.chapters.size); assertTrue("глава ${d.chapters[1].title}", d.chapters[1].title in listOf("Глава вторая", "Глава 2"))
            assertEquals("Старый дом стоял на самом краю деревни, и окна его смотрели на реку. Каждое утро Марья выходила на крыльцо и ждала лодку.", text[0])
            assertEquals("Письмо было коротким: брат обещал вернуться к осени, если река не встанет раньше срока.", text.last())
            assertEquals("обрыв", n == "krivoy.fb2", b.damaged)
            if (n.substringAfterLast('.') !in listOf("txt", "md", "pdb")) BookImageSource(f, temps).use { s ->
                val r = d.images.values.single(); assertEquals("картинка", 300 to 200, s.size(r)); assertNotNull("картинка", s.decode(r, 1000, 1000))
            }
            val c = File(dir, "$n.bin"); BookCache.write(d, c); assertEquals("кеш", d, BookCache.read(c))
            assertEquals("времянки", 0, temps.list()!!.size)
            Log.i(TAG, "$n $ms мс, ${d.title}")
        } catch (e: Throwable) { bad += "$n: $e"; Log.e(TAG, n, e) }
        assertEquals(emptyList<String>(), bad)
    }

    /** Имена записей с "/" в начале: Android 14 по умолчанию такой архив не открывает. */
    @Test fun slashInZipNames() {
        val f = File(dir, "a.docx"); val w = "xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\""
        java.util.zip.ZipOutputStream(f.outputStream()).use { z ->
            for ((n, t) in listOf("[Content_Types].xml" to "<Types><Override ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\" PartName=\"/word/document.xml\"/></Types>",
                "/word/document.xml" to "<w:document $w><w:body><w:p><w:r><w:t>Старый дом стоял у реки.</w:t></w:r></w:p></w:body></w:document>")) { z.putNextEntry(java.util.zip.ZipEntry(n)); z.write(t.toByteArray()) }
        }
        assertEquals("Старый дом стоял у реки.", BookOpen.open(f, "a.docx", words).doc.chapters.single().paras.single().text)
    }

    /** Переносы склеивает словарь аппки, даже если до книги его никто не загрузил: разбор ждет. */
    @Test fun hyphensWaitForDictionary() {
        ru.kost.ruvoice.text.Normalizer.morph.let { Log.i(TAG, "словарь до разбора: ${it != null}") }
        val f = File(dir, "a.fb2").apply { writeText("<FictionBook><body><section><p>Длинная по- весть о доме.</p></section></body></FictionBook>") }
        assertEquals("Длинная повесть о доме.", BookOpen.open(f, "a.fb2", words).also { assertTrue("словари загружены", !it.draft) }.doc.chapters.single().paras.single().text)
    }

    /** Экран закрыли посреди разбора: поток свободен сразу, времянок нет. */
    @Test fun cancelIsFast() {
        val temps = File(dir, "cancel").apply { mkdirs() }; val f = File(dir, "big.fb2")
        f.bufferedWriter().use { w -> w.write("<FictionBook><body>"); repeat(60) { w.write("<section><title><p>Глава $it</p></title>"); repeat(600) { w.write("<p>Старый дом стоял на самом краю деревни, и окна его смотрели на реку.</p>") }; w.write("</section>") }; w.write("</body></FictionBook>") }
        val io = java.util.concurrent.Executors.newSingleThreadExecutor()
        val task = io.submit { BookOpen.open(f, "a.fb2", words, temps) }; Thread.sleep(100); task.cancel(true)
        val t0 = System.nanoTime(); io.submit {}.get(); val ms = (System.nanoTime() - t0) / 1_000_000; io.shutdown()
        Log.i(TAG, "отмена $ms мс"); assertTrue("отмена $ms мс", task.isCancelled && ms < 1000); assertEquals(0, temps.list()!!.size)
    }

    /** Замер: книги из files/bench приложения (кладутся через run-as), без них пропуск. По книге на прогон: пик памяти у процесса один. */
    @Test fun bench() {
        val f = File(ins.targetContext.filesDir, "bench").listFiles()?.singleOrNull(); assumeTrue("нет files/bench", f != null)
        val rt = Runtime.getRuntime(); System.gc(); Thread.sleep(200)
        val before = rt.totalMemory() - rt.freeMemory(); var top = 0L; val on = AtomicBoolean(true)
        val watch = Thread { while (on.get()) { top = maxOf(top, rt.totalMemory() - rt.freeMemory()); Thread.sleep(5) } }.apply { start() }
        val t0 = System.nanoTime(); val r = try { BookOpen.open(f!!, f.name, words) } catch (e: BookError) { on.set(false); Log.i(TAG, "bench ${f!!.name} $e, heap ${top shr 20}"); return }
        val ms = (System.nanoTime() - t0) / 1_000_000; on.set(false); watch.join()
        System.gc(); Thread.sleep(200); val after = rt.totalMemory() - rt.freeMemory()
        val c = File(dir, "bench.bin"); val t1 = System.nanoTime(); BookCache.write(r.doc, c); val w = (System.nanoTime() - t1) / 1_000_000
        val t2 = System.nanoTime(); assertEquals(r.doc.length, BookCache.read(c)!!.length); val rd = (System.nanoTime() - t2) / 1_000_000
        var img = -1L; r.doc.images.values.firstOrNull { it.key.isNotEmpty() }?.let { i -> BookImageSource(f!!).use { s -> val t = System.nanoTime(); s.decode(i, 1000, 1000); img = (System.nanoTime() - t) / 1_000_000 } }
        Log.i(TAG, "bench ${f!!.name} ${f.length() shr 10} КБ: разбор $ms мс, куча до ${before shr 20} пик ${top shr 20} после ${after shr 20} из ${rt.maxMemory() shr 20} МБ, pss ${Debug.getPss() shr 10} МБ, " +
            "глав ${r.doc.chapters.size}, знаков ${r.doc.length}, картинок ${r.doc.images.size}, первая $img мс, кеш запись $w чтение $rd мс, обрыв ${r.damaged}")
    }

    private companion object { const val TAG = "BookOpenDeviceTest" }
}
