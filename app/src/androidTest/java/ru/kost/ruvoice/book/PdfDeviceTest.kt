package ru.kost.ruvoice.book

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Debug
import android.os.ParcelFileDescriptor
import android.util.Log
import android.view.View
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import ru.kost.ruvoice.R
import ru.kost.ruvoice.player.BookFiles
import ru.kost.ruvoice.player.PlayerRules
import ru.kost.ruvoice.player.PlayerService
import ru.kost.ruvoice.reader.BookScreen
import ru.kost.ruvoice.reader.ReaderActivity
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.Executors

/** PDF через систему, в своем процессе. Файлы делает сам тест, кроме закрытого паролем (assets/pdf). */
class PdfDeviceTest : BookScreen() {
    @Before fun can() = assumeTrue("телефон не умеет PDF", BookFormats.pdf)

    private fun pdf(pages: Int, draw: (Canvas, Int) -> Unit): ByteArray = PdfDocument().run {
        repeat(pages) { val p = startPage(PdfDocument.PageInfo.Builder(420, 595, it + 1).create()); draw(p.canvas, it); finishPage(p) }
        ByteArrayOutputStream().also { writeTo(it); close() }.toByteArray()
    }
    private val ink = Paint().apply { textSize = 11f; isAntiAlias = true }
    /** Книга: колонтитул, абзац сквозь страницы, перенос, номер. */
    private fun novel(pages: Int = 12) = pdf(pages) { c, i ->
        val word = "остров" + ('а' + i % 26)
        val ls = listOf("Чехов. Дом", "смотрел на реку, где стоял старый $word, и думал о том,", "что вода опять поднялась. Собака лаяла у сарая, а кто-", "то стучал в окно и просил открыть. Никто не подни-", "мался, лампа давно погасла, и дорога была пуста до $word,", "${i + 3}")
        ls.forEachIndexed { n, s -> c.drawText(s, 40f, 50f + n * 16, ink) }
    }
    private fun load(uri: Uri) = BookFiles.load(ctx, uri, null)
    private fun reason(uri: Uri) = try { load(uri).close(); null } catch (e: BookError) { e.reason }
    private fun text(d: BookDoc) = d.chapters.flatMap { it.paras }.joinToString("\n") { it.text }
    private fun shell(cmd: String) = ParcelFileDescriptor.AutoCloseInputStream(ins.uiAutomation.executeShellCommand(cmd)).use { String(it.readBytes()) }
    /** Номер процесса разборщика. */
    private fun worker() = shell("ps -A -o PID,NAME").lines().firstOrNull { ":pdf" in it }?.trim()?.substringBefore(' ')

    @Test fun readsAsBook() {
        val uri = file("Дом у реки.pdf", novel()); val a = load(uri).also { it.close() }; val t = text(a.doc)
        assertEquals("Дом у реки", a.doc.title); assertFalse(a.damaged)
        assertTrue(t, "а кто-то стучал в окно и просил открыть. Никто не поднимался, лампа" in t)
        assertFalse("колонтитул", "Чехов" in t); assertFalse("номера", t.any(Char::isDigit))
        // место в книге - смещение в тексте: разбор без кэша дает то же самое
        File(ctx.cacheDir, "books").listFiles()!!.filter { it.name.endsWith(".bin") && BookCache.read(it) == a.doc }.also { assertEquals(1, it.size) }.forEach { it.delete() }
        assertEquals(a.doc, load(uri).also { it.close() }.doc)
        waitFor("процесс разборщика ушел") { worker() == null }
    }

    @Test fun saysWhyNot() {
        val bmp = Bitmap.createBitmap(400, 500, Bitmap.Config.ARGB_8888).apply { eraseColor(-0x333334) }
        assertEquals("скан", BookError.Reason.PICTURES, reason(file("скан.pdf", pdf(3) { c, _ -> c.drawBitmap(bmp, 0f, 0f, null) })))
        assertEquals("пароль", BookError.Reason.PASSWORD, reason(file("пароль.pdf", ins.context.assets.open("pdf/locked.pdf").use { it.readBytes() })))
        assertEquals("мусор", BookError.Reason.DAMAGED, reason(file("мусор.pdf", "%PDF-1.4 мусор")))
        assertEquals("обрезан", BookError.Reason.DAMAGED, reason(file("обрезан.pdf", novel().let { it.copyOf(it.size / 3) })))
        fun tail(b: ByteArray) = File.createTempFile("tail", ".pdf", ctx.cacheDir).let { f -> try { f.writeBytes(b); BookOpen.wholePdf(f) } finally { f.delete() } }
        val all = novel(); assertTrue("целый", tail(all)); assertFalse("обрезок", tail(all.copyOf(all.size * 2 / 3))); assertFalse("оборвана дописка", tail(all + "\n12 0 obj\n<< /Type /Pa".toByteArray())); assertFalse("не PDF", tail("нет".toByteArray()))
    }

    /** Нативный код упал посреди книги: нам об этом говорит оборванная труба, сразу, а не через минуту. */
    @Test fun deadWorkerIsDamagedFile() {
        val uri = file("долгая.pdf", novel(4000)); val io = Executors.newSingleThreadExecutor(); val r = io.submit<BookError.Reason?> { reason(uri) }
        var pid: String? = null; waitFor("процесс") { worker().also { pid = it } != null }
        shell("am crash --user 0 $pid"); val t0 = System.nanoTime()
        assertEquals(BookError.Reason.DAMAGED, r.get()); assertTrue((System.nanoTime() - t0) / 1_000_000 < 10_000); io.shutdown()
    }

    @Test fun cancelIsFast() {
        val uri = file("долгая.pdf", novel(1500)); val io = Executors.newSingleThreadExecutor(); val r = io.submit { load(uri) }
        waitFor("процесс") { worker() != null }; r.cancel(true)
        val t0 = System.nanoTime(); io.submit {}.get(); val ms = (System.nanoTime() - t0) / 1_000_000; io.shutdown()
        Log.i(TAG, "отмена $ms мс"); assertTrue("отмена $ms мс", ms < 1000); waitFor("процесс ушел") { worker() == null }
    }

    /** "Открыть" и "Поделиться" находят экран книги, место переживает перезапуск плеера. */
    @Test fun sharedAndResumed() {
        val uri = file("Дом у реки.pdf", novel())
        for (i in listOf(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/pdf"), Intent(Intent.ACTION_SEND).setType("application/pdf")))
            assertEquals(i.action, 1, ctx.packageManager.queryIntentActivities(i.setPackage(ctx.packageName), 0).size)
        ActivityScenario.launch<ReaderActivity>(Intent(Intent.ACTION_SEND).setType("application/pdf").setClass(ctx, ReaderActivity::class.java).putExtra(Intent.EXTRA_STREAM, uri)).use { waitFor("книга") { now.uri != null } }
        val e = store.all().single(); assertEquals("Дом у реки", e.title)
        ctx.stopService(Intent(ctx, PlayerService::class.java)); waitFor("сервис") { !PlayerService.runningForTest }
        val at = e.length / 2; store.update(e.uri) { it.copy(position = at) }; states.clear()
        PlayerService.open(ctx, Uri.parse(e.uri), null, false)
        waitFor("снова") { states.lastOrNull()?.uri == e.uri }; assertTrue("${now.offset} вместо $at", now.offset in at - 300..at)
    }

    /** Под тем же адресом новая редакция, файл целый, но часть страниц не прочлась, и место осталось за концом текста. Недокачан он не
     * был: заменяет прежнюю копию и открывается, сразу и из списка. */
    @Test fun wholeFileWithLostPagesOpens() {
        val uri = file("Дом у реки.pdf", novel()); fun open(u: Uri) { states.clear(); PlayerService.open(ctx, u, null, false) }
        open(uri); waitFor("книга") { states.lastOrNull()?.uri != null }; val e = store.all().single(); val doc = load(uri).also { it.close() }.doc
        ctx.stopService(Intent(ctx, PlayerService::class.java)); waitFor("сервис") { !PlayerService.runningForTest }
        store.update(e.uri) { it.copy(position = it.length - 50, bookmarks = listOf(PlayerRules.anchor(doc, 0, 1)!!)) }
        // испорченную страницу система прощает, поэтому пометку "прочлось не все" кладем в кэш разбора сами
        val short = novel(8); val b = load(file("Короче.pdf", short)).also { it.close() }; assertTrue("${b.doc.length} из ${e.length}", b.doc.length < e.length - 50)
        BookCache.put(BookCache.file(File(ctx.cacheDir, "books"), e.uri, b.content), b.doc.copy(title = "Дом у реки").apply { torn = true })
        file("Дом у реки.pdf", short)
        for (u in listOf(uri, Uri.parse(e.uri))) {
            open(u); waitFor("открылась $u") { store.all().single().content == b.content && states.lastOrNull()?.uri == e.uri }
            assertEquals("закладка", 1, store.all().single().bookmarks.size)
            ctx.stopService(Intent(ctx, PlayerService::class.java)); waitFor("сервис") { !PlayerService.runningForTest }   // иначе второй раз файл не разбирают
        }
    }

    /** Тот же файл на другом телефоне прочелся целиком (запись из общей папки), а здесь нет: не открываем, и книга, что лежала под этим
     * адресом раньше, остается на диске. */
    @Test fun knownElsewhereKeepsOldCopy() {
        val uri = file("Дом у реки.pdf", novel()); PlayerService.open(ctx, uri, null, false)
        waitFor("книга") { states.lastOrNull()?.uri != null }; val e = store.all().single(); val copy = File(Uri.parse(e.uri).path!!); val was = copy.readBytes()
        ctx.stopService(Intent(ctx, PlayerService::class.java)); waitFor("сервис") { !PlayerService.runningForTest }
        val short = novel(8); val b = load(file("Короче.pdf", short)).also { it.close() }
        BookCache.put(BookCache.file(File(ctx.cacheDir, "books"), e.uri, b.content), b.doc.copy(title = "Дом у реки").apply { torn = true })
        store.put(e.copy(uri = "lost:" + b.content, content = b.content, length = b.doc.length * 2, openedAt = 0, position = 0))
        file("Дом у реки.pdf", short); says(uri, R.string.book_err_damaged)
        assertTrue("прежняя копия", was.contentEquals(copy.readBytes())); assertEquals(e.content, store.all().single { it.uri == e.uri }.content)
    }

    @Test fun screenSaysWhyNot() = says(file("пароль.pdf", ins.context.assets.open("pdf/locked.pdf").use { it.readBytes() }), R.string.book_err_password)
    /** Экран книги не открыл [uri] и сказал почему. */
    private fun says(uri: Uri, why: Int) = ActivityScenario.launch<ReaderActivity>(Intent(ctx, ReaderActivity::class.java).setData(uri)).use { sc ->
        var s = ""; waitFor("причина") { sc.onActivity { s = it.findViewById<TextView>(R.id.stateText).takeIf(View::isShown)?.text?.toString().orEmpty() }; ctx.getString(why) in s }
    }

    /** Замер: файл из files/bench, как у [BookOpenDeviceTest]. Без него пропуск. */
    @Test fun bench() {
        val f = File(ctx.filesDir, "bench").listFiles()?.singleOrNull { it.extension == "pdf" }; assumeTrue("нет files/bench/*.pdf", f != null)
        val words = BookOpen.words(ctx).also { it("дом") }; val rt = Runtime.getRuntime(); System.gc(); Thread.sleep(300)
        val pss0 = Debug.getPss(); var heap = 0L; var peak = ""; val io = Executors.newSingleThreadExecutor()
        val t0 = System.nanoTime(); var pages = 0; var mid = 0L
        val r = io.submit<OpenedBook> { BookOpen.open(f!!, f.name, words, pdf = { x -> PdfService.read(ctx, x).also { pages = it.size; mid = System.nanoTime() } }) }
        while (!r.isDone) { heap = maxOf(heap, rt.totalMemory() - rt.freeMemory()); worker()?.let { p -> shell("cat /proc/$p/status").lines().firstOrNull { it.startsWith("VmHWM") }?.let { peak = it } } }
        val b = r.get(); val t1 = System.nanoTime()
        Log.i(TAG, "bench $pages стр, ${b.doc.length} зн, страницы ${(mid - t0) / 1_000_000} мс, всего ${(t1 - t0) / 1_000_000} мс, разборщик $peak, у нас куча до ${heap shr 20} МБ, PSS $pss0 -> ${Debug.getPss()} КБ")
    }

    private companion object { const val TAG = "PdfDeviceTest" }
}
